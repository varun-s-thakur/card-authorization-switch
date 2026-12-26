package cardswitch.server;

import static cardswitch.server.Authorizations.answerTo;
import static cardswitch.server.Authorizations.request;
import static cardswitch.server.Authorizations.stan;
import static cardswitch.server.Authorizations.with;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.server.InFlight.Place;
import cardswitch.server.IssuerReply.Answered;
import cardswitch.server.IssuerReply.NoAnswer;
import cardswitch.server.IssuerReply.NotSent;
import cardswitch.server.IssuerReply.Reason;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class IssuerLinkTest {

  /** Longer than any test runs: a wait that ends was ended by something else. */
  private static final Duration LONG = Duration.ofMinutes(5);

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-24T09:38:17Z"), ZoneOffset.UTC);

  private static final long SHUFFLE_SEED = 42;

  private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
  private final AtomicLong connectionIds = new AtomicLong();
  private ScriptedIssuer issuer;
  private IssuerLinks links;
  private IssuerLink link;

  @BeforeEach
  void startIssuer() throws IOException {
    issuer = new ScriptedIssuer();
  }

  @AfterEach
  void endEverything() throws Exception {
    if (links != null) {
      links.close();
      assertThat(links.isTerminated()).as("no thread of the links is left").isTrue();
    }
    issuer.close();
    handlers.shutdownNow();
    assertThat(handlers.awaitTermination(10, SECONDS)).as("the handlers ended").isTrue();
    if (link != null) {
      assertThat(link.freePlaces()).as("free places at the end").isEqualTo(256);
    }
  }

  /** Whether the writer is in a write for a while, because the issuer does not read. */
  private static boolean writerIsStuck(String writer) {
    for (int look = 0; look < 50; look++) {
      boolean writing =
          Thread.getAllStackTraces().entrySet().stream()
              .filter(thread -> thread.getKey().getName().equals(writer))
              .flatMap(thread -> Arrays.stream(thread.getValue()))
              .anyMatch(frame -> frame.getClassName().endsWith(".FrameWriter"));
      if (!writing) {
        return false;
      }
      LockSupport.parkNanos(2_000_000);
    }
    return true;
  }

  /** Quick to reconnect, and with no echo that a test does not expect. */
  private static IssuerLinkConfig.Builder quick() {
    return IssuerLinkConfig.builder().reconnectPause(Duration.ofMillis(5)).echoAfter(LONG);
  }

  private void open(IssuerLinkConfig.Builder config) {
    links =
        IssuerLinks.open(
            List.of(issuer.address("A")), config.build(), CLOCK, connectionIds::incrementAndGet);
    link = links.get("A").orElseThrow();
  }

  private Place place() {
    AtomicBoolean done = new AtomicBoolean();
    List<Place> taken = new ArrayList<>();
    Await.until(
        "a place on the link",
        () -> {
          link.tryAcquire()
              .ifPresent(place -> {
                taken.add(place);
                done.set(true);
              });
          return done.get();
        });
    return taken.getFirst();
  }

  /** Runs one exchange on a thread of its own, as a handler will. */
  private Future<IssuerReply> exchange(IsoMessage request, Duration timeout) {
    Place taken = place();
    return handlers.submit(() -> {
      try (taken) {
        return taken.exchange(request, timeout);
      }
    });
  }

  private static IssuerReply result(Future<IssuerReply> reply) throws Exception {
    return reply.get(20, SECONDS);
  }

  @Test
  void eachRequest_getsItsOwnAnswerWhateverTheOrder() throws Exception {
    open(quick());
    try (Peer peer = issuer.accept()) {
      List<Future<IssuerReply>> replies = new ArrayList<>();
      for (int number = 1; number <= 100; number++) {
        replies.add(exchange(request(number), LONG));
      }
      List<IsoMessage> received = new ArrayList<>();
      for (int i = 0; i < 100; i++) {
        received.add(peer.receive().orElseThrow());
      }

      Collections.shuffle(received, new Random(SHUFFLE_SEED));
      peer.send(received.stream().map(Authorizations::answerTo).toArray(IsoMessage[]::new));

      for (int number = 1; number <= 100; number++) {
        assertThat(result(replies.get(number - 1)))
            .as("shuffled with seed %d", SHUFFLE_SEED)
            .isEqualTo(new Answered(answerTo(request(number))));
      }
    }
  }

  @Test
  void wrongAnswer_doesNotEndTheWaitForTheRightOne() throws Exception {
    open(quick());
    try (Peer peer = issuer.accept()) {
      Future<IssuerReply> reply = exchange(request(1), LONG);
      IsoMessage answer = answerTo(peer.receive().orElseThrow());

      peer.send(with(answer, Field.AMOUNT, "000000099999"), answer);

      assertThat(result(reply)).isEqualTo(new Answered(answer));
    }
  }

  @Test
  void linkThatBreaks_comesBackByItself() throws Exception {
    open(quick());
    issuer.accept().close();

    try (Peer second = issuer.accept()) {
      // A place may still be of the first connection; then the request is not sent.
      AtomicInteger number = new AtomicInteger();
      Await.until(
          "an exchange on the new connection",
          () -> {
            Future<IssuerReply> reply = exchange(request(number.incrementAndGet()), LONG);
            try {
              Await.until(
                  "the request to be sent or refused", () -> reply.isDone() || hasInput(second));
              return !reply.isDone();
            } catch (AssertionError e) {
              throw new AssertionError("neither sent nor refused", e);
            }
          });
      IsoMessage received = second.receive().orElseThrow();
      assertThat(received).isEqualTo(request(number.get()));
      second.send(answerTo(received));
      Await.until("the place to be free", () -> link.freePlaces() == 256);
    }
  }

  private static boolean hasInput(Peer peer) {
    try {
      return peer.available() > 0;
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  void whenTheIssuerIsAway_thereIsNoPlaceAndOneWarning() throws Exception {
    issuer.close();
    try (Logs logs = Logs.of(IssuerLink.class)) {
      AtomicInteger connects = new AtomicInteger();
      links =
          IssuerLinks.open(
              List.of(issuer.address("A")),
              quick().build(),
              CLOCK,
              connectionIds::incrementAndGet,
              _ -> connects.incrementAndGet());
      link = links.get("A").orElseThrow();

      Await.until("several connects", () -> connects.get() >= 3);

      assertThat(link.tryAcquire()).isEmpty();
      assertThat(logs.lines(Level.WARNING, "event=link_connect_failed issuer=A ")).hasSize(1);
    }
  }

  @Test
  void placeTakenBeforeTheLinkBroke_sendsNothing() throws Exception {
    open(quick().reconnectPause(LONG));
    try (Peer peer = issuer.accept();
        Place taken = place()) {
      peer.hangUp();
      Await.until(
          "the link to be down",
          () -> {
            Optional<Place> other = link.tryAcquire();
            other.ifPresent(Place::close);
            return other.isEmpty();
          });

      assertThat(taken.exchange(request(1), LONG)).isEqualTo(new NotSent());
    }
  }

  @Test
  void linkThatBreaksAfterTheSend_endsTheWaitWithoutAnAnswer() throws Exception {
    open(quick());
    try (Peer peer = issuer.accept()) {
      Future<IssuerReply> reply = exchange(request(1), LONG);
      assertThat(peer.receive()).as("the request left the switch").isPresent();

      peer.hangUp();

      assertThat(result(reply)).isEqualTo(new NoAnswer(Reason.LINK_LOST));
    }
  }

  /**
   * The issuer hangs up at random moments while eight threads send. Whatever it received must not
   * be reported as not sent: an acquirer would get a 91 for a purchase that may be approved. This
   * looks for surprises over the real network path; the proof for the race inside {@code send} is
   * {@code ConnectionTest.closeWhileAMessageIsBeingSent_isNeverReportedAsNotSent}.
   */
  @Test
  void requestThatTheIssuerReceived_isNeverReportedAsNotSent() throws Exception {
    open(quick().reconnectPause(Duration.ofMillis(1)));
    Set<String> received = ConcurrentHashMap.newKeySet();
    Set<String> notSent = ConcurrentHashMap.newKeySet();
    AtomicInteger lost = new AtomicInteger();
    AtomicInteger lastStan = new AtomicInteger();
    AtomicBoolean stop = new AtomicBoolean();
    List<Future<?>> senders = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      senders.add(
          handlers.submit(() -> {
            while (!stop.get() && !Thread.currentThread().isInterrupted()) {
              Optional<Place> taken = link.tryAcquire();
              if (taken.isEmpty()) {
                // Not a spin: virtual threads that never yield would starve those of the link.
                LockSupport.parkNanos(100_000);
                continue;
              }
              try (Place place = taken.get()) {
                int number = lastStan.incrementAndGet();
                switch (place.exchange(request(number), LONG)) {
                  case NotSent _ -> {
                    notSent.add(stan(number));
                    // Pause here too: a closed connection gives this at once, until its owner is
                    // told.
                    LockSupport.parkNanos(100_000);
                  }
                  case NoAnswer(Reason reason) -> {
                    assertThat(reason).isEqualTo(Reason.LINK_LOST);
                    lost.incrementAndGet();
                  }
                  case Answered _ -> {}
                  case IssuerReply.StanInUse _ -> throw new AssertionError("a STAN was used twice");
                }
              }
            }
            return null;
          }));
    }
    try {
      for (int round = 0; round < 150; round++) {
        try (Peer peer = issuer.accept()) {
          for (int i = 0; i < round % 12; i++) {
            IsoMessage message = peer.receive().orElseThrow();
            received.add(TestMessages.stanOf(message));
            if (i % 2 == 0) {
              peer.send(answerTo(message));
            }
          }
        }
      }
    } finally {
      stop.set(true);
    }
    links.close();
    for (Future<?> sender : senders) {
      sender.get(20, SECONDS);
    }

    assertThat(received).as("requests received").isNotEmpty();
    assertThat(lost).as("exchanges that ended with the link").hasPositiveValue();
    assertThat(notSent)
        .as("reported as not sent, but received")
        .doesNotContainAnyElementsOf(received);
  }

  @Test
  void lateAnswer_isDroppedAndDoesNotReachTheNextRequest() throws Exception {
    open(quick());
    try (Logs logs = Logs.of(IssuerHandler.class);
        Peer peer = issuer.accept()) {
      assertThat(result(exchange(request(1), Duration.ofMillis(1))))
          .isEqualTo(new NoAnswer(Reason.TIMEOUT));
      IsoMessage first = peer.receive().orElseThrow();
      Future<IssuerReply> second = exchange(request(2), LONG);
      IsoMessage next = peer.receive().orElseThrow();

      peer.send(answerTo(first), answerTo(next));

      assertThat(result(second)).isEqualTo(new Answered(answerTo(request(2))));
      assertThat(logs.lines(Level.WARNING, "event=unmatched_response "))
          .singleElement()
          .asString()
          .contains("stan=000001");
    }
  }

  @Test
  void interruptWhileWaiting_freesThePlace() throws Exception {
    open(quick());
    try (Peer peer = issuer.accept()) {
      Future<IssuerReply> reply = exchange(request(1), LONG);
      assertThat(peer.receive()).isPresent();
      assertThat(link.freePlaces()).isEqualTo(255);

      assertThat(reply.cancel(true)).isTrue();

      Await.until("the place to be free", () -> link.freePlaces() == 256);
    }
  }

  @Test
  void tenthFault_endsTheWaitsAtOnceAndTheLinkStartsClean() throws Exception {
    // The issuer does not close its end, so the drain would last for minutes.
    open(
        quick().connectionLimits(IssuerLinkConfig.connectionDefaults().drainTimeout(LONG).build()));
    try (Peer peer = issuer.accept()) {
      Future<IssuerReply> reply = exchange(request(1), LONG);
      IsoMessage wrong = with(answerTo(peer.receive().orElseThrow()), Field.AMOUNT, "000000099999");

      peer.send(Collections.nCopies(10, wrong).toArray(IsoMessage[]::new));

      assertThat(result(reply)).isEqualTo(new NoAnswer(Reason.LINK_LOST));
      assertThat(link.tryAcquire()).as("a place while the link drains").isEmpty();
      assertThat(peer.receive()).as("the end of the stream").isEmpty();
    }
    issuer.accept().close();
  }

  @Test
  void silentLink_sendsAnEchoAndKnowsItsAnswer() throws Exception {
    Logger logger = Logger.getLogger(IssuerHandler.class.getName());
    Level before = logger.getLevel();
    logger.setLevel(Level.ALL);
    open(quick().echoAfter(Duration.ofMillis(100)));
    try (Logs logs = Logs.of(IssuerHandler.class);
        Peer peer = issuer.accept()) {
      // On a slow machine the next echo can go out before an answer is read, and that answer is
      // then for nothing. So it is enough that one of them is known.
      int echoes = 0;
      while (logs.lines(Level.FINE, "event=matched_response ").isEmpty() || echoes < 2) {
        assertThat(++echoes).as("echoes without a known answer").isLessThan(100);
        IsoMessage echo = peer.receive().orElseThrow();
        assertThat(echo.mti()).isEqualTo(Mti.NETWORK_REQUEST);
        assertThat(echo.get(Field.STAN)).contains(stan(echoes));
        assertThat(echo.get(Field.TRANSMISSION_DATE_TIME)).contains("1224093817");
        assertThat(echo.get(Field.NETWORK_MANAGEMENT_CODE)).contains("301");
        peer.send(answerTo(echo));
      }
    } finally {
      logger.setLevel(before);
    }
  }

  @Test
  void busyLink_sendsNoEcho() throws Exception {
    Duration echoAfter = Duration.ofMillis(400);
    open(quick().echoAfter(echoAfter));
    try (Peer peer = issuer.accept()) {
      int number = 0;
      boolean proven = false;
      // Taken before a send, so that no gap between two sends is measured too short.
      long lastSend = System.nanoTime() - echoAfter.toNanos();
      // A slow machine can leave the link silent for too long; then an echo is right, and the
      // attempt proves nothing.
      for (int attempt = 0; attempt < 20 && !proven; attempt++) {
        long longestGap = 0;
        int echoes = 0;
        long start = System.nanoTime();
        while (System.nanoTime() - start < echoAfter.multipliedBy(2).toNanos()) {
          long thisSend = System.nanoTime();
          Future<IssuerReply> reply = exchange(request(++number), LONG);
          IsoMessage received = peer.receive().orElseThrow();
          while (received.mti() == Mti.NETWORK_REQUEST) {
            echoes++;
            assertThat(echoes).as("echoes instead of the request").isLessThan(1000);
            received = peer.receive().orElseThrow();
          }
          longestGap = Math.max(longestGap, System.nanoTime() - lastSend);
          lastSend = thisSend;
          peer.send(answerTo(received));
          assertThat(result(reply)).isInstanceOf(Answered.class);
        }
        if (longestGap < echoAfter.toNanos()) {
          assertThat(echoes).as("echoes on a link that is never silent for long").isZero();
          proven = true;
        }
      }
      assertThat(proven).as("an attempt without a long pause").isTrue();
    }
  }

  /**
   * An issuer that has ended its output can't answer, but it may still approve what it reads. So
   * what waits for the writer must not go out any more.
   *
   * <p>A stuck writer can move again although the issuer reads nothing: Linux packs small segments
   * together later and has room for more. So the buffers are small and fixed, and more requests
   * than fit into them wait in front of the last one.
   */
  @Test
  void requestsQueuedWhenTheIssuerEndsItsOutput_areNeverSent() throws Exception {
    connectionIds.set(700);
    issuer.receiveBuffer(4096);
    links =
        IssuerLinks.open(
            List.of(issuer.address("A")),
            quick()
                .connectionLimits(IssuerLinkConfig.connectionDefaults().writeTimeout(LONG).build())
                .build(),
            CLOCK,
            connectionIds::incrementAndGet,
            socket -> socket.setSendBufferSize(4096));
    link = links.get("A").orElseThrow();
    try (Peer peer = issuer.accept()) {
      int number = 0;
      while (!writerIsStuck("conn-701-writer")) {
        assertThat(number).as("requests to an issuer that does not read").isLessThan(100_000);
        number = sendUnanswered(number, 50);
      }
      number = sendUnanswered(number, 150);
      int last = 999_999;
      Place taken = place();
      AtomicReference<Thread> asking = new AtomicReference<>();
      Future<IssuerReply> waiting =
          handlers.submit(() -> {
            asking.set(Thread.currentThread());
            try (taken) {
              return taken.exchange(request(last), LONG);
            }
          });
      // Its place is taken before it is sent, so a free place less would not show that it was.
      Await.until("the last request to wait", () -> awaitsItsAnswer(asking.get()));

      peer.shutdownOutput();

      assertThat(result(waiting)).isEqualTo(new NoAnswer(Reason.LINK_LOST));
      List<String> sent = stansUntilTheEnd(peer);
      assertThat(sent).isNotEmpty().doesNotContain(stan(last));
      assertThat(sent).as("others still waited in front of the last").hasSizeLessThan(number);
    }
  }

  /** Requests that are given up at once, but stay in the queue of the writer. */
  private int sendUnanswered(int lastNumber, int count) throws Exception {
    List<Future<IssuerReply>> batch = new ArrayList<>();
    for (int i = 1; i <= count; i++) {
      batch.add(exchange(request(lastNumber + i), Duration.ofMillis(1)));
    }
    for (Future<IssuerReply> reply : batch) {
      assertThat(result(reply)).isEqualTo(new NoAnswer(Reason.TIMEOUT));
    }
    return lastNumber + count;
  }

  /** True once the request has been given to the writer. */
  private static boolean awaitsItsAnswer(Thread asking) {
    return asking != null
        && Arrays.stream(asking.getStackTrace())
            .anyMatch(frame ->
                frame.getClassName().equals(Place.class.getName())
                    && frame.getMethodName().equals("await"));
  }

  private static List<String> stansUntilTheEnd(Peer peer) {
    List<String> stans = new ArrayList<>();
    try {
      Optional<IsoMessage> next = peer.receive();
      while (next.isPresent()) {
        stans.add(TestMessages.stanOf(next.get()));
        next = peer.receive();
      }
    } catch (IOException cutShort) {
      // The connection may end in the middle of a frame, or with a reset.
    }
    return stans;
  }

  @Test
  void writer_isNotAVirtualThread() throws Exception {
    connectionIds.set(700);
    open(quick());
    try (Peer peer = issuer.accept()) {
      Future<IssuerReply> reply = exchange(request(1), LONG);
      peer.send(answerTo(peer.receive().orElseThrow()));
      assertThat(result(reply)).isInstanceOf(Answered.class);

      // Only platform threads are listed. See ConnectionTest for why it matters.
      assertThat(Thread.getAllStackTraces().keySet())
          .extracting(Thread::getName)
          .contains("conn-701-writer")
          .doesNotContain("conn-701-reader");
    }
  }

  @Test
  void close_endsEveryWait() throws Exception {
    open(quick());
    try (Peer peer = issuer.accept()) {
      List<Future<IssuerReply>> replies = new ArrayList<>();
      for (int number = 1; number <= 20; number++) {
        replies.add(exchange(request(number), LONG));
        assertThat(peer.receive()).isPresent();
      }

      links.close();

      for (Future<IssuerReply> reply : replies) {
        assertThat(result(reply)).isEqualTo(new NoAnswer(Reason.LINK_LOST));
      }
      assertThat(link.tryAcquire()).isEmpty();
      assertThat(links.isTerminated()).isTrue();
    }
  }

  @Test
  void closeDuringThePauseBetweenConnects_endsItAtOnce() throws Exception {
    open(quick().reconnectPause(Duration.ofDays(1)));
    issuer.accept().close();
    Await.until(
        "the link to be down",
        () -> {
          Optional<Place> place = link.tryAcquire();
          place.ifPresent(Place::close);
          return place.isEmpty();
        });

    links.close();

    assertThat(links.isTerminated()).isTrue();
  }

  @Test
  void closeDuringAConnect_leavesNoConnection() throws Exception {
    CountDownLatch connecting = new CountDownLatch(1);
    CountDownLatch goOn = new CountDownLatch(1);
    links =
        IssuerLinks.open(
            List.of(issuer.address("A")),
            quick().build(),
            CLOCK,
            connectionIds::incrementAndGet,
            _ -> {
              connecting.countDown();
              awaitLatch(goOn);
            });
    link = links.get("A").orElseThrow();
    assertThat(connecting.await(10, SECONDS)).isTrue();

    // After the link thread looked whether to stop, and before it connects.
    link.close();
    goOn.countDown();
    links.close();

    assertThat(links.isTerminated()).isTrue();
    assertThat(connectionIds).as("connections made").hasValue(0);
  }

  @Test
  void closeWhileTheConnectionIsBeingMade_leavesNoneOpen() throws Exception {
    CountDownLatch linkKnown = new CountDownLatch(1);
    links =
        IssuerLinks.open(
            List.of(issuer.address("A")),
            quick().build(),
            CLOCK,
            () -> {
              // Asked for after the connect, before the connection has threads.
              awaitLatch(linkKnown);
              link.close();
              return connectionIds.incrementAndGet();
            });
    link = links.get("A").orElseThrow();
    try (Logs ofLink = Logs.of(IssuerLink.class);
        Logs ofConnection = Logs.of(Connection.class);
        Peer peer = issuer.accept()) {
      linkKnown.countDown();
      peer.awaitEnd();
      links.close();

      // Its socket is closed by then, so it never becomes a connection, and that is no fault.
      assertThat(ofLink.all()).isEmpty();
      assertThat(ofConnection.all()).isEmpty();
    }

    assertThat(links.isTerminated()).isTrue();
    assertThat(link.tryAcquire()).isEmpty();
    assertThat(connectionIds).as("connections made").hasValue(1);
  }

  @Test
  void faultWhileConnecting_isLoggedAndTheLinkTriesAgain() throws Exception {
    AtomicInteger connects = new AtomicInteger();
    try (Logs logs = Logs.of(IssuerLink.class)) {
      links =
          IssuerLinks.open(
              List.of(issuer.address("A")),
              quick().build(),
              CLOCK,
              connectionIds::incrementAndGet,
              _ -> {
                if (connects.incrementAndGet() == 1) {
                  throw new IllegalStateException("a bug");
                }
              });
      link = links.get("A").orElseThrow();

      issuer.accept().close();

      assertThat(logs.lines(Level.SEVERE, "event=bug issuer=A ")).hasSize(1);
    }
  }

  @Test
  void issuers_haveLinksAndPlacesOfTheirOwn() throws Exception {
    IssuerLinkConfig config = quick().maxInFlight(1).build();
    try (ScriptedIssuer other = new ScriptedIssuer();
        IssuerLinks both =
            IssuerLinks.open(
                List.of(issuer.address("A"), other.address("B")),
                config,
                CLOCK,
                connectionIds::incrementAndGet)) {
      try (Peer _ = issuer.accept();
          Peer b = other.accept()) {
        link = both.get("A").orElseThrow();
        try (Place _ = place()) {
          assertThat(link.tryAcquire()).as("a second place of A").isEmpty();
          link = both.get("B").orElseThrow();
          Future<IssuerReply> reply = exchange(request(1), LONG);
          b.send(answerTo(b.receive().orElseThrow()));
          assertThat(result(reply)).isInstanceOf(Answered.class);
        }
      }
      assertThat(both.get("C")).isEmpty();
    }
    link = null;
  }

  @Test
  void issuerGivenTwice_isRefused() {
    List<IssuerAddress> twice = List.of(issuer.address("A"), issuer.address("A"));

    assertThatThrownBy(() ->
            IssuerLinks.open(
                twice, IssuerLinkConfig.defaults(), CLOCK, connectionIds::incrementAndGet))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("issuer A");
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      assertThat(latch.await(20, SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }
}
