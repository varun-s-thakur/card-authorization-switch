package cardswitch.acquirer;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.io.PrintStream;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.HistogramLogWriter;

/**
 * What the threads of a load run saw: the counts and the two histograms. Every method is
 * synchronized, and none of them does anything slow while the run lasts. The report and the file
 * are written after it (docs/design.md section 38).
 *
 * <p>The figures are those of the measured part. Of the warm-up only the number of requests and of
 * answers is kept. A message that answers nothing has no request, so those of the whole run are
 * counted.
 */
final class LoadTally {

  /** A send lag above this at the 99th percentile gets a warning in the report. */
  private static final long LATE_SENDS = MILLISECONDS.toNanos(10);

  /** Three significant digits, as HdrHistogram's own tools use by default. */
  private static final int DIGITS = 3;

  private static final double NANOS_PER_MILLI = MILLISECONDS.toNanos(1);

  /** From the planned send time to the answer, in nanoseconds. */
  private final Histogram latency = new Histogram(DIGITS);

  /** From the planned send time to the send, in nanoseconds. */
  private final Histogram lag = new Histogram(DIGITS);

  private final Map<String, Long> codes = new TreeMap<>();
  private long sent;
  private long answered;
  private long timedOut;
  private long lost;
  private long unmatched;
  private long waitedForAPlace;
  private long longestWrite;
  private long warmupAnswered;

  /** When the last answer of the measured part came. */
  private long lastAnswer = Long.MIN_VALUE;

  synchronized void sent(boolean measured, long lagNanos) {
    if (measured) {
      sent++;
      lag.recordValue(Math.max(0, lagNanos));
    }
  }

  /** The write of a request failed, so it does not count as sent. Its lag stays. */
  synchronized void notSentAfterAll(boolean measured) {
    if (measured) {
      sent--;
    }
  }

  synchronized void answered(boolean measured, String code, long latencyNanos, long at) {
    if (measured) {
      answered++;
      latency.recordValue(Math.max(0, latencyNanos));
      codes.merge(code, 1L, Long::sum);
      lastAnswer = Math.max(lastAnswer, at);
    } else {
      warmupAnswered++;
    }
  }

  synchronized void timedOut(boolean measured) {
    if (measured) {
      timedOut++;
    }
  }

  synchronized void lost(boolean measured) {
    if (measured) {
      lost++;
    }
  }

  synchronized void unmatched() {
    unmatched++;
  }

  synchronized void waitedForAPlace(boolean measured) {
    if (measured) {
      waitedForAPlace++;
    }
  }

  synchronized void wrote(boolean measured, long nanos) {
    if (measured) {
      longestWrite = Math.max(longestWrite, nanos);
    }
  }

  /** True if every request of the plan got its answer, the warm-up included. */
  synchronized boolean allAnswered(LoadPlan plan) {
    return answered + warmupAnswered == plan.requests();
  }

  /**
   * @param measureFrom when the first measured request was due
   */
  synchronized void report(LoadPlan plan, long measureFrom, PrintStream out) {
    long planned = plan.measuredRequests();
    long without = planned - answered;
    if (!plan.warmup().isZero()) {
      out.println("warm-up: planned=" + plan.warmupRequests() + " answered=" + warmupAnswered);
    }
    out.println(
        "planned="
            + planned
            + " sent="
            + sent
            + " answered="
            + answered
            + " unmatched="
            + unmatched);
    out.println(
        "no answer: timeout="
            + timedOut
            + " connection-lost="
            + lost
            + " not-sent="
            + (planned - sent));
    StringBuilder byCode = new StringBuilder("codes:");
    codes.forEach((code, count) -> byCode.append(' ').append(code).append('=').append(count));
    out.println(byCode);
    double seconds = seconds(plan, measureFrom);
    out.println(
        "reached "
            + oneDecimal(answered / seconds)
            + " answers/s over "
            + oneDecimal(seconds)
            + " s");
    out.println(
        "latency ms from the planned send time ("
            + answered
            + " answered, "
            + without
            + " without an answer and not in these figures): "
            + percentiles(latency));
    out.println(
        "send lag ms: p99="
            + millis(lag.getValueAtPercentile(99))
            + " max="
            + millis(lag.getMaxValue())
            + "; longest write ms="
            + millis(longestWrite)
            + "; requests that waited for a place: "
            + waitedForAPlace);
    if (lag.getValueAtPercentile(99) > LATE_SENDS) {
      out.println(
          "warning: sends were late, so the rate was not steady. The latencies still count from the"
              + " plan. If no request waited for a place and no write was long, the generator was"
              + " late and not the switch.");
    }
  }

  /** Writes the latencies in HdrHistogram's log format, with values in nanoseconds. */
  synchronized void write(LoadPlan plan, PrintStream file) {
    HistogramLogWriter writer = new HistogramLogWriter(file);
    writer.outputComment("latency from the planned send time, in ns; max column in ms");
    writer.outputLogFormatVersion();
    writer.outputLegend();
    double from = plan.warmup().toSeconds();
    writer.outputIntervalHistogram(from, from + plan.duration().toSeconds(), latency);
  }

  /**
   * The length of the measured part: as planned, or longer if the answers of it went on coming
   * after it, so that a switch that fell behind does not look as if it had kept up.
   */
  private double seconds(LoadPlan plan, long measureFrom) {
    Duration measured = plan.duration();
    if (lastAnswer != Long.MIN_VALUE) {
      Duration untilLast = Duration.ofNanos(lastAnswer - measureFrom);
      if (untilLast.compareTo(measured) > 0) {
        measured = untilLast;
      }
    }
    return (double) measured.toNanos() / SECONDS.toNanos(1);
  }

  private static String percentiles(Histogram histogram) {
    if (histogram.getTotalCount() == 0) {
      return "none";
    }
    return "p50="
        + millis(histogram.getValueAtPercentile(50))
        + " p90="
        + millis(histogram.getValueAtPercentile(90))
        + " p99="
        + millis(histogram.getValueAtPercentile(99))
        + " p99.9="
        + millis(histogram.getValueAtPercentile(99.9))
        + " max="
        + millis(histogram.getMaxValue());
  }

  private static String millis(long nanos) {
    return oneDecimal(nanos / NANOS_PER_MILLI);
  }

  private static String oneDecimal(double value) {
    return String.format(Locale.ROOT, "%.1f", value);
  }
}
