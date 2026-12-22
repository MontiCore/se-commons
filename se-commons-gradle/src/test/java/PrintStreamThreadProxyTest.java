/* (c) https://github.com/MontiCore/monticore */

import de.monticore.gradle.internal.io.PrintStreamThreadProxy;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

public class PrintStreamThreadProxyTest {

  /**
   * Gradle's worker threads outlive a build (and thus the classloader of our plugin).
   * After the prefix is reset, such a thread must no longer reference our classes.
   */
  @Test
  public void testPrefixDoesNotLeakClassloader() throws Exception {
    ExecutorService longLivingThread = Executors.newSingleThreadExecutor();
    try {
      WeakReference<ClassLoader> pluginClassLoader = printWithPrefix(longLivingThread);
      // Ensure that the thread no longer holds onto the previous job
      longLivingThread.submit(() -> {
      }).get();

      for (int i = 0; i < 100 && pluginClassLoader.get() != null; i++) {
        System.gc();
        Thread.sleep(50);
      }
      assertNull(pluginClassLoader.get(), "The plugin classloader is still reachable");
    } finally {
      longLivingThread.shutdownNow();
    }
  }

  /**
   * Uses the proxy of a new classloader within the given thread.
   * A separate method, such that no local variables reference the classloader afterwards.
   */
  protected WeakReference<ClassLoader> printWithPrefix(ExecutorService thread) throws Exception {
    URL classes = PrintStreamThreadProxy.class.getProtectionDomain().getCodeSource().getLocation();
    try (URLClassLoader loader = new URLClassLoader(new URL[] { classes },
        ClassLoader.getPlatformClassLoader())) {
      Class<?> proxyClass = loader.loadClass(PrintStreamThreadProxy.class.getName());
      Constructor<?> constructor = proxyClass.getConstructor(PrintStream.class);
      Method setPrefix = proxyClass.getMethod("setThreadPrefix", String.class);
      Method resetPrefix = proxyClass.getMethod("resetThreadPrefix");

      ByteArrayOutputStream output = new ByteArrayOutputStream();
      // Gradle might replace System.out while an action is running, resulting in a second proxy
      PrintStream first = (PrintStream) constructor.newInstance(new PrintStream(output));
      PrintStream second = (PrintStream) constructor.newInstance(new PrintStream(output));

      thread.submit(() -> {
        setPrefix.invoke(null, "[prefix]");
        first.println("first");
        second.println("second");
        resetPrefix.invoke(null);
        second.println("third");
        return null;
      }).get();

      assertEquals(String.join(System.lineSeparator(),
          "[prefix]first", "[prefix]second", "third", ""), output.toString());
      return new WeakReference<>(loader);
    }
  }
}
