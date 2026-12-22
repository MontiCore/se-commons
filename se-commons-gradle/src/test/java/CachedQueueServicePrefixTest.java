/* (c) https://github.com/MontiCore/monticore */

import de.monticore.gradle.queue.CachedQueueService;
import org.gradle.api.services.BuildServiceParameters;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class CachedQueueServicePrefixTest {

  /**
   * If no isolated classloader can be created, the number of active prefixed actions must not
   * change: Otherwise, the prefixes of all further actions of this build might get lost.
   */
  @Test
  @ResourceLock(Resources.SYSTEM_OUT)
  @ResourceLock(Resources.SYSTEM_ERR)
  public void testFailingLoaderKeepsActivePrefixCount() throws Exception {
    PrintStream out = System.out;
    PrintStream err = System.err;
    TestService service = new TestService();
    try (URLClassLoader urlParent = new URLClassLoader(new URL[0])) {
      ClassLoader notAnUrlClassLoader = new ClassLoader() {
      };
      assertThrows(IllegalStateException.class, () -> service.run(notAnUrlClassLoader, () -> {
      }));
      assertEquals(0, service.activeActions());

      AtomicInteger whileRunning = new AtomicInteger(-1);
      service.run(urlParent, () -> whileRunning.set(service.activeActions()));
      assertEquals(1, whileRunning.get());
      assertEquals(0, service.activeActions());
    } finally {
      System.setOut(out);
      System.setErr(err);
    }
  }

  protected static class TestService extends CachedQueueService {

    void run(ClassLoader parent, Runnable runnable) {
      executeInClassloader(parent, runnable, "[test]", "test", f -> true, () -> null);
    }

    int activeActions() {
      return activePrefixedActions.get();
    }

    @Override
    protected ClassLoader getClassLoader(URLClassLoader parent,
        java.util.function.Supplier<org.gradle.api.file.FileCollection> supplier) {
      return parent;
    }

    @Override
    public BuildServiceParameters.None getParameters() {
      return null;
    }
  }
}
