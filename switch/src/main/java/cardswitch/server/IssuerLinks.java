package cardswitch.server;

import static java.lang.System.Logger.Level.ERROR;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/** The links to all issuers, by issuer ID, with the threads and the watchdog they share. */
final class IssuerLinks implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(IssuerLinks.class.getName());

  /** How long {@link #close()} waits for the threads, whose sockets are closed by then. */
  private static final Duration STOP_WAIT = Duration.ofSeconds(1);

  private final ConnectionThreads threads = new ConnectionThreads();
  private final WriteWatchdog watchdog;
  // Not changed after the constructor.
  private final Map<String, IssuerLink> links = new LinkedHashMap<>();

  private IssuerLinks(
      List<IssuerAddress> issuers,
      IssuerLinkConfig config,
      Clock clock,
      LongSupplier connectionIds,
      IssuerLink.SocketSetup setup,
      DoubleSupplier random,
      IssuerLink.AnswerTimes answerTimes) {
    this.watchdog = new WriteWatchdog(config.connectionLimits().writeTimeout());
    IssuerLink.Shared shared =
        new IssuerLink.Shared(
            config, clock, connectionIds, setup, random, answerTimes, threads, watchdog);
    for (IssuerAddress issuer : issuers) {
      if (links.put(issuer.id(), new IssuerLink(issuer, shared)) != null) {
        throw new IllegalArgumentException("issuer " + issuer.id() + " is given twice");
      }
    }
  }

  /**
   * Starts to connect to every issuer and returns without waiting for any.
   *
   * @param connectionIds gives each connection its number in the log. Share it with the acquirer
   *     port, so that a {@code conn} names one connection only
   * @param answerTimes called by the thread of each purchase that got an answer
   * @throws IllegalArgumentException if two issuers have the same ID
   */
  static IssuerLinks open(
      List<IssuerAddress> issuers,
      IssuerLinkConfig config,
      Clock clock,
      LongSupplier connectionIds,
      IssuerLink.AnswerTimes answerTimes) {
    return open(
        issuers,
        config,
        clock,
        connectionIds,
        socket -> {},
        () -> ThreadLocalRandom.current().nextDouble(),
        answerTimes);
  }

  /** Without the times of the answers. */
  static IssuerLinks open(
      List<IssuerAddress> issuers,
      IssuerLinkConfig config,
      Clock clock,
      LongSupplier connectionIds) {
    return open(issuers, config, clock, connectionIds, socket -> {});
  }

  static IssuerLinks open(
      List<IssuerAddress> issuers,
      IssuerLinkConfig config,
      Clock clock,
      LongSupplier connectionIds,
      IssuerLink.SocketSetup setup) {
    return open(
        issuers,
        config,
        clock,
        connectionIds,
        setup,
        () -> ThreadLocalRandom.current().nextDouble());
  }

  /**
   * @param random from 0 to below 1, for the pauses between connects. Called by every link's thread
   */
  static IssuerLinks open(
      List<IssuerAddress> issuers,
      IssuerLinkConfig config,
      Clock clock,
      LongSupplier connectionIds,
      IssuerLink.SocketSetup setup,
      DoubleSupplier random) {
    return open(issuers, config, clock, connectionIds, setup, random, (issuerId, nanos) -> {});
  }

  private static IssuerLinks open(
      List<IssuerAddress> issuers,
      IssuerLinkConfig config,
      Clock clock,
      LongSupplier connectionIds,
      IssuerLink.SocketSetup setup,
      DoubleSupplier random,
      IssuerLink.AnswerTimes answerTimes) {
    IssuerLinks opened =
        new IssuerLinks(issuers, config, clock, connectionIds, setup, random, answerTimes);
    boolean started = false;
    try {
      opened.links.values().forEach(IssuerLink::start);
      started = true;
    } finally {
      if (!started) {
        opened.close();
      }
    }
    return opened;
  }

  /** Empty for an issuer that was not known at the start. */
  Optional<IssuerLink> get(String issuerId) {
    return Optional.ofNullable(links.get(issuerId));
  }

  /**
   * Closes every link at once, not in order: by then nothing is left to send, and the peers could
   * take their time. Every wait for an answer ends. Blocks for about two seconds at most.
   */
  @Override
  public void close() {
    links.values().forEach(IssuerLink::close);
    threads.shutdown();
    try {
      if (!threads.awaitTermination(STOP_WAIT.toNanos())) {
        LOG.log(ERROR, "event=bug error=link_threads_left_at_shutdown");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      watchdog.close();
    }
  }

  /** True once no thread of the links is left. */
  boolean isTerminated() {
    return threads.isTerminated() && watchdog.isTerminated();
  }
}
