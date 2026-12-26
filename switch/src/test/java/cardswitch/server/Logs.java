package cardswitch.server;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** What one class logs while a test runs. {@code System.Logger} writes to java.util.logging. */
public final class Logs extends Handler implements AutoCloseable {

  private final Logger logger;
  private final Level levelBefore;
  private final List<LogRecord> records = new CopyOnWriteArrayList<>();

  private Logs(Logger logger) {
    this.logger = logger;
    this.levelBefore = logger.getLevel();
  }

  public static Logs of(Class<?> type) {
    Logs logs = new Logs(Logger.getLogger(type.getName()));
    logs.logger.addHandler(logs);
    return logs;
  }

  /** With the lines that are normally not logged. */
  public static Logs ofEveryLevel(Class<?> type) {
    Logs logs = of(type);
    logs.logger.setLevel(Level.ALL);
    return logs;
  }

  /** The lines at a level whose text starts with {@code start}. */
  public List<String> lines(Level level, String start) {
    return records.stream()
        .filter(r -> r.getLevel().equals(level) && r.getMessage().startsWith(start))
        .map(LogRecord::getMessage)
        .toList();
  }

  /** Every line, at any level the logger lets through. */
  public List<String> all() {
    return records.stream().map(LogRecord::getMessage).toList();
  }

  @Override
  public void publish(LogRecord record) {
    records.add(record);
  }

  @Override
  public void flush() {}

  @Override
  public void close() {
    logger.removeHandler(this);
    logger.setLevel(levelBefore);
  }
}
