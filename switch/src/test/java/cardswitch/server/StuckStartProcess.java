package cardswitch.server;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

/**
 * A program that is told to stop while its start hangs, for a test to run in a JVM of its own. It
 * logs nothing before the shutdown, so the line about the start is the first of all.
 */
final class StuckStartProcess {

  private StuckStartProcess() {}

  public static void main(String[] args) {
    SwitchMain.configureLogging();
    // Never completed. The wait gives the JDK's own hook time to go first.
    SwitchMain.closeAtShutdown(
        new CompletableFuture<>(), new CountDownLatch(1), Duration.ofSeconds(1));
  }
}
