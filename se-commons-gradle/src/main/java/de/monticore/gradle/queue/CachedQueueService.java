/* (c) https://github.com/MontiCore/monticore */
package de.monticore.gradle.queue;

import com.google.common.collect.Sets;
import com.google.gson.Gson;
import de.monticore.gradle.internal.io.PrefixStream;
import de.monticore.gradle.internal.io.PrintStreamThreadProxy;
import de.monticore.gradle.internal.isolation.IsolatedURLClassLoader;
import org.gradle.api.Action;
import org.gradle.api.file.FileCollection;
import org.gradle.api.internal.GradleInternal;
import org.gradle.api.invocation.Gradle;
import org.gradle.api.logging.Logger;
import org.gradle.api.logging.Logging;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.ValueSourceParameters;
import org.gradle.api.services.BuildService;
import org.gradle.api.services.BuildServiceParameters;
import org.gradle.api.services.BuildServiceRegistry;
import org.gradle.execution.RunRootBuildWorkBuildOperationType;
import org.gradle.internal.Cast;
import org.gradle.internal.build.event.BuildEventListenerRegistryInternal;
import org.gradle.internal.instantiation.InstantiatorFactory;
import org.gradle.internal.isolated.IsolationScheme;
import org.gradle.internal.isolation.Isolatable;
import org.gradle.internal.isolation.IsolatableFactory;
import org.gradle.internal.operations.*;
import org.gradle.internal.reflect.Instantiator;
import org.gradle.internal.serialize.Decoder;
import org.gradle.internal.serialize.InputStreamBackedDecoder;
import org.gradle.internal.serialize.OutputStreamBackedEncoder;
import org.gradle.internal.serialize.Serializer;
import org.gradle.internal.service.ServiceLookup;
import org.gradle.internal.service.ServiceRegistry;
import org.gradle.workers.WorkAction;
import org.gradle.workers.WorkParameters;
import org.gradle.workers.WorkQueue;
import org.gradle.workers.WorkerExecutor;
import org.gradle.workers.internal.ActionExecutionSpecFactory;

import javax.annotation.Nullable;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.security.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Service managing the cached isolators and their backing queue
 */
