package cardswitch.issuer;

import cardswitch.iso.card.TestCards;
import cardswitch.iso.frame.FrameLimits;
import java.net.InetAddress;
import java.time.Duration;
import java.util.Objects;

/**
 * Everything one simulator needs. The defaults are those of docs/design.md sections 19 and 29.
 *
 * @param address where to listen
 * @param port 0 lets the system choose one
 * @param bin the BIN of the cards
 * @param cards how many cards
 * @param seed decides the cards and every random choice
 * @param balance what each card holds at the start, in minor units
 * @param limit the largest amount of one purchase, in minor units
 * @param declinePercent how many of 100 otherwise good requests get {@code 05}
 * @param latency how long an answer waits before it is sent
 * @param slowPercent how many of 100 authorizations are answered slowly
 * @param slowDelay how long a slow answer waits, in place of the latency
 * @param dropPercent how many of 100 authorizations, and of 100 advices, lose their answer
 * @param reopenWait how long a port that is taken is tried again after {@link Outage#REFUSE}
 * @param maxConnections open connections; one more is closed at once
 * @param maxWaiting answers waiting on one connection; one more closes it
 * @param keptDecisions how many decisions are remembered for tests
 * @param keptRequests how many requests and reversals are remembered, to undo a request once
 * @param idleTimeout how long a connection may send nothing
 * @param frameLimits the limits of one message
 */
public record IssuerSimConfig(
    InetAddress address,
    int port,
    String bin,
    int cards,
    long seed,
    long balance,
    long limit,
    int declinePercent,
    Duration latency,
    int slowPercent,
    Duration slowDelay,
    int dropPercent,
    Duration reopenWait,
    int maxConnections,
    int maxWaiting,
    int keptDecisions,
    int keptRequests,
    Duration idleTimeout,
    FrameLimits frameLimits) {

  private static final int LARGEST_PORT = 0xFFFF;
  private static final int MOST_CARDS = 100_000;
  private static final long LARGEST_AMOUNT = 999_999_999_999L;
  private static final Duration LONGEST_WAIT = Duration.ofMinutes(10);
  private static final Duration ONE_MILLI = Duration.ofMillis(1);

  public IssuerSimConfig {
    Objects.requireNonNull(address, "address");
    Objects.requireNonNull(frameLimits, "frameLimits");
    check(port >= 0 && port <= LARGEST_PORT, "the port is 0 to " + LARGEST_PORT);
    check(cards >= 1 && cards <= MOST_CARDS, "the number of cards is 1 to " + MOST_CARDS);
    // Refuses a BIN outside 99 here, before anything is opened.
    TestCards.deck(bin, 1, seed);
    check(balance >= 0 && balance <= LARGEST_AMOUNT, "the balance is 0 to " + LARGEST_AMOUNT);
    check(limit >= 0 && limit <= LARGEST_AMOUNT, "the limit is 0 to " + LARGEST_AMOUNT);
    check(declinePercent >= 0 && declinePercent <= 100, "the decline percentage is 0 to 100");
    check(slowPercent >= 0 && slowPercent <= 100, "the slow percentage is 0 to 100");
    check(dropPercent >= 0 && dropPercent <= 100, "the drop percentage is 0 to 100");
    check(isWait(reopenWait), "the reopen wait is 0 to " + LONGEST_WAIT.toMillis() + " ms");
    check(isWait(latency), "the latency is 0 to " + LONGEST_WAIT.toMillis() + " ms");
    check(isWait(slowDelay), "the slow delay is 0 to " + LONGEST_WAIT.toMillis() + " ms");
    check(maxConnections >= 1, "at least one connection is needed");
    check(maxWaiting >= 1, "at least one answer must be able to wait");
    check(keptDecisions >= 1, "at least one decision must be kept");
    check(keptRequests >= 1, "at least one request must be kept");
    // Below 1 ms it would become a socket timeout of 0, which waits for ever.
    check(idleTimeout.compareTo(ONE_MILLI) >= 0, "the idle timeout is at least 1 ms");
  }

  /** A builder with the defaults of the command line, on the loopback address and any port. */
  public static Builder builder(String bin) {
    return new Builder(bin);
  }

  private static boolean isWait(Duration wait) {
    return !wait.isNegative() && wait.compareTo(LONGEST_WAIT) <= 0;
  }

  private static void check(boolean holds, String rule) {
    if (!holds) {
      throw new IllegalArgumentException(rule);
    }
  }

  /** Collects the settings. Not thread-safe. */
  public static final class Builder {

    private final String bin;
    private InetAddress address = InetAddress.getLoopbackAddress();
    private int port;
    private int cards = 100;
    private long seed = 1;
    private long balance = 1_000_000;
    private long limit = 50_000;
    private int declinePercent;
    private Duration latency = Duration.ofMillis(20);
    private int slowPercent;
    private Duration slowDelay = Duration.ofSeconds(15);
    private int dropPercent;
    private Duration reopenWait = Duration.ofSeconds(5);
    private int maxConnections = 8;
    private int maxWaiting = 1_024;
    private int keptDecisions = 10_000;
    private int keptRequests = 100_000;
    private Duration idleTimeout = Duration.ofMinutes(2);
    private FrameLimits frameLimits = FrameLimits.DEFAULT;

    private Builder(String bin) {
      this.bin = Objects.requireNonNull(bin, "bin");
    }

    public Builder address(InetAddress value) {
      this.address = value;
      return this;
    }

    public Builder port(int value) {
      this.port = value;
      return this;
    }

    public Builder cards(int value) {
      this.cards = value;
      return this;
    }

    public Builder seed(long value) {
      this.seed = value;
      return this;
    }

    public Builder balance(long value) {
      this.balance = value;
      return this;
    }

    public Builder limit(long value) {
      this.limit = value;
      return this;
    }

    public Builder declinePercent(int value) {
      this.declinePercent = value;
      return this;
    }

    public Builder latency(Duration value) {
      this.latency = value;
      return this;
    }

    public Builder slowPercent(int value) {
      this.slowPercent = value;
      return this;
    }

    public Builder slowDelay(Duration value) {
      this.slowDelay = value;
      return this;
    }

    public Builder dropPercent(int value) {
      this.dropPercent = value;
      return this;
    }

    public Builder reopenWait(Duration value) {
      this.reopenWait = value;
      return this;
    }

    public Builder maxConnections(int value) {
      this.maxConnections = value;
      return this;
    }

    public Builder maxWaiting(int value) {
      this.maxWaiting = value;
      return this;
    }

    public Builder keptDecisions(int value) {
      this.keptDecisions = value;
      return this;
    }

    public Builder keptRequests(int value) {
      this.keptRequests = value;
      return this;
    }

    public Builder idleTimeout(Duration value) {
      this.idleTimeout = value;
      return this;
    }

    public Builder frameLimits(FrameLimits value) {
      this.frameLimits = value;
      return this;
    }

    public IssuerSimConfig build() {
      return new IssuerSimConfig(
          address,
          port,
          bin,
          cards,
          seed,
          balance,
          limit,
          declinePercent,
          latency,
          slowPercent,
          slowDelay,
          dropPercent,
          reopenWait,
          maxConnections,
          maxWaiting,
          keptDecisions,
          keptRequests,
          idleTimeout,
          frameLimits);
    }
  }
}
