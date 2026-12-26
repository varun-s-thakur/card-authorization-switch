package cardswitch.issuer;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** What the simulator logs while this is open. */
final class CapturedLog extends Handler implements AutoCloseable {

  // Kept here: the logging framework holds its loggers weakly.
  private final Logger logger = Logger.getLogger("cardswitch.issuer");
  private final List<String> lines = new CopyOnWriteArrayList<>();

  private final Consumer<String> onLine;

  CapturedLog() {
    this(_ -> {});
  }

  /** Calls {@code onLine} with each line, on the thread that logs it and before it goes on. */
  CapturedLog(Consumer<String> onLine) {
    this.onLine = onLine;
    logger.addHandler(this);
  }

  List<String> lines() {
    return List.copyOf(lines);
  }

  boolean has(String part) {
    return lines.stream().anyMatch(line -> line.contains(part));
  }

  @Override
  public void publish(LogRecord record) {
    lines.add(record.getMessage());
    onLine.accept(record.getMessage());
  }

  @Override
  public void flush() {}

  @Override
  public void close() {
    logger.removeHandler(this);
  }
}
