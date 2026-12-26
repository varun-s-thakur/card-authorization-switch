package cardswitch.acquirer;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

/**
 * Every line that anything in this JVM logs, at the finest level unless a test asks for less: the
 * switch, the issuer simulators and the libraries, the database driver among them. {@code
 * System.Logger} writes to java.util.logging.
 */
final class LogCapture extends Handler implements AutoCloseable {

  private final Logger root = Logger.getLogger("");
  private final Level before = root.getLevel();
  private final Formatter formatter = new SimpleFormatter();
  private final List<String> lines = new CopyOnWriteArrayList<>();
  private final List<String> finestOf = new CopyOnWriteArrayList<>();

  private LogCapture() {
    setLevel(Level.ALL);
  }

  static LogCapture start() {
    return start(Level.ALL);
  }

  /** Without the lines below a level, for a long run that would otherwise keep too many. */
  static LogCapture start(Level lowest) {
    LogCapture capture = new LogCapture();
    capture.root.addHandler(capture);
    capture.root.setLevel(lowest);
    return capture;
  }

  List<String> lines() {
    return List.copyOf(lines);
  }

  /** The loggers that wrote below {@code INFO}: proof that the fine levels were on. */
  List<String> loggersBelowInfo() {
    return List.copyOf(finestOf);
  }

  @Override
  public void publish(LogRecord record) {
    StringBuilder line =
        new StringBuilder(record.getLoggerName() + " " + formatter.formatMessage(record));
    if (record.getParameters() != null) {
      line.append(' ').append(Arrays.deepToString(record.getParameters()));
    }
    if (record.getThrown() != null) {
      StringWriter stack = new StringWriter();
      record.getThrown().printStackTrace(new PrintWriter(stack));
      line.append(' ').append(stack);
    }
    lines.add(line.toString());
    if (record.getLevel().intValue() < Level.INFO.intValue()) {
      finestOf.add(String.valueOf(record.getLoggerName()));
    }
  }

  @Override
  public void flush() {}

  @Override
  public void close() {
    root.removeHandler(this);
    root.setLevel(before);
  }
}
