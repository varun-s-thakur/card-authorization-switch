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
import java.net.SocketException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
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
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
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
    return TestLinks.quick();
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
    try (Peer peer = issuer.acceptUp()) {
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
    try (Peer peer = issuer.acceptUp()) {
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

    try (Peer second = issuer.acceptUp()) {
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
    open(quick().reconnectPause(LONG).longestReconnectPause(LONG));
    try (Peer peer = issuer.acceptUp();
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
    try (Peer peer = issuer.acceptUp()) {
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
    open(quick().reconnectPause(Duration.ofMillis(1)).longestReconnectPause(Duration.ofMillis(1)));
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
        try (Peer peer = issuer.acceptUp()) {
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
        Peer peer = issuer.acceptUp()) {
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
    try (Peer peer = issuer.acceptUp()) {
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
    open(quick().connectionLimits(TestLinks.connectionLimits().drainTimeout(LONG).build()));
    try (Peer peer = issuer.acceptUp()) {
      Future<IssuerReply> reply = exchange(request(1), LONG);
      IsoMessage wrong = with(answerTo(peer.receive().orElseThrow()), Field.AMOUNT, "000000099999");

      peer.send(Collections.nCopies(10, wrong).toArray(IsoMessage[]::new));

      assertThat(result(reply)).isEqualTo(new NoAnswer(Reason.LINK_LOST));
      assertThat(link.tryAcquire()).as("a place while the link drains").isEmpty();
      assertThat(peer.receive()).as("the end of the stream").isEmpty();
    }
    issuer.accept().close();
  }

  /** The answers are heard: without them the link would close after the third echo. */
  @Test
  void quietLink_sendsAnEchoAfterEachSilence() throws Exception {
    open(impatient());
    try (Peer peer = issuer.accept()) {
      for (int echoes = 1; echoes <= 6; echoes++) {
        IsoMessage echo = peer.receive().orElseThrow();
        assertThat(echo.mti()).isEqualTo(Mti.NETWORK_REQUEST);
        assertThat(echo.get(Field.STAN)).contains(stan(echoes));
        assertThat(echo.get(Field.TRANSMISSION_DATE_TIME)).contains("1224093817");
        assertThat(echo.get(Field.NETWORK_MANAGEMENT_CODE)).contains("301");
        peer.send(answerTo(echo));
      }
    }
  }

  @Test
  void linkThatHearsAnswers_sendsNoEcho() throws Exception {
    Duration echoAfter = Duration.ofMillis(400);
    open(quick().echoAfter(echoAfter));
    try (Peer peer = issuer.acceptUp()) {
      int number = 0;
      boolean proven = false;
      // When the last two answers were about to be sent. An answer counts a moment after its
      // exchange has ended, so what surely counts in a round is the answer of two rounds before.
      long lastAnswer = System.nanoTime() - echoAfter.toNanos();
      long answerBefore = lastAnswer;
      // A slow machine can leave the link silent for too long; then an echo is right, and the
      // attempt proves nothing.
      for (int attempt = 0; attempt < 20 && !proven; attempt++) {
        long longestGap = 0;
        int echoes = 0;
        long start = System.nanoTime();
        while (System.nanoTime() - start < echoAfter.multipliedBy(2).toNanos()) {
          Future<IssuerReply> reply = exchange(request(++number), LONG);
          IsoMessage received = peer.receive().orElseThrow();
          while (received.mti() == Mti.NETWORK_REQUEST) {
            echoes++;
            peer.send(answerTo(received));
            assertThat(echoes).as("echoes instead of the request").isLessThan(1000);
            received = peer.receive().orElseThrow();
          }
          long thisAnswer = System.nanoTime();
          peer.send(answerTo(received));
          assertThat(result(reply)).isInstanceOf(Answered.class);
          longestGap = Math.max(longestGap, System.nanoTime() - answerBefore);
          answerBefore = lastAnswer;
          lastAnswer = thisAnswer;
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
                .connectionLimits(TestLinks.connectionLimits().writeTimeout(LONG).build())
                .build(),
            CLOCK,
            connectionIds::incrementAndGet,
            socket -> socket.setSendBufferSize(4096));
    link = links.get("A").orElseThrow();
    try (Peer peer = issuer.acceptUp()) {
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
    try (Peer peer = issuer.acceptUp()) {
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
    try (Peer peer = issuer.acceptUp()) {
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
    Duration day = Duration.ofDays(1);
    try (Logs logs = Logs.of(IssuerLink.class)) {
      open(quick().reconnectPause(day).longestReconnectPause(day));
      issuer.acceptUp().close();
      Await.until("the issuer to be down", () -> !downLines(logs).isEmpty());
    }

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
      try (Peer _ = issuer.acceptUp();
          Peer b = other.acceptUp()) {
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

  // Up and down (docs/design.md section 35).

  /**
   * Short waits for the tests in which an issuer goes silent: down after 1.2 s. On a slow machine a
   * first echo can be missed before the test answers, and the last one can still wait for the
   * writer when the link closes. So with these waits no test counts the echoes exactly.
   */
  private static IssuerLinkConfig.Builder impatient() {
    return quick().echoAfter(Duration.ofMillis(300)).echoWait(Duration.ofMillis(300));
  }

  private static List<String> upLines(Logs logs) {
    return logs.lines(Level.INFO, "event=issuer_up issuer=A ");
  }

  private static List<String> downLines(Logs logs) {
    return logs.lines(Level.WARNING, "event=issuer_down issuer=A ");
  }

  private void assertNoPlace() {
    assertThat(link.tryAcquire()).as("a place for a purchase").isEmpty();
    assertThat(link.tryAcquireAdvice()).as("a place for an advice").isEmpty();
  }

  /**
   * Reads until the link closes the connection, and answers nothing. Fails if that takes longer
   * than any wait of these tests, also while messages still come.
   */
  private static List<IsoMessage> untilTheEnd(Peer peer) {
    List<IsoMessage> received = new ArrayList<>();
    long deadline = System.nanoTime() + SECONDS.toNanos(20);
    try {
      Optional<IsoMessage> next = peer.receive();
      while (next.isPresent()) {
        assertThat(System.nanoTime() - deadline).as("nanoseconds past the deadline").isNegative();
        received.add(next.get());
        next = peer.receive();
      }
    } catch (SocketException reset) {
      // Also an end. A receive that times out is another exception, and fails the test.
    } catch (IOException e) {
      throw new AssertionError(e);
    }
    return received;
  }

  /** The next purchase, without the echoes before it. */
  private static IsoMessage nextPurchase(Peer peer) throws IOException {
    IsoMessage next = peer.receive().orElseThrow();
    while (next.mti() == Mti.NETWORK_REQUEST) {
      next = peer.receive().orElseThrow();
    }
    return next;
  }

  private static List<Mti> types(List<IsoMessage> messages) {
    return messages.stream().map(IsoMessage::mti).toList();
  }

  @Test
  void issuer_isUpOnceItsFirstEchoIsAnswered() throws Exception {
    try (Logs logs = Logs.of(IssuerLink.class)) {
      open(quick());
      try (Peer peer = issuer.accept()) {
        IsoMessage echo = peer.receive().orElseThrow();
        assertThat(echo.mti()).isEqualTo(Mti.NETWORK_REQUEST);
        assertNoPlace();
        assertThat(logs.all()).isEmpty();

        peer.send(answerTo(echo));

        place().close();
        Await.until("the line", () -> !upLines(logs).isEmpty());
        link.tryAcquireAdvice().orElseThrow().close();
        assertThat(logs.all()).containsExactly("event=issuer_up issuer=A conn=1");
      }
    }
  }

  @Test
  void connectionThatNeverAnswers_isGivenUpAfterThreeEchoes() throws Exception {
    try (Logs logs = Logs.of(IssuerLink.class)) {
      open(quick().echoWait(Duration.ofMillis(500)));
      try (Peer peer = issuer.accept()) {
        assertThat(types(untilTheEnd(peer)))
            .containsExactly(Mti.NETWORK_REQUEST, Mti.NETWORK_REQUEST, Mti.NETWORK_REQUEST);
      }
      issuer.accept().close();

      // One warning for the outage, and nothing that says that the issuer was ever up.
      assertThat(logs.all()).containsExactly("event=link_connect_failed issuer=A error=silent");
      assertNoPlace();
    }
  }

  /**
   * The case that a link which only looks at what it sends would miss: it is never quiet itself.
   * After the outage one answered echo is enough.
   */
  @Test
  void silentIssuerUnderConstantSending_goesDown_andIsUpAgainAfterOneAnsweredEcho()
      throws Exception {
    AtomicBoolean stop = new AtomicBoolean();
    AtomicInteger number = new AtomicInteger();
    List<Future<?>> senders = new ArrayList<>();
    try (Logs logs = Logs.of(IssuerLink.class)) {
      open(impatient());
      try (Peer peer = issuer.acceptUp()) {
        for (int i = 0; i < 4; i++) {
          senders.add(handlers.submit(() -> sendUntil(stop, number)));
        }

        List<Mti> received = types(untilTheEnd(peer));

        assertThat(received).as("echoes").contains(Mti.NETWORK_REQUEST);
        int firstEcho = received.indexOf(Mti.NETWORK_REQUEST);
        int lastEcho = received.lastIndexOf(Mti.NETWORK_REQUEST);
        assertThat(received.subList(firstEcho, lastEcho))
            .as("purchases between the echoes")
            .contains(Mti.AUTHORIZATION_REQUEST);
      }
      try (Peer peer = issuer.accept()) {
        assertThat(downLines(logs))
            .containsExactly("event=issuer_down issuer=A conn=1 reason=silent");
        // The senders still try, and nothing but the echo comes through.
        IsoMessage echo = peer.receive().orElseThrow();
        assertThat(echo.mti()).isEqualTo(Mti.NETWORK_REQUEST);
        assertNoPlace();

        peer.send(answerTo(echo));

        assertThat(nextPurchase(peer).mti()).isEqualTo(Mti.AUTHORIZATION_REQUEST);
        // The purchase can be faster: the reader makes the issuer up, the link thread writes the
        // line.
        Await.until("the second line", () -> upLines(logs).size() == 2);
      } finally {
        stop.set(true);
      }
    }
    for (Future<?> sender : senders) {
      sender.get(20, SECONDS);
    }
  }

  /** Purchases without a pause worth speaking of, each given up after a moment. */
  private Void sendUntil(AtomicBoolean stop, AtomicInteger number) throws InterruptedException {
    while (!stop.get() && !Thread.currentThread().isInterrupted()) {
      Optional<Place> taken = link.tryAcquire();
      if (taken.isPresent()) {
        try (Place place = taken.get()) {
          IssuerReply reply =
              place.exchange(request(number.incrementAndGet()), Duration.ofMillis(1));
          assertThat(reply).isNotInstanceOf(Answered.class);
        }
      }
      // Also without a place: virtual threads that never yield would starve those of the link.
      LockSupport.parkNanos(1_000_000);
    }
    return null;
  }

  /**
   * An orderly close would still send what waits for the writer, although those requests have ended
   * without an answer. It would also last until the issuer hangs up, which this one never does, so
   * there would be no second connection.
   */
  @Test
  void silentIssuer_isLeftAtOnceAndNotInOrder() throws Exception {
    // Long enough to count the echoes.
    Duration wait = Duration.ofSeconds(1);
    open(
        quick()
            .echoAfter(wait)
            .echoWait(wait)
            .connectionLimits(TestLinks.connectionLimits().drainTimeout(LONG).build()));
    try (Peer first = issuer.acceptUp()) {
      assertThat(types(untilTheEnd(first)))
          .containsExactly(Mti.NETWORK_REQUEST, Mti.NETWORK_REQUEST, Mti.NETWORK_REQUEST);

      issuer.accept().close();
    }
  }

  /**
   * The answer wins against the third miss. If it did not set the count back, one more miss would
   * close the link, and the issuer would get one more echo and not three.
   */
  @Test
  void anAnswerToTheThirdEcho_startsTheCountAgain() throws Exception {
    try (Logs logs = Logs.of(IssuerLink.class)) {
      open(impatient().echoWait(Duration.ofMillis(600)));
      try (Peer peer = issuer.acceptUp()) {
        for (int missed = 1; missed <= 2; missed++) {
          assertThat(peer.receive()).as("echo %d, not answered", missed).isPresent();
        }
        peer.send(answerTo(peer.receive().orElseThrow()));

        assertThat(untilTheEnd(peer)).as("echoes after the answer").hasSizeGreaterThanOrEqualTo(2);
      }
      Await.until("the issuer to be down", () -> !downLines(logs).isEmpty());
      assertThat(downLines(logs))
          .containsExactly("event=issuer_down issuer=A conn=1 reason=silent");
    }
  }

  @Test
  void answerToTheFirstOfThreeEchoes_makesTheIssuerUp() throws Exception {
    try (Logs logs = Logs.of(IssuerLink.class)) {
      open(quick().echoWait(Duration.ofMillis(300)));
      // On a slow machine the answer can come after the third wait. Then the next connection is
      // another attempt.
      boolean up = false;
      for (int attempt = 0; attempt < 20 && !up; attempt++) {
        try (Peer peer = issuer.accept()) {
          List<IsoMessage> echoes = new ArrayList<>();
          for (int i = 0; i < 3; i++) {
            echoes.add(peer.receive().orElseThrow());
          }
          assertThat(upLines(logs)).isEmpty();
          peer.sendIfOpen(TestMessages.frames(List.of(answerTo(echoes.getFirst()))));
          // Up: nothing comes, as the next echo is minutes away. Not up: the end.
          up = isUpBeforeTheEnd(logs, peer);
        }
      }
      assertThat(up).as("up after an answer to the first echo").isTrue();
    }
  }

  private static boolean isUpBeforeTheEnd(Logs logs, Peer peer) {
    AtomicBoolean up = new AtomicBoolean();
    Await.until(
        "the issuer to be up or the connection to end",
        () -> {
          up.set(!upLines(logs).isEmpty());
          return up.get() || hasEnded(peer);
        });
    return up.get();
  }

  private static boolean hasEnded(Peer peer) {
    try {
      peer.assertNothingArrivesFor(Duration.ofMillis(5));
      return false;
    } catch (AssertionError | IOException theEnd) {
      return true;
    }
  }

  /** An issuer that answers, but never what it was asked, is as good as silent. */
  @Test
  void wrongAndLateAnswers_doNotKeepAnIssuerUp() throws Exception {
    try (Logs logs = Logs.of(IssuerLink.class);
        Logs answers = Logs.of(IssuerHandler.class)) {
      open(impatient());
      try (Peer peer = issuer.acceptUp()) {
        assertThat(result(exchange(request(1), Duration.ofMillis(1))))
            .isEqualTo(new NoAnswer(Reason.TIMEOUT));
        IsoMessage givenUp = nextPurchase(peer);
        int echoes = 0;
        Optional<IsoMessage> next = peer.receive();
        while (next.isPresent()) {
          echoes++;
          IsoMessage wrong = with(answerTo(next.get()), Field.TRANSMISSION_DATE_TIME, "1223093818");
          peer.sendIfOpen(TestMessages.frames(List.of(wrong, answerTo(givenUp))));
          next = peer.receive();
        }
        // Ten wrong answers would close the link for another reason.
        assertThat(echoes).as("echoes").isBetween(1, 9);
      }
      Await.until("the issuer to be down", () -> !downLines(logs).isEmpty());

      assertThat(downLines(logs))
          .containsExactly("event=issuer_down issuer=A conn=1 reason=silent");
      assertThat(answers.lines(Level.WARNING, "event=mismatched_response ")).isNotEmpty();
      assertThat(answers.lines(Level.WARNING, "event=unmatched_response ")).isNotEmpty();
    }
  }

  @Test
  void whenTheThirdEchoIsMissed_everyWaitEnds_andAPlaceTakenBeforeSendsNothing() throws Exception {
    open(
        impatient()
            .echoWait(Duration.ofMillis(600))
            .reconnectPause(LONG)
            .longestReconnectPause(LONG));
    try (Peer peer = issuer.acceptUp();
        Place unused = place()) {
      Future<IssuerReply> waiting = exchange(request(1), LONG);

      assertThat(nextPurchase(peer).mti()).isEqualTo(Mti.AUTHORIZATION_REQUEST);
      for (int echo = 1; echo <= 2; echo++) {
        assertThat(peer.receive().orElseThrow().mti()).isEqualTo(Mti.NETWORK_REQUEST);
      }
      // The first echo is missed by now, and the issuer is still up.
      assertThat(waiting.isDone()).as("the wait has ended").isFalse();
      place().close();
      assertThat(types(untilTheEnd(peer)))
          .as("no more purchases")
          .doesNotContain(Mti.AUTHORIZATION_REQUEST);

      assertThat(result(waiting)).isEqualTo(new NoAnswer(Reason.LINK_LOST));
      assertThat(unused.exchange(request(2), LONG)).isEqualTo(new NotSent());
      assertNoPlace();
    }
  }

  /**
   * The answer is there when the third miss is counted, but the reader has not come to it. The link
   * closes all the same. The request must end as one without an answer, once, with its place back.
   */
  @Test
  void answerThatLosesAgainstTheThirdMiss_isNoAnswer() throws Exception {
    CountDownLatch readerIsHeld = new CountDownLatch(1);
    CountDownLatch letGo = new CountDownLatch(1);
    Handler hold =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            // Logged by the reader when it has handed the first answer over.
            if (record.getMessage().startsWith("event=matched_response ")
                && record.getMessage().contains("mti=0110")) {
              readerIsHeld.countDown();
              awaitLatch(letGo);
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    Logger reader = Logger.getLogger(IssuerHandler.class.getName());
    try (Logs logs = Logs.of(IssuerLink.class);
        Logs _ = Logs.ofEveryLevel(IssuerHandler.class)) {
      reader.addHandler(hold);
      open(impatient());
      try (Peer peer = issuer.acceptUp()) {
        Future<IssuerReply> first = exchange(request(1), LONG);
        IsoMessage received = nextPurchase(peer);
        Future<IssuerReply> second = exchange(request(2), LONG);
        IsoMessage behind = nextPurchase(peer);
        peer.send(answerTo(received));
        assertThat(readerIsHeld.await(10, SECONDS)).as("the reader is held").isTrue();
        assertThat(result(first)).isInstanceOf(Answered.class);
        peer.send(answerTo(behind));

        assertThat(types(untilTheEnd(peer))).containsOnly(Mti.NETWORK_REQUEST);

        assertThat(result(second)).isEqualTo(new NoAnswer(Reason.LINK_LOST));
      } finally {
        letGo.countDown();
        reader.removeHandler(hold);
      }
      Await.until("the issuer to be down", () -> !downLines(logs).isEmpty());
      assertThat(downLines(logs))
          .containsExactly("event=issuer_down issuer=A conn=1 reason=silent");
      Await.until("the places to be free", () -> link.freePlaces() == 256);
    }
  }

  @Test
  void issuerThatHangsUpBeforeItsFirstAnswer_neverCountsAsUp_andNoPlaceIsLost() throws Exception {
    AtomicBoolean stop = new AtomicBoolean();
    AtomicInteger looks = new AtomicInteger();
    try (Logs logs = Logs.of(IssuerLink.class)) {
      open(
          quick().reconnectPause(Duration.ofMillis(1)).longestReconnectPause(Duration.ofMillis(1)));
      Future<?> asking =
          handlers.submit(() -> {
            while (!stop.get() && !Thread.currentThread().isInterrupted()) {
              assertNoPlace();
              looks.incrementAndGet();
              LockSupport.parkNanos(100_000);
            }
          });
      for (int connection = 0; connection < 100; connection++) {
        Peer peer = issuer.accept();
        if (connection % 2 == 0) {
          assertThat(peer.receive()).as("the echo").isPresent();
        }
        peer.hangUp();
      }
      stop.set(true);
      asking.get(20, SECONDS);

      assertThat(looks).as("looks for a place").hasValueGreaterThan(10);
      assertThat(link.freePlaces()).isEqualTo(256);
      assertThat(link.freeAdvicePlaces()).isEqualTo(1);
      assertThat(logs.all()).as("one warning for all of them").hasSize(1);
      assertThat(logs.all().getFirst()).startsWith("event=link_connect_failed issuer=A error=");
      // And the next one can still be up.
      try (Peer _ = issuer.acceptUp()) {
        place().close();
      }
    }
  }

  @Test
  void outage_isOnePairOfLines_andTheNextOneWarnsAgain() throws Exception {
    try (Logs logs = Logs.of(IssuerLink.class)) {
      open(quick());
      for (int outage = 1; outage <= 2; outage++) {
        Peer peer = issuer.acceptUp();
        int ups = outage;
        Await.until("the issuer to be up", () -> upLines(logs).size() == ups);
        peer.hangUp();
        for (int failed = 0; failed < 3; failed++) {
          issuer.accept().close();
        }
      }
      issuer.acceptUp().close();
      Await.until("the last end", () -> downLines(logs).size() == 3);
      List<String> events =
          logs.all().stream().map(line -> line.substring(0, line.indexOf(' '))).toList();
      assertThat(events.subList(0, 8))
          .containsExactly(
              "event=issuer_up",
              "event=issuer_down",
              "event=link_connect_failed",
              "event=issuer_up",
              "event=issuer_down",
              "event=link_connect_failed",
              "event=issuer_up",
              "event=issuer_down");
      assertThat(downLines(logs)).allMatch(line -> line.endsWith(" reason=link_lost"));
    }
  }

  @Test
  void close_isNoOutage() throws Exception {
    try (Logs logs = Logs.of(IssuerLink.class)) {
      open(quick());
      try (Peer _ = issuer.acceptUp()) {
        Await.until("the issuer to be up", () -> !upLines(logs).isEmpty());

        links.close();

        assertThat(downLines(logs)).isEmpty();
      }
    }
  }

  // What the metrics say of the issuer. The clock stands still until the test moves it.

  private static final Instant START = CLOCK.instant();

  private TestClock openWithAClock(IssuerLinkConfig.Builder config) {
    TestClock clock = new TestClock(START);
    links =
        IssuerLinks.open(
            List.of(issuer.address("A")), config.build(), clock, connectionIds::incrementAndGet);
    link = links.get("A").orElseThrow();
    return clock;
  }

  private void awaitState(boolean up, Instant since) {
    IssuerLink.State expected = new IssuerLink.State(up, since);
    Await.until("the link to be " + expected, () -> link.state().equals(expected));
  }

  @Test
  void state_followsTheIssuerThroughSilenceAndBack() throws Exception {
    TestClock clock = openWithAClock(impatient());
    try (Peer peer = issuer.accept()) {
      IsoMessage echo = peer.receive().orElseThrow();
      clock.advance(Duration.ofSeconds(1));
      assertThat(link.state()).as("connected").isEqualTo(new IssuerLink.State(false, START));
      assertThat(link.lastHeard()).as("connected, nothing heard").isEmpty();

      peer.send(answerTo(echo));

      awaitState(true, START.plusSeconds(1));
      assertThat(link.lastHeard()).contains(START.plusSeconds(1));
      clock.advance(Duration.ofSeconds(1));
      untilTheEnd(peer);
      awaitState(false, START.plusSeconds(2));
    }

    clock.advance(Duration.ofSeconds(1));
    try (Peer peer = issuer.accept()) {
      IsoMessage echo = peer.receive().orElseThrow();
      assertThat(link.state()).as("connected again").isEqualTo(downSince(2));
      assertThat(link.lastHeard()).as("on the first connection").contains(START.plusSeconds(1));

      peer.send(answerTo(echo));

      awaitState(true, START.plusSeconds(3));
      assertThat(link.lastHeard()).contains(START.plusSeconds(3));
    }
  }

  private static IssuerLink.State downSince(int seconds) {
    return new IssuerLink.State(false, START.plusSeconds(seconds));
  }

  /** Neither the end of such a connection nor its silence is a new outage. */
  @Test
  void connectionsThatWereNeverUp_changeNeitherStateNorTime() throws Exception {
    try (Logs logs = Logs.ofEveryLevel(IssuerLink.class)) {
      TestClock clock = openWithAClock(quick().echoWait(Duration.ofMillis(50)));
      clock.advance(Duration.ofSeconds(1));
      issuer.accept().hangUp();
      try (Peer silent = issuer.accept()) {
        untilTheEnd(silent);
      }
      issuer.accept().close();
      Await.until(
          "three failed connections",
          () -> logs.lines(Level.FINE, "event=link_pause issuer=A ").size() >= 3);

      assertThat(link.state()).isEqualTo(new IssuerLink.State(false, START));
      assertThat(link.lastHeard()).isEmpty();
    }
  }

  @Test
  void wrongAndLateAnswers_areNotHeard() throws Exception {
    TestClock clock = openWithAClock(quick());
    try (Logs answers = Logs.of(IssuerHandler.class);
        Peer peer = issuer.acceptUp()) {
      assertThat(result(exchange(request(1), Duration.ofMillis(1))))
          .isEqualTo(new NoAnswer(Reason.TIMEOUT));
      IsoMessage givenUp = peer.receive().orElseThrow();
      clock.advance(Duration.ofSeconds(1));
      Future<IssuerReply> waiting = exchange(request(2), LONG);
      IsoMessage answer = answerTo(peer.receive().orElseThrow());

      peer.send(answerTo(givenUp), with(answer, Field.AMOUNT, "000000099999"));

      Await.until("both to be read", () -> answers.all().size() == 2);
      assertThat(link.lastHeard()).as("the answer to the first echo").contains(START);

      peer.send(answer);
      assertThat(result(waiting)).isEqualTo(new Answered(answer));
      Await.until(
          "the right one to count", () -> link.lastHeard().equals(Optional.of(clock.instant())));
    }
  }

  @Test
  void close_leavesTheStateAsItWas() throws Exception {
    TestClock clock = openWithAClock(quick());
    try (Peer _ = issuer.acceptUp()) {
      awaitState(true, START);
      clock.advance(Duration.ofSeconds(1));

      links.close();

      assertThat(links.isTerminated()).as("the link thread has ended").isTrue();
      assertThat(link.state()).isEqualTo(new IssuerLink.State(true, START));
    }
  }

  /** The line comes after the change, so a fault there must take the change back. */
  @Test
  void faultWhileComingUp_leavesTheIssuerDown() throws Exception {
    AtomicBoolean fails = new AtomicBoolean(true);
    Handler faulty =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record.getMessage().startsWith("event=issuer_up ")
                && fails.compareAndSet(true, false)) {
              throw new IllegalStateException("by the test");
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    Logger logger = Logger.getLogger(IssuerLink.class.getName());
    logger.addHandler(faulty);
    try {
      open(quick());
      try (Peer peer = issuer.acceptUp()) {
        untilTheEnd(peer);
      }
      try (Peer _ = issuer.accept()) {
        assertThat(fails).as("the fault happened").isFalse();
        assertThat(link.state().up()).as("up while the next connection proves itself").isFalse();
      }
    } finally {
      logger.removeHandler(faulty);
    }
  }

  /** A fault of the link thread while the issuer is up closes the connection, so it is down. */
  @Test
  void faultWhileUp_isAnOutage() throws Exception {
    AtomicBoolean fails = new AtomicBoolean();
    // The link thread reads the time for the next echo.
    Clock faulty =
        new Clock() {
          @Override
          public Instant instant() {
            if (fails.compareAndSet(true, false)) {
              throw new IllegalStateException("by the test");
            }
            return START;
          }

          @Override
          public ZoneOffset getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(ZoneId zone) {
            return this;
          }
        };
    try (Logs logs = Logs.of(IssuerLink.class)) {
      links =
          IssuerLinks.open(
              List.of(issuer.address("A")),
              quick().echoAfter(Duration.ofMillis(300)).build(),
              faulty,
              connectionIds::incrementAndGet);
      link = links.get("A").orElseThrow();
      try (Peer peer = issuer.acceptUp()) {
        awaitState(true, START);
        fails.set(true);
        assertThat(untilTheEnd(peer)).as("echoes after the fault").isEmpty();
      }
      try (Peer _ = issuer.accept()) {
        assertThat(link.state().up()).as("up while the next connection proves itself").isFalse();
        assertThat(downLines(logs)).containsExactly("event=issuer_down issuer=A conn=1 reason=bug");
      }
    }
  }

  private void openWithoutChance(IssuerLinkConfig.Builder config) {
    links =
        IssuerLinks.open(
            List.of(issuer.address("A")),
            config.build(),
            CLOCK,
            connectionIds::incrementAndGet,
            _ -> {},
            () -> 0);
    link = links.get("A").orElseThrow();
  }

  private static List<Integer> pauses(Logs logs) {
    return logs.lines(Level.FINE, "event=link_pause issuer=A ").stream()
        .map(line -> Integer.valueOf(line.substring(line.indexOf("ms=") + 3)))
        .toList();
  }

  /** An issuer that is up only for a moment does not count as steady. */
  @Test
  void pausesBetweenConnects_growWhileTheIssuerIsNotSteady() throws Exception {
    try (Logs logs = Logs.ofEveryLevel(IssuerLink.class)) {
      openWithoutChance(
          quick()
              .reconnectPause(Duration.ofMillis(1))
              .longestReconnectPause(Duration.ofMillis(8))
              .steadyAfter(LONG));
      issuer.accept().close();
      issuer.acceptUp().close();
      issuer.accept().close();
      issuer.acceptUp().close();
      issuer.accept().close();
      Await.until("five pauses", () -> pauses(logs).size() >= 5);

      assertThat(pauses(logs).subList(0, 5)).containsExactly(1, 2, 4, 8, 8);
    }
  }

  @Test
  void pausesBetweenConnects_startAgainAfterASteadyTime() throws Exception {
    Duration steady = Duration.ofMillis(5);
    try (Logs logs = Logs.ofEveryLevel(IssuerLink.class)) {
      openWithoutChance(
          quick()
              .reconnectPause(Duration.ofMillis(1))
              .longestReconnectPause(Duration.ofMillis(8))
              .steadyAfter(steady));
      issuer.accept().close();
      issuer.accept().close();
      try (Peer _ = issuer.acceptUp()) {
        Await.until("the issuer to be up", () -> !upLines(logs).isEmpty());
        long seen = System.nanoTime();
        Await.until("a steady time", () -> System.nanoTime() - seen > steady.toNanos());
      }
      issuer.accept().close();
      Await.until("four pauses", () -> pauses(logs).size() >= 4);

      assertThat(pauses(logs).subList(0, 4)).containsExactly(1, 2, 1, 2);
    }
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
