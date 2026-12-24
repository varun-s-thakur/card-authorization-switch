package cardswitch.server;

import java.io.IOException;

/**
 * The switch as a test runs it in a JVM of its own: when its input ends, it exits, which runs the
 * shutdown hooks as Ctrl+C does. A signal can't be sent to another process on Windows.
 */
final class SwitchProcess {

  private SwitchProcess() {}

  public static void main(String[] args) {
    Thread.ofPlatform()
        .daemon()
        .name("test-input-end")
        .start(() -> {
          try {
            while (System.in.read() >= 0) {
              // Nothing is sent; only the end matters.
            }
          } catch (IOException e) {
            // A broken pipe also means that the test wants the switch gone.
          }
          System.exit(0);
        });
    SwitchMain.main(args);
  }
}
