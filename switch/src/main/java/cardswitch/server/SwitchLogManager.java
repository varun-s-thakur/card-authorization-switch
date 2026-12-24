package cardswitch.server;

import java.util.logging.LogManager;

/**
 * Keeps the log handlers until the switch has closed. {@link LogManager} removes them in a shutdown
 * hook of its own, which runs at the same time as the switch's, so the lines of the close would be
 * lost. {@link SwitchMain} names this class in {@code java.util.logging.manager}; the JDK creates
 * it, which is why it is public.
 */
public final class SwitchLogManager extends LogManager {

  private volatile boolean held;

  /**
   * From here on {@link #reset()} does nothing, until {@link #release()}. It also creates the
   * handlers. Otherwise the first line does, and once the JDK's shutdown hook has started it no
   * longer can: a program that had logged nothing until then would lose every line of its close.
   */
  static void hold() {
    if (getLogManager() instanceof SwitchLogManager manager) {
      manager.held = true;
      var _ = manager.getLogger("").getHandlers();
    }
  }

  /** Does the reset that was held back, which closes the handlers. */
  static void release() {
    if (getLogManager() instanceof SwitchLogManager manager) {
      manager.held = false;
      manager.reset();
    }
  }

  @Override
  public void reset() {
    if (!held) {
      super.reset();
    }
  }
}