public abstract class CachedQueueService
        implements ICachedQueueService, BuildService<BuildServiceParameters.None>, AutoCloseable, BuildOperationListener {

  protected Logger logger = Logging.getLogger(CachedQueueService.class);

  protected CachedIsolationStats stats = new CachedIsolationStats();


  public void init(Gradle gradle) {
    this.init(((GradleInternal) gradle).getServices());
  }

  protected void init(ServiceRegistry serviceRegistry) {
    logger.debug("Initializing CachedQueueService");
    doInit(Objects.requireNonNull(serviceRegistry));
  }

  /**
   * Whether this service was already registered as a build operation listener
   * (we must only register it once per build)
   */
  protected boolean listenerRegistered = false;

  /**
   * Performs the (re-)initialization of the {@link #serviceRegistry}.
   * May be called multiple times (e.g., when multiple projects apply the plugin).
   */
  protected synchronized void doInit(ServiceRegistry serviceRegistry) {
    this.serviceRegistry = serviceRegistry;
    this.providerSelf = (Provider<CachedQueueService>) serviceRegistry.get(BuildServiceRegistry.class).getRegistrations().getByName(NAME).getService();
    Objects.requireNonNull(serviceRegistry.get(ActionExecutionSpecFactory.class), "ActionExecutionSpecFactory");
    Objects.requireNonNull(serviceRegistry.get(IsolatableFactory.class), "isolatableFactory");

    if (!this.listenerRegistered) {
      try {
        serviceRegistry.get(BuildEventListenerRegistryInternal.class).onOperationCompletion(this.providerSelf);
        this.listenerRegistered = true;
      } catch (RuntimeException e) {
        // The build can continue without this listener:
        // The classloaders are still freed after the closeThreshold or when this service is closed,
        // but we are unable to re-install the prefix proxies once Gradle replaces System.out/err (see #finished)
        logger.warn("Unable to register the CachedQueueService as a build operation listener. "
            + "Log prefixes might be missing and isolated classloaders might be freed later.", e);
      }
    }
  }

  /**
   * Ensures that the {@link #serviceRegistry} is set, (re-)initializing it
   * lazily from {@code currentServiceRegistry} if it is not. This may be,
   * for example, because {@link #init(Gradle)} never ran for this build
   * (configuration cache reuse).
   */
  protected void ensureInitialized(ServiceRegistry currentServiceRegistry) {
    if (this.serviceRegistry != null) {
      return;
    }
    synchronized (this) {
      if (this.serviceRegistry == null) {
        doInit(Objects.requireNonNull(currentServiceRegistry, "serviceRegistry must not be null"));
      }
    }
  }

  /**
   * Service name
   */
  public static final String NAME = "se_cached_queue_service";

  /**
   * Time (in ms) after the last use of an isolated classloader before its
   * allocated resources are freed
   */
  protected long closeThreshold = 20 * 1000; // 20 seconds

  /**
   * We periodically clean up the open classloaders
   * Closing classloaders frees up the resources from memory
   */
  protected Timer cleanupTimer;
  
  /**
   * This list of "runners" is accessed by multiple threads.
   * In the best-case, few writes (due to new runners being spawned/removed)
   * and many reads (re-use of runners) occur.
   */
  protected final List<IIsolationData> internalRunners = new CopyOnWriteArrayList<>();

  /**
   * Unfortunately, Gradle does not allow us to limit the maximum work-actions of a WorkQueue being
   * performed
   * (without limit the max-worker for the entire project)
   */
  protected final Semaphore semaphore;

  protected int maximumLoadersFromConfig = 0;

  // Empty array of ProtectionDomain - see the doPrivileged() part below
  private static final ProtectionDomain[] NO_DOMAINS = new ProtectionDomain[0];

  // AccessControlContext without domains - see the doPrivileged() part below
  private static final AccessControlContext NO_DOMAINS_ACCESS_CONTROL_CONTEXT =
          new AccessControlContext(NO_DOMAINS);

  /**
   * WorkParameters do not support the information stored in the {@link ActualTaskInfo},
   * which is why we use this weird workaround of a UUID-key
   */
  protected Map<UUID, ActualTaskInfo<?>> taskInfoMap = new ConcurrentHashMap<>();

  protected final IsolationScheme<WorkAction<?>, WorkParameters> isolationScheme;

  public CachedQueueService() {
    this.maximumLoadersFromConfig = guessInitialMaxParallel();
    logger.debug("Starting with a maximum count of {}", maximumLoadersFromConfig);
    this.semaphore = new Semaphore(maximumLoadersFromConfig);
    this.isolationScheme = createNewIsolationScheme();
  }

  public synchronized void setMaxConcurrentMC(int maxParallelMC) {
    if (maximumLoadersFromConfig < maxParallelMC) {
      // The limit has been increased -> release/add some permits
      semaphore.release(maxParallelMC - maximumLoadersFromConfig);
      maximumLoadersFromConfig = maxParallelMC;
    } else if (maximumLoadersFromConfig > maxParallelMC) {
      // The max amount has been lowered -> acquire/remove some permits
      semaphore.acquireUninterruptibly(maximumLoadersFromConfig - maxParallelMC);
      maximumLoadersFromConfig = maxParallelMC;
    }
  }


  protected volatile ServiceRegistry serviceRegistry;
  protected Provider<CachedQueueService> providerSelf;

  @Override
  public void close() throws Exception {
    this.markForErasure();
    this.cleanupOld(0);
  }


  /**
   * Get a new (auto-closing) isolated class loader.
   * In case no available class loaders are present,
   * a new instance may be created.
   */
  protected IIsolationData getLoader(Predicate<FileCollection> predicate,
                                     Supplier<FileCollection> supplier,
                                     String uniqueId) {
    return getLoader(Thread.currentThread().getContextClassLoader(), predicate, supplier, uniqueId);
  }

  /**
   * Get a new (auto-closing) isolated class loader.
   * In case no available class loaders are present,
   * a new instance may be created.
   *
   * @param parent the classloader to base the isolated classloader on (i.e., its classpath is used).
   *               Isolated classloaders are only re-used for interchangeable parents
   *               (see {@link #isSameParent}).
   */
  protected synchronized IIsolationData getLoader(ClassLoader parent,
                                                  Predicate<FileCollection> predicate,
                                                  Supplier<FileCollection> supplier,
                                                  String uniqueId) {
    Optional<IIsolationData> d = this.internalRunners.stream().filter(x -> !x.isRunning())
            .filter(x -> isSameParent(x.getParentClassLoader(), parent))
            .filter(x -> predicate.test(x.getExtraData())).findAny();
    if (d.isPresent()) {
      logger.debug("Reusing existing runner " + d.get().getUUID());
      d.get().setRunning(true);
      stats.track(CachedIsolationStats.EventKind.REUSE, d.get().getUUID(), maximumLoadersFromConfig, this.internalRunners, uniqueId);
      return d.get();
    }

    // TODO/Future work: Check, if we have enough memory to warrant starting a new loader or should better wait a bit

    this.cleanupOld(closeThreshold);
    if (!(parent instanceof URLClassLoader)) {
      throw new IllegalStateException("Unable to create an isolated classloader based on " + parent
          + ": Not an URLClassLoader");
    }
    warnIfNotShareable(parent, predicate);
    IsolationData data = new IsolationData();
    data.parentClassLoader = parent;
    data.classLoader = getClassLoader((URLClassLoader) parent, supplier);
    data.running = true;
    data.extraData = supplier.get();
    stats.track(CachedIsolationStats.EventKind.CREATE, data.getUUID(), maximumLoadersFromConfig, this.internalRunners, uniqueId);
    this.internalRunners.add(data);
    logger.debug("Creating new loader " + data.getUUID());
    setupTimer();
    return data;
  }

  /**
   * System property to disable the comparison of the parents' classpaths ("true" by default).
   * If set to "false", isolated classloaders are only re-used for the identical parent classloader.
   */
  public static final String COMPARE_CLASSPATH_PROPERTY = "de.se_rwth.workqueue.compare.classpath";

  protected final boolean compareParentClasspath =
      !"false".equalsIgnoreCase(System.getProperty(COMPARE_CLASSPATH_PROPERTY, "true"));

  /**
   * Whether isolated classloaders based on the given parents are interchangeable:
   * An {@link IsolatedURLClassLoader} loads its classes from the URLs of its parent (in this order),
   * so different parents with equal URLs result in the same isolated classes.
   * The comparison of the URLs can be disabled via {@link #COMPARE_CLASSPATH_PROPERTY}.
   */
  protected boolean isSameParent(@Nullable ClassLoader a, @Nullable ClassLoader b) {
    if (a == b) {
      return true;
    }
    if (!compareParentClasspath
        || !(a instanceof URLClassLoader urlsA) || !(b instanceof URLClassLoader urlsB)) {
      return false;
    }
    // Compare the string representation, as URL#equals might perform a (blocking) host lookup
    return Arrays.equals(
        Arrays.stream(urlsA.getURLs()).map(URL::toExternalForm).toArray(),
        Arrays.stream(urlsB.getURLs()).map(URL::toExternalForm).toArray());
  }

  /**
   * Whether the hint of {@link #warnIfNotShareable} was already logged.
   * As this service is shared between all plugin classloaders, it is logged at most once per build.
   */
  protected boolean notShareableWarningLogged = false;

  /**
   * Hints at the additional costs, in case an isolated classloader with the same classpath exists,
   * but is based on a parent which is not interchangeable (i.e., the plugin is loaded by multiple classloaders).
   */
  protected synchronized void warnIfNotShareable(ClassLoader parent, Predicate<FileCollection> predicate) {
    if (notShareableWarningLogged || this.internalRunners.stream()
            .filter(x -> !isSameParent(x.getParentClassLoader(), parent))
            .noneMatch(x -> predicate.test(x.getExtraData()))) {
      return;
    }
    notShareableWarningLogged = true;
    logger.warn("A se-commons plugin is loaded by multiple classloaders, "
        + "so isolated environments cannot be shared between these projects.\n"
        + "This costs additional time and memory. \n"
        + "Please add the (possibly MontiCore Generator) plugin to your root project (possibly with apply false). \n"
        + "More details: https://monticore.github.io/monticore/docs/Gradle/#root-warning");
  }

  protected synchronized void setupTimer() {
    if (cleanupTimer != null) {
      return;
    }
    // Use a daemon thread, as the timer must not prevent the JVM from shutting down
    cleanupTimer = new Timer("se-commons-cached-queue-cleanup", true);
    cleanupTimer.schedule(new TimerTask() {

      @Override
      public void run() {
        CachedQueueService.this.cleanupOld(closeThreshold);
      }
    }, 2 * 1000, 2 * 1000);
  }

  public void setCloseThreshold(long closeThreshold) {
    logger.debug("Setting close threshold to {} ", closeThreshold );
    this.closeThreshold = closeThreshold;
  }

  /**
   * Close unused classloaders to free up memory
   */
  protected synchronized void cleanupOld(long pCloseThreshold) {
    // TODO/Future work: We could use the buildListener and currently pending to guess-estimate,
    // whether we still need to run a task with this classloader

    long threshold = System.currentTimeMillis() - pCloseThreshold;
    logger.debug("Running cleanup thread");
    List<IIsolationData> toRemove = new ArrayList<>();
    for (IIsolationData data : this.internalRunners) {
      logger.debug(" - {} - {} - {}", data.isRunning() ? "R" : "I", data.getLastRun(), data.getUUID());
      if (!data.isRunning() && data.getLastRun() < threshold) {
        stats.track(CachedIsolationStats.EventKind.CLEANUP, data.getUUID(), maximumLoadersFromConfig, this.internalRunners);
        logger.debug("   - close ");
        cleanupGradleInternals(data.getClassLoader());
        if (data.getClassLoader() instanceof Closeable closeableCL) {
          // Close closeable classloaders
          try {
            closeableCL.close();
          } catch (IOException ignored) {
          }
        }
        data.cleanUp();
        toRemove.add(data);
      }
    }
    this.internalRunners.removeAll(toRemove);
    if (cleanupTimer != null && this.internalRunners.isEmpty()) {
      cleanupTimer.cancel();
      cleanupTimer = null;
    }
  }
  
  /**
   * Gradle stores each generated class in a cache.
   * We thus have to remove it from instantiationScheme.deserializationConstructorCache
   * and instantiationScheme.constructorSelector.constructorCache
   * @param loader the classloader to clean up after
   */
  protected void cleanupGradleInternals(ClassLoader loader) {
    try {
      // This functionality is hidden within Gradle's internal API and subject to change.
      // the following cleanup has been tested with gradle 8.14
      
      // Unfortunately, we have to use reflections as Gradle does not provide an API for
      // either clearing this cache or using a cache-less instantiator
      Field instantiationSchemeF = providerSelf.getClass().getDeclaredField("instantiationScheme");
      instantiationSchemeF.setAccessible(true);
      Object instantiationScheme = instantiationSchemeF.get(providerSelf);
      
      Field deserializationConstructorCacheF =
          instantiationScheme.getClass().getDeclaredField("deserializationConstructorCache");
      deserializationConstructorCacheF.setAccessible(true);
      clearBuildInMemoryCache(deserializationConstructorCacheF.get(instantiationScheme), loader);
      
      Field constructorSelectorF =
          instantiationScheme.getClass().getDeclaredField("constructorSelector");
      constructorSelectorF.setAccessible(true);
      Object constructorSelector = constructorSelectorF.get(instantiationScheme);
      
      Field constructorCacheF = constructorSelector.getClass().getDeclaredField("constructorCache");
      constructorCacheF.setAccessible(true);
      clearBuildInMemoryCache(constructorCacheF.get(constructorSelector), loader);
    }
    catch (Exception e) {
      logger.warn("Failed to cleanup after gradle internals. "
          + "You might notice an increased memory usage", e);
    }
  }
  
  /**
   * remove all classes loaded by a given classloader from the valuesForThisSession map/cache
   * @param deserializationConstructorCache most likely a DefaultCrossBuildInMemoryCache
   * @param loader the classloader
   * @throws ReflectiveOperationException when the internal api changes
   */
  protected void clearBuildInMemoryCache(Object deserializationConstructorCache, ClassLoader loader) throws ReflectiveOperationException {
    Field valuesForThisSessionF = deserializationConstructorCache.getClass().getSuperclass()
        .getDeclaredField("valuesForThisSession");
    valuesForThisSessionF.setAccessible(true);
    Map<Object, Object> valuesForThisSession =
        (Map<Object, Object>) valuesForThisSessionF.get(deserializationConstructorCache);
    Iterator<?> it = valuesForThisSession.keySet().iterator();
    while (it.hasNext()) {
      Object e = it.next();
      if (e instanceof Class<?> cl && cl.getClassLoader() == loader) {
        it.remove();
      }
    }
  }

  protected ClassLoader getClassLoader(URLClassLoader contextClassLoader,
                                       Supplier<FileCollection> supplier) {
    // Merge the extra classpath with the current classpath
    URL[] urls = Stream.concat(supplier.get().getFiles().stream().map(f -> {
      try {
        return f.toURI().toURL();
      } catch (MalformedURLException e) {
        throw new RuntimeException(e.getMessage(), e);
      }
    }), Arrays.stream(contextClassLoader.getURLs())).toArray(URL[]::new);
    return new IsolatedURLClassLoader(urls, contextClassLoader, getPassThroughPackages());
  }

  /**
   * The isolated classloader for a work action is based on the classloader of the work action class:
   * The context classloader is the one of the code submitting the work (e.g., a build script's
   * {@code doLast}), which does not necessarily contain the work action.
   *
   * @return the classloader to base the isolated classloader for the given work action on
   */
  protected ClassLoader getParentClassLoaderFor(Class<?> workActionClass) {
    ClassLoader loader = workActionClass.getClassLoader();
    if (loader instanceof URLClassLoader) {
      return loader;
    }
    return Thread.currentThread().getContextClassLoader();
  }

  /**
   * @return a set of packages which may be loaded from the context classloader
   * (and thus are not isolated)
   */
  protected Set<String> getPassThroughPackages() {
    return Sets.newHashSet(
            "org.gradle", // anything from gradle (to pack/unpack data)
            "java.net.http" // the java.net.http module (not provided as an ClassLoader#URL)
    );
  }

  public void doExecuteWorkAction(UUID actionUUID) {
    long timeWaited = System.currentTimeMillis();
    try {
      // In case we run into the limit of maximum concurrent MontiCore Generation actions,
      // we wait until another generation has concluded
      semaphore.acquire();
    } catch (InterruptedException e) {
      // Unable to acquire slot to run -> abort
      passThrowableAlong(e);
    }
    timeWaited = System.currentTimeMillis() - timeWaited;
    try {
      ActualTaskInfo<?> info = Objects.requireNonNull(taskInfoMap.remove(actionUUID), "WorkAction with UUID " + actionUUID + " was never registered. This is an internal error.");
      doExecuteWorkAction(info, timeWaited);
    } finally {
      semaphore.release();
    }
  }

  void doExecuteWorkAction(ActualTaskInfo<?> info, long timeWaitedForSemaphore) {

    Class<? extends WorkParameters> parameterTypeNotIsolated =
            isolationScheme.parameterTypeFor(info.workActionClass);

    // Unsafe, as they are still in the wrong classloader
    WorkParameters parametersUnsafe = parameterTypeNotIsolated == null ? null
            : info.instantiatorFactory.decorateLenient(
                    info.services)
            .newInstance(parameterTypeNotIsolated);
    if (parametersUnsafe != null) {
      info.parameterAction.execute(parametersUnsafe);
    }


    Isolatable<WorkParameters> paramIsol = serviceRegistry.get(IsolatableFactory.class).isolate(parametersUnsafe);

    IsolatableSerializerRegistryWrapper isolatableSerializerRegistry = getIsolatableSerializerRegistryWrapper();

    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    Serializer serializer = isolatableSerializerRegistry.build(paramIsol.getClass());
    try {
      serializer.write(new OutputStreamBackedEncoder(bos), paramIsol);
    } catch (Exception e) {
      throw new RuntimeException("Failed to serialize " + info.workActionClass.getName() + " " + parameterTypeNotIsolated.getName() + " with " + parametersUnsafe.getClass(), e);
    }

    String prefix = getWorkQueueParameter(parametersUnsafe, "getPrefix").orElse("[WA]");

    String uniqueId = getWorkQueueParameter(parametersUnsafe, "getStatsUniqueName").orElse("?");

    uniqueId += "," + timeWaitedForSemaphore + "ms";
    
    executeInClassloader(getParentClassLoaderFor(info.workActionClass), () -> {
          
          final ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
          try {
            Isolatable<?> params = isolatableSerializerRegistry.readIsolatable(
                new InputStreamBackedDecoder(new ByteArrayInputStream(bos.toByteArray())));
            
            // finished params init
            
            // Create the WorkAction itself
            
            // instantiate within the new classloader
            
            // prepare instantiator to set parameters
            
            Class<? extends WorkParameters> paramTypeIsolated =
                (Class<? extends WorkParameters>) contextClassLoader.loadClass(
                    parameterTypeNotIsolated.getName());
            
            ServiceLookup instantiationServices;

            try {
              // Gradle 9: whiteListPolicy parameter was removed
              instantiationServices = (ServiceLookup) IsolationScheme.class.getMethod("servicesForImplementation", Object.class, ServiceLookup.class)
                  .invoke(isolationScheme, params.coerce(paramTypeIsolated), info.services);
              // we could consider compiling different classes against different gradle api versions?
            } catch (NoSuchMethodException error) {
              // Gradle 9: removed shorthand notation without required additionalAllowedServices collection
              instantiationServices = (ServiceLookup) IsolationScheme.class.getMethod("servicesForImplementation", Object.class, ServiceLookup.class, Collection.class)
                  .invoke(isolationScheme, params.coerce(paramTypeIsolated), info.services, Collections.emptyList());
            }
            
            Instantiator instantiator = info.instantiatorFactory.inject(instantiationServices);
            
            // Load a fresh instance of this class
            Class<? extends WorkAction> c = (Class<? extends WorkAction>) contextClassLoader.loadClass(
                info.workActionClass.getName());
            WorkAction<?> action = instantiator.newInstance(c);
            action.execute();
          }
          catch (ClassNotFoundException | NoClassDefFoundError e) {
            // This exception might indicate a possible problem with our classloader -> ALu
            throw new RuntimeException(
                "Potential classloader issue in CL " + contextClassLoader + " with classpath "
                    + info.classPath.getFiles(), e);
          }
          catch (Exception e) {
            passThrowableAlong(e);
          }
        }, prefix, uniqueId,
        f -> f.minus(info.classPath).getFiles().isEmpty() && info.classPath.minus(f).getFiles()
            .isEmpty(), // check if the difference between the classpaths is empty
        () -> info.classPath);
  }

  /**
   * Reads a property of the {@link CachedIsolatedWorkQueue.WorkQueueParameters}.
   * The parameters might implement the {@link CachedIsolatedWorkQueue.WorkQueueParameters} interface
   * of another classloader (in case the plugin is loaded by multiple classloaders),
   * which is why the interface is matched by its name.
   *
   * @param parameters the parameters of a work action
   * @param getter     the name of the (property) getter within {@link CachedIsolatedWorkQueue.WorkQueueParameters}
   * @return the value of the property, if present
   */
  protected Optional<String> getWorkQueueParameter(@Nullable WorkParameters parameters, String getter) {
    if (parameters == null) {
      return Optional.empty();
    }
    Class<?> wqpInterface = findInterfaceByName(parameters.getClass(),
        CachedIsolatedWorkQueue.WorkQueueParameters.class.getName());
    if (wqpInterface == null) {
      return Optional.empty();
    }
    try {
      Object property = wqpInterface.getMethod(getter).invoke(parameters);
      if (property instanceof Provider<?> providerProp) {
        return Optional.ofNullable(providerProp.getOrNull()).map(Object::toString);
      }
    } catch (ReflectiveOperationException | RuntimeException e) {
      logger.debug("Unable to read {} of the work parameters {}", getter, parameters.getClass(), e);
    }
    return Optional.empty();
  }

  @Nullable
  protected static Class<?> findInterfaceByName(Class<?> type, String name) {
    for (Class<?> c = type; c != null; c = c.getSuperclass()) {
      for (Class<?> i : c.getInterfaces()) {
        if (i.getName().equals(name)) {
          return i;
        }
        Class<?> r = findInterfaceByName(i, name);
        if (r != null) {
          return r;
        }
      }
    }
    return null;
  }

  /**
   * Loads a class and runs a given method in an isolated class loader
   * Requires the class and method name as Strings,
   * such that we do not load them from an existing parent classloader
   *
   * @param prefix    Prefixes this string via a {@link PrefixStream}
   * @param uniqueId  Uniqueid for tracking via the stats
   * @param predicate allows to check for additional elements, such as classpath
   * @param supplier  allows to set the additional arguments for a new loader
   */
  protected void executeInClassloader(Runnable runnable, @Nullable String prefix,
                                      @Nullable String uniqueId,
                                      Predicate<FileCollection> predicate, Supplier<FileCollection> supplier) {
    executeInClassloader(Thread.currentThread().getContextClassLoader(), runnable, prefix, uniqueId,
        predicate, supplier);
  }

  /**
   * Runs a given runnable in an isolated class loader
   *
   * @param parent    the classloader the isolated classloader is based on
   * @param prefix    Prefixes this string via a {@link PrefixStream}
   * @param uniqueId  Uniqueid for tracking via the stats
   * @param predicate allows to check for additional elements, such as classpath
   * @param supplier  allows to set the additional arguments for a new loader
   */
  protected void executeInClassloader(ClassLoader parent, Runnable runnable, @Nullable String prefix,
                                      @Nullable String uniqueId,
                                      Predicate<FileCollection> predicate, Supplier<FileCollection> supplier) {
    final Thread currentThread = Thread.currentThread();
    ClassLoader originalClassLoader = currentThread.getContextClassLoader();
    UUID uuid = null;
    // The finally block is also reached if getLoader fails, i.e., before the prefix was set
    boolean prefixActive = false;
    try (IIsolationData isolationData = getLoader(parent, predicate, supplier, uniqueId)) {
      uuid = isolationData.getUUID();
      currentThread.setContextClassLoader(isolationData.getClassLoader());

      // set the prefix for the printing
      if (prefix != null) {
        // The prefix is stored per thread (and shared between all proxies):
        // System.err/out might be replaced (by Gradle) while this action is running,
        // in which case we re-install a new proxy (see #finished)
        PrintStreamThreadProxy.setThreadPrefix(prefix);
        this.activePrefixedActions.incrementAndGet();
        prefixActive = true;
        ensureStreamProxiesInstalled();
      }
      stats.track(CachedIsolationStats.EventKind.START, uuid, maximumLoadersFromConfig, this.internalRunners, uniqueId);

      // Use doPrivileged() to avoid spawned threads inheriting the
      // AccessControlContext of the current thread.
      // No privileged actions are actually performed.
      // Reason: among the ProtectionDomains of the thread will otherwise be a
      // reference to the Isolated and/or children Groovy Classloader,
      // preventing the GC from reclaiming said Classloader with all its
      // loaded objects
      AccessController.doPrivileged((PrivilegedAction<Object>) () -> {
        try {
          // Prepare for the cleanup after <a href="https://bugs.openjdk.org/browse/JDK-8078641">JDK-8078641</a>
          // Load the MethodHandleImpl class into the isolated classloader
          // as the GroovyInterpreter will otherwise load it within its
          // ClassLoaders, resulting in it being not accessible to this outer CL
          isolationData.getClassLoader().loadClass("java.lang.invoke.MethodHandleImpl");
        } catch (ReflectiveOperationException ignored) {
        }
        runnable.run();
        return null;
        // Continue with the modified AccessControlContext
      }, new AccessControlContext(NO_DOMAINS_ACCESS_CONTROL_CONTEXT, combiner));
    } finally {
      if (prefixActive) {
        // Reset this threads prefix
        PrintStreamThreadProxy.resetThreadPrefix();
        this.activePrefixedActions.decrementAndGet();
      }
      currentThread.setContextClassLoader(originalClassLoader);
      stats.track(CachedIsolationStats.EventKind.DONE, uuid, maximumLoadersFromConfig, this.internalRunners);
    }
  }

  /**
   * A {@link DomainCombiner} which removes inner class loaders from a Threads
   * {@link AccessControlContext}
   * <p>
   * The {@link #isClassLoaderOrChild(ClassLoader)} method filters said
   * child class loaders.
   */
  protected DomainCombiner combiner = (currentDomains, assignedDomains) -> {
    // The assigned Domains should be equivalent to NO_DOMAINS or null,
    // but groovy uses AccessController.doPrivileged itself, causing
    // the UpdateCheckerRunnable to be assigned its current domains
    // We thus skip them, as otherwise the context loader leaks
    if (currentDomains == null) {
      return null;
    }
    final List<ProtectionDomain> combinedWithoutIsolated = new ArrayList<>();
    for (ProtectionDomain protectionDomain : currentDomains) {
      if (protectionDomain.getClassLoader() == null || !isClassLoaderOrChild(
              protectionDomain.getClassLoader())) {
        combinedWithoutIsolated.add(protectionDomain);
      }
    }
    return combinedWithoutIsolated.toArray(new ProtectionDomain[0]);
  };

  /**
   * @return true if said class loader should not be included in an {@link AccessControlContext}
   */
  protected boolean isClassLoaderOrChild(ClassLoader classloader) {
    if (classloader == null) {
      return false;
    }
    // Note: We are unable to compare using the class object due to classloaders
    return classloader.getClass().getName().equals(IsolatedURLClassLoader.class.getName())
            || classloader.getClass().getName().equals("groovy.lang.GroovyClassLoader$InnerLoader");
  }

  @SuppressWarnings("unchecked")
  protected <E extends Throwable> void passThrowableAlong(Throwable e) throws E {
    throw (E) e;
  }

  /**
   * The number of currently running work actions with an output prefix
   */
  protected final AtomicInteger activePrefixedActions = new AtomicInteger();

  /**
   * Ensures that System.err and System.out are {@link PrintStreamThreadProxy}s
   * (such that the per-thread prefixes are applied)
   */
  protected void ensureStreamProxiesInstalled() {
    getOrReplaceErr();
    getOrReplaceOut();
  }

  /**
   * See {@link PrintStreamThreadProxy}
   *
   * @return the wrapped error stream
   */
  protected synchronized PrintStreamThreadProxy getOrReplaceErr() {
    synchronized (System.err) { // make sure we lock onto System.err too
      if (System.err instanceof PrintStreamThreadProxy already) {
        return already;
      }
      PrintStreamThreadProxy newProxy = new PrintStreamThreadProxy(System.err);
      System.setErr(newProxy);
      return newProxy;
    }
  }

  /**
   * See {@link PrintStreamThreadProxy}
   *
   * @return the wrapped error stream
   */
  protected synchronized PrintStreamThreadProxy getOrReplaceOut() {
    synchronized (System.out) { // make sure we lock onto System.out too
      if (System.out instanceof PrintStreamThreadProxy already) {
        return already;
      }
      PrintStreamThreadProxy newProxy = new PrintStreamThreadProxy(System.out);
      System.setOut(newProxy);
      return newProxy;
    }
  }

  /**
   * Redirect a print stream into a prefix stream.
   * ThreadLocalPrintStream is used to support multiple threads
   * @deprecated remove after 7.10.0
   */
  @Deprecated
  protected void redirectStream(PrintStreamThreadProxy ps, String prefix) {
    ps.setRedirect(new PrefixStream(ps.getOriginal(), prefix));
  }

  public <T extends WorkParameters> void register(UUID uuid,
                                                  Class<? extends WorkAction<T>> workActionClass, Action<? super T> parameterAction,
                                                  InstantiatorFactory instantiatorFactory, ServiceRegistry serviceRegistry,
                                                  FileCollection classPath) {

    this.taskInfoMap.put(uuid,
            new CachedQueueService.ActualTaskInfo(workActionClass, parameterAction,
                    Objects.requireNonNull(instantiatorFactory, "instantiatorFactory"),
                    Objects.requireNonNull(serviceRegistry, "serviceRegistry"), classPath));
  }

  public static class ActualTaskInfo<T extends WorkParameters> {

    final Class<? extends WorkAction<T>> workActionClass;
    final Action<? super WorkParameters> parameterAction;
    public InstantiatorFactory instantiatorFactory;
    public ServiceRegistry services;
    public FileCollection classPath;

    public ActualTaskInfo(Class<? extends WorkAction<T>> workActionClass,
                          Action<? super WorkParameters> parameterAction, InstantiatorFactory instantiatorFactory,
                          ServiceRegistry serviceRegistry, FileCollection classPath) {
      this.workActionClass = workActionClass;
      this.parameterAction = parameterAction;
      this.instantiatorFactory = instantiatorFactory;
      this.services = serviceRegistry;
      this.classPath = classPath;
    }
  }

  protected static class IsolationData implements IIsolationData {

    protected ClassLoader classLoader;

    protected ClassLoader parentClassLoader;

    protected boolean running;

    protected long lastRun = System.currentTimeMillis();

    protected FileCollection extraData;

    protected final UUID uuid = UUID.randomUUID();

    @Override
    public ClassLoader getClassLoader() {
      return classLoader;
    }

    @Override
    public boolean isRunning() {
      return this.running;
    }

    @Override
    public void setRunning(boolean r) {
      this.running = r;
    }

    @Override
    public FileCollection getExtraData() {
      return extraData;
    }

    @Override
    public long getLastRun() {
      return lastRun;
    }

    @Override
    public UUID getUUID() {
      return uuid;
    }

    @Override
    public ClassLoader getParentClassLoader() {
      return parentClassLoader;
    }

    @Override
    public void cleanUp() {
      this.classLoader = null;
      this.parentClassLoader = null;
      this.extraData = null;
    }

    @Override
    public void close() {
      this.running = false;
      this.lastRun = System.currentTimeMillis();
    }
  }

  protected interface IIsolationData extends AutoCloseable {

    ClassLoader getClassLoader();

    /**
     * @return the classloader the isolated classloader is based on
     */
    default ClassLoader getParentClassLoader() {
      return null;
    }

    boolean isRunning();

    void setRunning(boolean r);

    FileCollection getExtraData();

    void cleanUp();

    long getLastRun();

    UUID getUUID();

    @Override
    void close();
  }

  protected static int guessInitialMaxParallel() {
    // We generously estimate 150MB of memory usage per concurrent worker execution
    // This memory footprint includes the runtime object, as well as overhead for loading classes, the jars
    // within the classpath, etc.
    long leftOverMemory = Runtime.getRuntime().maxMemory() - Runtime.getRuntime().totalMemory();
    // But as a note: metaspace is GCed/managed by the JVM, so we actually have no idea how many classes we could load
    final int estimated_memory_usage_in_mb = 150; // from testing, 512 MB allows ~2 parallel workers (XML DSL)
    // We always allow 2 parallel workers by default (use CONCURRENT_MC_PROPERTY to increase/decrease this value)
    // In the future: Move this limit to a per-workqueue basis - as in "do I have 150MB available?"
    return (int) Math.max(2, leftOverMemory / (estimated_memory_usage_in_mb*1000*1000));
  }
  
  protected static IsolationScheme<WorkAction<?>, WorkParameters> createNewIsolationScheme() {
    // Gradle 9.6.0 and 9.6.1 use a modified constructor signature with an additional parameter.
    // However, it is reverted for 9.7.0.
    try {
      try {
        Constructor<?> constructor =
            IsolationScheme.class.getConstructor(Class.class, Class.class, Class.class);
        return Cast.uncheckedCast(constructor.newInstance(WorkAction.class, WorkParameters.class,
            WorkParameters.None.class));
      }
      catch (NoSuchMethodException ex) {
        Constructor<?> constructor =
            IsolationScheme.class.getConstructor(Class.class, Class.class, Class.class,
                Object.class);
        return Cast.uncheckedCast(constructor.newInstance(WorkAction.class, WorkParameters.class,
            WorkParameters.None.class, ValueSourceParameters.None.class));
      }
    }
    catch (NoSuchMethodException ex) {
      throw new RuntimeException("Gradle version currently unsupported", ex);
    }
    catch (InstantiationException | IllegalAccessException | InvocationTargetException ex) {
      throw new RuntimeException("Failed to create IsolationScheme", ex);
    }
  }

  @Override
  public void started(BuildOperationDescriptor buildOperationDescriptor, OperationStartEvent operationStartEvent) {
    // noop
  }

  @Override
  public void progress(OperationIdentifier operationIdentifier, OperationProgressEvent operationProgressEvent) {
    // noop
  }

  @Override
  public void finished(BuildOperationDescriptor buildOperationDescriptor, OperationFinishEvent operationFinishEvent) {
    if (this.activePrefixedActions.get() > 0) {
      // Gradle might have restored System.err/out (e.g., after a task has finished),
      // while some work actions (of other tasks) are still running => re-install our proxies
      ensureStreamProxiesInstalled();
    }
    if (buildOperationDescriptor.getDetails() instanceof RunRootBuildWorkBuildOperationType.Details) {
      stats.track(CachedIsolationStats.EventKind.BUILT_DONE, null, maximumLoadersFromConfig, this.internalRunners);
      this.markForErasure();
      // Note: we could/should push the stats to somewhere?
    }
  }

  public String getStats() {
    return stats.asJson(new Gson());
  }

  /**
   * Mark all internal runers as ready to be unloaded
   */
  public void markForErasure() {
    logger.debug("Marking forErasure");
    this.internalRunners.forEach(r -> ((IsolationData) r).lastRun = 0);
  }


  /**
   * @deprecated does not lazily (re-)initialize this service - see
   * {@link ICachedQueueService#newWorkQueue(WorkerExecutor, ServiceRegistry, FileCollection)}.
   */
  @Deprecated
  @Override
  public WorkQueue newWorkQueue(WorkerExecutor workerExecutor, FileCollection extraClasspathElement) {
    Objects.requireNonNull(workerExecutor, "worker executor must not be null");
    Objects.requireNonNull(serviceRegistry, "serviceRegistry must not be null");
    return new CachedIsolatedWorkQueue(workerExecutor.noIsolation(),
            serviceRegistry.get(InstantiatorFactory.class),
            serviceRegistry,
            this.providerSelf,
            extraClasspathElement);
  }

  /**
   * Construct a new WorkQueue
   *
   * @param workerExecutor        the worker executor to use
   * @param currentServiceRegistry a {@link ServiceRegistry} freshly injected into the calling
   *                              task, used to lazily (re-)initialize this service if it was
   *                              never initialized for this build (see {@link #ensureInitialized})
   * @param extraClasspathElement the classpath elements to use
   * @return a new {@link WorkQueue}
   */
  @Override
  public WorkQueue newWorkQueue(WorkerExecutor workerExecutor, ServiceRegistry currentServiceRegistry, FileCollection extraClasspathElement) {
    Objects.requireNonNull(workerExecutor, "worker executor must not be null");
    ensureInitialized(currentServiceRegistry);
    return new CachedIsolatedWorkQueue(workerExecutor.noIsolation(),
            serviceRegistry.get(InstantiatorFactory.class),
            serviceRegistry,
            this.providerSelf,
            extraClasspathElement);
  }
  
  // Gradle Version compat
  protected IsolatableSerializerRegistryWrapper getIsolatableSerializerRegistryWrapper() {
    return new IsolatableSerializerRegistryWrapper(this.serviceRegistry.get(getIsolatableSerializerRegistryClass()));
  }
  
  protected Class<?> getIsolatableSerializerRegistryClass() {
    try {
      return Class.forName("org.gradle.workers.internal.IsolatableSerializerRegistry");
    }
    catch (ClassNotFoundException e) {
      try {
        return Class.forName("org.gradle.internal.snapshot.impl.IsolatableSerializerRegistry");
      }
      catch (ClassNotFoundException ex) {
        throw new IllegalStateException(ex);
      }
    }
  }
  
  /**
   * Wrapper around gradle internals.
   * Must not refer to gradle internal classes to avoid errors during plugin-ASM-phase
   */
  protected static class IsolatableSerializerRegistryWrapper {
    
    final Object instance;
    
    IsolatableSerializerRegistryWrapper(Object instance) {
      this.instance = instance;
    }
    
    <T> Serializer<T> build(Class<T> baseType) {
      try {
        return (Serializer<T>) instance.getClass().getMethod("build", Class.class)
            .invoke(instance, baseType);
      }
      catch (ReflectiveOperationException e) {
        throw new IllegalStateException("Failed to wrap IsolatableSerializerRegistry", e);
      }
    }
    
    Isolatable<?> readIsolatable(Decoder decoder) {
      try {
        return (Isolatable<?>) instance.getClass().getMethod("readIsolatable", Decoder.class)
            .invoke(instance, decoder);
      }
      catch (ReflectiveOperationException e) {
        throw new IllegalStateException("Failed to wrap IsolatableSerializerRegistry", e);
      }
    }
  }
}
