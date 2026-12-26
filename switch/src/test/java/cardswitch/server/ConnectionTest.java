package cardswitch.server;

import static cardswitch.server.MessageHandler.FaultEffect.ADD;
import static cardswitch.server.MessageHandler.FaultEffect.NONE;
import static cardswitch.server.MessageHandler.FaultEffect.RESET;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cardswitch.iso.IsoMessage;
import cardswitch.iso.frame.FrameLimits;
import cardswitch.server.Connection.CloseReason;
import cardswitch.server.Connection.Outbound;
import cardswitch.server.Connection.SendResult;
import cardswitch.server.MessageHandler.FaultEffect;
import cardswitch.server.MessageHandler.Outcome;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class ConnectionTest {

  private static final int SMALL_BUFFER = 4096;

  /** Requests from this STAN on are answered at once, those below by work that waits. */
  private static final int FIRST_ECHO = 500;

  private final ConnectionThreads threads = new ConnectionThreads();
  private final CountDownLatch closed = new CountDownLatch(1);
  private final AtomicInteger cleanUps = new AtomicInteger();
  private final AtomicInteger handled = new AtomicInteger();
  private WriteWatchdog watchdog;
  private Connection connection;
  private Peer peer;

  @AfterEach
  void endEverything() throws Exception {
    connection.closeNow(CloseReason.SHUTDOWN);
    peer.close();
    threads.shutdown();
    assertThat(threads.awaitTermination(SECONDS.toNanos(10))).as("the two threads ended").isTrue();
    watchdog.close();
    // Counted here, when nothing can still be running: the close above must not
    // have added one.
    assertThat(cleanUps).as("clean-ups").hasValue(1);
  }

  @Test
  void answers_arriveWholeAndInOrder() throws IOException {
    open(SwitchConfig.defaults(), answering(NONE));

    peer.send(TestMessages.frames(TestMessages.requests(50)));

    assertThat(peer.receiveStans(50)).isEqualTo(stans(1, 50));
    assertThat(connection.closeReason()).isEmpty();
  }

  @Test
  void writer_isNotAVirtualThread() throws IOException {
    open(SwitchConfig.defaults(), answering(NONE));
    peer.send(TestMessages.request(1));
    assertThat(peer.receive()).isPresent();

    // Only platform threads are listed. With both threads of a socket virtual, a
    // write can stall
    // for ever on Windows (JDK-8334574), which no other test shows reliably or on
    // Linux at all.
    assertThat(Thread.getAllStackTraces().keySet())
        .extracting(Thread::getName)
        .contains("conn-7-writer")
        .doesNotContain("conn-7-reader");
  }

  @Test
  void fullOutboundQueue_closesTheConnection() throws Exception {
    SwitchConfig config =
        SwitchConfig.builder().outboundQueueFrames(2).writeTimeout(Duration.ofSeconds(30)).build();
    open(config, answering(NONE), SMALL_BUFFER);

    peer.sendUntilClosed(TestMessages.requests(5000));

    assertClosedBecause(CloseReason.OUTBOUND_FULL);
  }

  @Test
  void blockedWrite_isEndedByTheWatchdog() throws Exception {
    // A queue that never fills, so that only the write deadline can end this.
    SwitchConfig config =
        SwitchConfig.builder()
            .outboundQueueFrames(10_000)
            .writeTimeout(Duration.ofMillis(300))
            .build();
    open(config, answering(NONE), SMALL_BUFFER);

    peer.sendUntilClosed(TestMessages.requests(5000));

    assertClosedBecause(CloseReason.WRITE_TIMEOUT);
  }

  /** The owner of a link waits for this call before it connects again. */
  @Test
  void faultDuringTheClose_stillTellsTheListener() throws IOException {
    open(SwitchConfig.defaults(), answering(NONE));
    Handler failing =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record.getMessage().startsWith("event=disconnect ")) {
              throw new LinkageError("a fault of the test");
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    Logger logger = Logger.getLogger(Connection.class.getName());
    logger.addHandler(failing);
    try {
      assertThatThrownBy(() -> connection.closeNow(CloseReason.SHUTDOWN))
          .isInstanceOf(LinkageError.class);
    } finally {
      logger.removeHandler(failing);
    }

    assertThat(cleanUps).as("clean-ups").hasValue(1);
  }

  @Test
  void idleConnection_isClosed() throws Exception {
    open(SwitchConfig.builder().idleTimeout(Duration.ofMillis(200)).build(), answering(NONE));

    assertThat(peer.receive()).isEmpty();
    assertClosedBecause(CloseReason.IDLE_TIMEOUT);
  }

  @Test
  void unfinishedFrame_closesTheConnection() throws Exception {
    FrameLimits limits = new FrameLimits(12, 512, Duration.ofMillis(200));
    open(SwitchConfig.builder().frameLimits(limits).build(), answering(NONE));

    peer.send(new byte[] {0, 40, '0', '8'});

    assertClosedBecause(CloseReason.FRAME_TIMEOUT);
  }

  @Test
  void lengthOutsideTheLimits_closesTheConnection() throws Exception {
    open(SwitchConfig.defaults(), answering(NONE));

    peer.send(new byte[] {2, 1});

    assertClosedBecause(CloseReason.BAD_LENGTH);
  }

  @Test
  void endOfStreamInsideAFrame_closesTheConnection() throws Exception {
    open(SwitchConfig.defaults(), answering(NONE));

    peer.send(new byte[] {0, 40, '0', '8'});
    peer.shutdownOutput();

    assertClosedBecause(CloseReason.TRUNCATED_FRAME);
  }

  @Test
  void endOfStreamBetweenFrames_isANormalDisconnect() throws Exception {
    open(SwitchConfig.defaults(), answering(NONE));

    peer.close();

    assertClosedBecause(CloseReason.PEER_CLOSED);
  }

  @Test
  void resetEffect_startsTheCountAgain() throws IOException {
    List<FaultEffect> effects = new ArrayList<>(Collections.nCopies(9, ADD));
    effects.add(RESET);
    effects.addAll(Collections.nCopies(9, ADD));
    effects.add(NONE);
    open(SwitchConfig.defaults(), answering(effects));

    peer.send(TestMessages.frames(TestMessages.requests(20)));

    assertThat(peer.receiveStans(20)).isEqualTo(stans(1, 20));
    assertThat(connection.closeReason()).isEmpty();
  }

  @Test
  void noneEffect_neitherCountsNorResets() throws Exception {
    List<FaultEffect> effects = new ArrayList<>(Collections.nCopies(9, ADD));
    effects.add(NONE);
    effects.add(ADD);
    open(SwitchConfig.defaults(), answering(effects));

    peer.send(TestMessages.frames(TestMessages.requests(12)));

    assertThat(peer.receiveStans(11)).isEqualTo(stans(1, 11));
    assertThat(peer.receive()).isEmpty();
    peer.close();
    assertClosedBecause(CloseReason.FAULT_LIMIT);
    assertThat(handled).hasValue(11);
  }

  @Test
  void tenthFault_closesAfterTheLastAnswerIsRead() throws Exception {
    open(SwitchConfig.defaults(), answering(ADD));

    // Far more frames than are handled, so that unread input is waiting when the
    // switch closes.
    peer.send(TestMessages.frames(TestMessages.requests(3000)));

    assertThat(peer.receiveStans(10)).isEqualTo(stans(1, 10));
    assertThat(peer.receive()).as("the end of the stream, not a reset").isEmpty();
    peer.close();
    assertClosedBecause(CloseReason.FAULT_LIMIT);
    assertThat(handled).as("messages handled").hasValue(10);
  }

  @Test
  void orderlyClose_deliversEveryQueuedAnswerWithInputStillUnread() throws Exception {
    // Enough faults that most answers are still unsent when the limit is reached,
    // small buffers so
    // that some are still in the switch's send buffer when the writer is done.
    SwitchConfig config =
        SwitchConfig.builder()
            .maxFaultsInARow(2000)
            .outboundQueueFrames(10_000)
            // Long, so that a slow machine can read it all.
            .drainTimeout(Duration.ofSeconds(30))
            .build();
    open(config, answering(ADD), SMALL_BUFFER);
    // More requests than are handled, then no more: closing now would reset the
    // connection over the
    // unread ones, and the end of this side must not end the other one.
    peer.send(TestMessages.frames(TestMessages.requests(5000)));
    peer.shutdownOutput();
    Await.until("the fault limit", () -> handled.get() == 2000);
    assertThat(connection.queuedFrames()).as("answers not yet written").isPositive();

    assertThat(peer.receiveStans(2000)).isEqualTo(stans(1, 2000));
    assertThat(peer.receive()).as("the end of the stream, not a reset").isEmpty();
    assertClosedBecause(CloseReason.FAULT_LIMIT);
    assertThat(handled).as("messages handled").hasValue(2000);
  }

  @Test
  void peerThatKeepsSending_isClosedAtTheDrainDeadline() throws Exception {
    open(SwitchConfig.builder().drainTimeout(Duration.ofMillis(300)).build(), answering(ADD));
    peer.send(TestMessages.frames(TestMessages.requests(10)));
    Await.until("the fault limit", () -> handled.get() == 10);

    // Input that never pauses: no read timeout fires, only the deadline can end
    // this.
    byte[] noise = new byte[256];
    Await.until(
        "the switch to close",
        () -> {
          peer.sendIfOpen(noise);
          return closed.getCount() == 0;
        });

    assertClosedBecause(CloseReason.FAULT_LIMIT);
  }

  @Test
  void faultsWithoutAnswers_alsoCloseTheConnection() throws Exception {
    open(
        SwitchConfig.defaults(),
        (id, message) -> {
          handled.incrementAndGet();
          return Outcome.noAnswer(ADD);
        });

    peer.send(TestMessages.frames(TestMessages.requests(10)));

    assertThat(peer.receive()).isEmpty();
    peer.close();
    assertClosedBecause(CloseReason.FAULT_LIMIT);
    assertThat(handled).hasValue(10);
  }

  @Test
  void silentPeerThatDoesNotClose_doesNotHoldTheConnection() throws Exception {
    open(SwitchConfig.builder().drainTimeout(Duration.ofMillis(200)).build(), answering(ADD));

    peer.send(TestMessages.frames(TestMessages.requests(10)));

    assertClosedBecause(CloseReason.FAULT_LIMIT);
  }

  @Test
  void orderlyClose_sendsTheAnswerOfTheMessageInHand() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    open(
        SwitchConfig.defaults(),
        (id, message) -> {
          entered.countDown();
          await(release);
          return Outcome.answer(TestMessages.answerTo(message), NONE);
        });
    peer.send(TestMessages.request(1));
    await(entered);

    connection.closeOrderly(CloseReason.SHUTDOWN);
    // The output must stay open while the message is in hand. A correct switch
    // can't fail this.
    peer.assertNothingArrivesFor(Duration.ofMillis(300));
    release.countDown();

    assertThat(peer.receiveStans(1)).isEqualTo(stans(1, 1));
    assertThat(peer.receive()).isEmpty();
    peer.close();
    assertClosedBecause(CloseReason.SHUTDOWN);
  }

  @Test
  void orderlyClose_withTheQueueAllButFull_stillSendsTheAnswerInHand() throws Exception {
    int capacity = 1000;
    CountDownLatch holding = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    SwitchConfig config =
        SwitchConfig.builder()
            .outboundQueueFrames(capacity)
            .writeTimeout(Duration.ofSeconds(30))
            .drainTimeout(Duration.ofSeconds(30))
            .build();
    open(
        config,
        (id, message) -> {
          // Only when the writer is stuck, or it could still make the room this test must not have.
          if (holding.getCount() > 0
              && connection.queuedFrames() == capacity - 1
              && stays(connection::queuedFrames, capacity - 1)) {
            holding.countDown();
            await(release);
          }
          handled.incrementAndGet();
          return Outcome.answer(TestMessages.answerTo(message), NONE);
        },
        SMALL_BUFFER);
    peer.send(TestMessages.frames(TestMessages.requests(2 * capacity)));
    await(holding);
    assertThat(connection.queuedFrames()).as("one place left").isEqualTo(capacity - 1);

    connection.closeOrderly(CloseReason.SHUTDOWN);
    release.countDown();

    // Queued before the peer reads anything, so it takes the last place.
    Await.until("the answer in hand to be queued", () -> connection.messagesInHand() == 0);
    int answered = handled.get();
    assertThat(peer.receiveStans(answered)).isEqualTo(stans(1, answered));
    assertThat(peer.receive()).isEmpty();
    peer.close();
    assertClosedBecause(CloseReason.SHUTDOWN);
  }

  @Test
  void closing_wakesTheWriter() throws Exception {
    // A writer that only looked at the phase between polls would be there for
    // another minute.
    open(SwitchConfig.builder().queuePoll(Duration.ofMinutes(1)).build(), answering(NONE));
    peer.send(TestMessages.request(1));
    assertThat(peer.receive()).isPresent();

    peer.close();

    assertClosedBecause(CloseReason.PEER_CLOSED);
    threads.shutdown();
    assertThat(threads.awaitTermination(SECONDS.toNanos(10))).as("the two threads ended").isTrue();
  }

  @Test
  void orderlyClose_wakesTheWriter() throws Exception {
    SwitchConfig config =
        SwitchConfig.builder()
            .queuePoll(Duration.ofMinutes(1))
            .drainTimeout(Duration.ofMinutes(1))
            .build();
    open(config, answering(NONE));
    peer.send(TestMessages.request(1));
    assertThat(peer.receive()).isPresent();

    connection.closeOrderly(CloseReason.SHUTDOWN);

    assertThat(peer.receive()).as("the end of the stream").isEmpty();
    peer.close();
    assertClosedBecause(CloseReason.SHUTDOWN);
  }

  @Test
  void unexpectedException_closesTheConnectionAndIsLoggedAsABug() throws Exception {
    Logs logs = Logs.of(Connection.class);
    try {
      open(
          SwitchConfig.defaults(),
          (id, message) -> {
            throw new IllegalStateException("text that came from the peer");
          });

      peer.send(TestMessages.request(1));

      assertClosedBecause(CloseReason.BUG);
      assertThat(logs.lines(Level.SEVERE, "event=bug conn=7 "))
          .singleElement()
          .asString()
          .contains("error=java.lang.IllegalStateException")
          .doesNotContain("came from the peer");
    } finally {
      logs.close();
    }
  }

  @Test
  void sendFromManyThreads_keepsTheFramesWhole() throws Exception {
    open(SwitchConfig.builder().outboundQueueFrames(10_000).build(), answering(NONE));
    int senders = 8;
    int each = 200;
    CountDownLatch start = new CountDownLatch(1);
    Set<SendResult> results = ConcurrentHashMap.newKeySet();
    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int sender = 0; sender < senders; sender++) {
        int first = sender * each + 1;
        pool.execute(() -> {
          await(start);
          for (int stan = first; stan < first + each; stan++) {
            results.add(connection.send(TestMessages.request(stan)));
          }
        });
      }
      start.countDown();

      assertThat(peer.receiveStans(senders * each))
          .containsExactlyInAnyOrderElementsOf(stans(1, senders * each));
    }
    assertThat(results).containsExactly(SendResult.MAYBE_SENT);
  }

  @Test
  void sendWhileDraining_isNotSentAndNothingArrives() throws Exception {
    open(SwitchConfig.defaults(), answering(NONE));
    connection.closeOrderly(CloseReason.SHUTDOWN);

    assertThat(connection.send(TestMessages.request(1))).isEqualTo(SendResult.NOT_SENT);

    assertThat(peer.receive()).as("the end of the stream").isEmpty();
  }

  @Test
  void sendAfterTheClose_isNotSent() throws Exception {
    open(SwitchConfig.defaults(), answering(NONE));
    connection.closeNow(CloseReason.SHUTDOWN);

    assertThat(connection.send(TestMessages.request(1))).isEqualTo(SendResult.NOT_SENT);
  }

  /**
   * Forces the race that rule 2 is about: the message has reached the peer and the connection has
   * closed before {@code send} returns. A send that looked at the phase once more would report "not
   * sent", and the acquirer would get a 91 for a purchase that may be approved.
   */
  @Test
  void closeWhileAMessageIsBeingSent_isNeverReportedAsNotSent() throws Exception {
    List<String> received = new ArrayList<>();
    ConnectionLimits limits = SwitchConfig.defaults().connectionLimits();
    BlockingQueue<Outbound> closingBeforeTheOfferReturns =
        new ArrayBlockingQueue<>(100) {
          private static final long serialVersionUID = 1L;

          @Override
          public boolean offer(Outbound entry) {
            boolean offered = super.offer(entry);
            // Not for the wake-up that the close itself queues.
            if (entry.frame().isPresent()) {
              try {
                received.addAll(peer.receiveStans(1));
              } catch (IOException e) {
                throw new AssertionError(e);
              }
              connection.closeNow(CloseReason.IO_ERROR);
            }
            return offered;
          }
        };
    open(limits, answering(NONE), 0, closingBeforeTheOfferReturns);

    SendResult result = connection.send(TestMessages.request(1));

    assertThat(received).as("what the peer has received").isEqualTo(stans(1, 1));
    assertThat(connection.isClosed()).as("closed before send returned").isTrue();
    assertThat(result).isEqualTo(SendResult.MAYBE_SENT);
  }

  @Test
  void sendIntoAFullQueue_isNotSentAndClosesTheConnection() throws Exception {
    SwitchConfig config =
        SwitchConfig.builder().outboundQueueFrames(2).writeTimeout(Duration.ofSeconds(30)).build();
    open(config, answering(NONE), SMALL_BUFFER);

    // The peer reads nothing, so the writer gets stuck and the queue fills up.
    int stan = 1;
    while (connection.send(TestMessages.request(stan)) == SendResult.MAYBE_SENT) {
      stan++;
      assertThat(stan).as("messages sent to a peer that does not read").isLessThan(100_000);
    }

    assertClosedBecause(CloseReason.OUTBOUND_FULL);
    assertThat(connection.send(TestMessages.request(stan + 1))).isEqualTo(SendResult.NOT_SENT);
  }

  /** Work that waits until the test lets it go; then it answers its request. */
  private MessageHandler working(CountDownLatch started, CountDownLatch release) {
    return (id, message) -> {
      IsoMessage answer = TestMessages.answerTo(message);
      if (Integer.parseInt(TestMessages.stanOf(answer)) >= FIRST_ECHO) {
        return Outcome.answer(answer, NONE);
      }
      return Outcome.later(
          () -> {
            started.countDown();
            assertThat(release.await(20, SECONDS)).isTrue();
            return Optional.of(answer);
          },
          RESET);
    };
  }

  @Test
  void workThatWaits_doesNotHoldUpAnEcho() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    open(SwitchConfig.defaults(), working(new CountDownLatch(1), release));

    peer.send(TestMessages.request(1), TestMessages.request(FIRST_ECHO));

    assertThat(peer.receiveStans(1)).isEqualTo(stans(FIRST_ECHO, FIRST_ECHO));
    release.countDown();
    assertThat(peer.receiveStans(1)).isEqualTo(stans(1, 1));
    Await.until("the permit to be back", () -> connection.freePermits() == 64);
  }

  @Test
  void withEveryPermitTaken_theReaderStops_andNothingIsLost() throws Exception {
    CountDownLatch started = new CountDownLatch(3);
    CountDownLatch release = new CountDownLatch(1);
    open(SwitchConfig.builder().maxInHand(3).build(), working(started, release));

    // The fourth waits for a permit, so the echo behind it is not read.
    peer.send(TestMessages.frames(TestMessages.requests(10)));
    peer.send(TestMessages.request(FIRST_ECHO));
    await(started);
    Await.until("the reader to wait with the fourth", () -> connection.messagesInHand() == 4);
    assertThat(connection.freePermits()).isZero();
    peer.assertNothingArrivesFor(Duration.ofMillis(200));
    release.countDown();

    List<String> expected = new ArrayList<>(stans(1, 10));
    expected.addAll(stans(FIRST_ECHO, FIRST_ECHO));
    assertThat(peer.receiveStans(11)).containsExactlyInAnyOrderElementsOf(expected);
    Await.until("the permits to be back", () -> connection.freePermits() == 3);
    assertThat(connection.closeReason()).isEmpty();
  }

  /** A permit counts until the writer has the answer, so finished work can't fill the queue. */
  @Test
  void answersThatWaitForTheWriter_keepTheirPermits() throws Exception {
    int permits = 8;
    AtomicInteger worked = new AtomicInteger();
    SwitchConfig config =
        SwitchConfig.builder()
            .maxInHand(permits)
            .outboundQueueFrames(permits)
            .writeTimeout(Duration.ofSeconds(30))
            .build();
    open(
        config,
        (id, message) ->
            Outcome.later(
                () -> {
                  worked.incrementAndGet();
                  return Optional.of(TestMessages.answerTo(message));
                },
                NONE),
        SMALL_BUFFER);
    int all = 5000;
    Thread sender =
        Thread.ofPlatform()
            .name("test-sender")
            .start(() -> peer.sendIfOpen(TestMessages.frames(TestMessages.requests(all))));

    // The peer reads nothing: the writer gets stuck with one answer, and the queue takes the rest.
    awaitAStuckWriter(worked);
    assertThat(worked.get()).as("worked on, of all").isLessThan(all);
    assertThat(connection.closeReason()).as("not outbound_full").isEmpty();

    assertThat(peer.receiveStans(all)).containsExactlyInAnyOrderElementsOf(stans(1, all));
    assertThat(sender.join(Duration.ofSeconds(20))).isTrue();
    Await.until("the permits to be back", () -> connection.freePermits() == permits);
  }

  /**
   * These answers are committed in the journal. If they shared their room with the frames, one echo
   * more would close the connection and lose them all.
   */
  @Test
  void waitingAnswersOfLaterWork_leaveTheRoomOfTheFrames() throws Exception {
    int permits = 8;
    open(
        SwitchConfig.builder()
            .maxInHand(permits)
            .outboundQueueFrames(2)
            .writeTimeout(Duration.ofSeconds(30))
            .build(),
        working(new CountDownLatch(1), new CountDownLatch(0)),
        SMALL_BUFFER);
    int filling = sendUntilTheWriterIsStuck();

    peer.send(TestMessages.frames(TestMessages.requests(permits)));
    peer.send(TestMessages.request(FIRST_ECHO));
    Await.until(
        "all answers to be queued",
        () -> connection.freePermits() == 0 && connection.queuedFrames() == 2);

    assertThat(connection.closeReason()).as("not outbound_full").isEmpty();
    peer.receiveStans(filling);
    assertThat(peer.receiveStans(permits + 1))
        .contains(TestMessages.stanOf(TestMessages.request(FIRST_ECHO)))
        .containsAll(stans(1, permits));
  }

  @Test
  void answersThatACloseLeavesBehind_areEachInTheLog() throws Exception {
    int permits = 8;
    AtomicInteger worked = new AtomicInteger();
    try (Logs logs = Logs.of(Connection.class)) {
      open(
          SwitchConfig.builder().maxInHand(permits).writeTimeout(Duration.ofSeconds(30)).build(),
          (id, message) ->
              Outcome.later(
                  () -> {
                    worked.incrementAndGet();
                    return Optional.of(TestMessages.answerTo(message));
                  },
                  NONE),
          SMALL_BUFFER);
      Thread sender =
          Thread.ofPlatform()
              .name("test-sender")
              .start(() -> peer.sendIfOpen(TestMessages.frames(TestMessages.requests(5000))));
      awaitAStuckWriter(worked);

      connection.closeNow(CloseReason.IO_ERROR);

      // The queued ones, and the one that the writer was stuck with.
      Await.until(
          "a line for each",
          () -> logs.lines(Level.WARNING, "event=answer_dropped conn=7 mti=0810").size() >= 9);
      assertThat(logs.lines(Level.WARNING, "event=answer_dropped"))
          .hasSize(permits + 1)
          .doesNotHaveDuplicates();
      peer.hangUp();
      assertThat(sender.join(Duration.ofSeconds(20))).isTrue();
    }
  }

  /** Forces the race: the close empties the queue after the look at the phase, before the offer. */
  @Test
  void answerQueuedJustAfterAClose_isInTheLog() throws Exception {
    ConnectionLimits limits = SwitchConfig.defaults().connectionLimits();
    BlockingQueue<Outbound> closingBeforeTheOffer =
        new ArrayBlockingQueue<>(100) {
          private static final long serialVersionUID = 1L;

          @Override
          public boolean offer(Outbound entry) {
            if (entry.late().isPresent()) {
              connection.closeNow(CloseReason.IO_ERROR);
              // Then nobody is left to take the answer.
              Await.until("the writer to end", () -> !writerIsAlive());
            }
            return super.offer(entry);
          }
        };
    try (Logs logs = Logs.of(Connection.class)) {
      open(
          limits,
          working(new CountDownLatch(1), new CountDownLatch(0)),
          /* buffer= */ 0,
          closingBeforeTheOffer);

      peer.send(TestMessages.request(1));

      Await.until("the permit to be back", () -> closed.getCount() == 0 && allPermitsAreFree());
      assertThat(logs.lines(Level.WARNING, "event=answer_dropped"))
          .containsExactly("event=answer_dropped conn=7 mti=0810 stan=000001");
    }
  }

  private boolean allPermitsAreFree() {
    return connection.messagesInHand() == 0
        && connection.freePermits() == SwitchConfig.defaults().connectionLimits().maxInHand();
  }

  private static boolean writerIsAlive() {
    return Thread.getAllStackTraces().keySet().stream()
        .anyMatch(thread -> thread.getName().equals("conn-7-writer"));
  }

  @Test
  void permitsAreBack_howeverTheWorkEnds() throws Exception {
    List<MessageHandler.Work> endings =
        List.of(
            Optional::empty,
            () -> {
              throw new IllegalStateException("text that came from the peer");
            },
            () -> {
              throw new InterruptedException();
            },
            () -> Optional.of(TestMessages.request(FIRST_ECHO)));
    try (Logs logs = Logs.of(Connection.class)) {
      open(
          SwitchConfig.builder().maxInHand(1).build(),
          (id, message) -> Outcome.later(endings.get(handled.getAndIncrement() % 4), NONE));

      // With one permit, each needs that of the one before.
      peer.send(TestMessages.frames(TestMessages.requests(40)));

      assertThat(peer.receiveStans(10))
          .containsOnly(TestMessages.stanOf(TestMessages.request(500)));
      Await.until("the permit to be back", () -> connection.freePermits() == 1);
      // The writer gives the last permit back, maybe before the thread of that work has ended.
      Await.until("the last work to end", () -> connection.messagesInHand() == 0);
      assertThat(handled).hasValue(40);
      assertThat(connection.closeReason()).as("the connection stays open").isEmpty();
      assertThat(logs.lines(Level.SEVERE, "event=bug conn=7 error=java.lang.IllegalStateException"))
          .hasSize(10)
          .noneMatch(line -> line.contains("came from the peer"));
    }
  }

  @Test
  void halfClose_stillGetsTheAnswersInHand() throws Exception {
    CountDownLatch started = new CountDownLatch(20);
    CountDownLatch release = new CountDownLatch(1);
    open(SwitchConfig.defaults(), working(started, release));
    peer.send(TestMessages.frames(TestMessages.requests(20)));
    peer.shutdownOutput();
    await(started);
    Await.until("the end of the input to be read", () -> connection.closeReason().isPresent());
    // The output must stay open while messages are in hand. A correct switch can't fail this.
    peer.assertNothingArrivesFor(Duration.ofMillis(200));
    release.countDown();

    assertThat(peer.receiveStans(20)).containsExactlyInAnyOrderElementsOf(stans(1, 20));
    assertThat(peer.receive()).as("the end of the stream, not a reset").isEmpty();
    assertClosedBecause(CloseReason.PEER_CLOSED);
  }

  /** A writer that only looked between polls would keep the peer waiting for another minute. */
  @Test
  void theLastWorkToEnd_wakesADrainingWriter() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    SwitchConfig config =
        SwitchConfig.builder()
            .queuePoll(Duration.ofMinutes(1))
            .drainTimeout(Duration.ofMinutes(1))
            .build();
    open(
        config,
        (id, message) ->
            Outcome.later(
                () -> {
                  started.countDown();
                  assertThat(release.await(20, SECONDS)).isTrue();
                  return Optional.empty();
                },
                NONE));
    peer.send(TestMessages.request(1));
    await(started);
    connection.closeOrderly(CloseReason.SHUTDOWN);
    // The writer has looked by then, and waits.
    peer.assertNothingArrivesFor(Duration.ofMillis(200));

    release.countDown();

    assertThat(peer.receive()).as("the end of the stream").isEmpty();
  }

  @Test
  void answerForAConnectionThatIsGone_isDroppedWithALine() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    try (Logs logs = Logs.of(Connection.class)) {
      open(SwitchConfig.defaults(), working(started, release));
      peer.send(TestMessages.request(1));
      await(started);
      connection.closeNow(CloseReason.IO_ERROR);

      release.countDown();

      Await.until("the work to end", () -> connection.messagesInHand() == 0);
      assertThat(logs.lines(Level.WARNING, "event=answer_dropped"))
          .containsExactly("event=answer_dropped conn=7 mti=0810 stan=000001");
      assertThat(connection.freePermits()).isEqualTo(64);
    }
  }

  @Test
  void workThatNeverEnds_closesTheConnectionAfterTheWait() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    try (Logs logs = Logs.of(Connection.class)) {
      SwitchConfig config =
          SwitchConfig.builder().maxInHand(1).inHandWait(Duration.ofMillis(200)).build();
      open(config, working(new CountDownLatch(1), release));

      peer.send(TestMessages.frames(TestMessages.requests(2)));

      assertClosedBecause(CloseReason.BUG);
      assertThat(logs.lines(Level.SEVERE, "event=bug"))
          .containsExactly("event=bug conn=7 error=handlers_stuck");
      Await.until(
          "the line of the second",
          () -> logs.lines(Level.WARNING, "event=request_dropped conn=7").size() == 1);
    } finally {
      release.countDown();
    }
  }

  /** The wait looks at the connection each second, not only when a permit comes. */
  @Test
  void closing_endsTheWaitForAPermit() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    try (Logs logs = Logs.of(Connection.class)) {
      SwitchConfig config =
          SwitchConfig.builder().maxInHand(1).queuePoll(Duration.ofMillis(20)).build();
      open(config, counted(working(new CountDownLatch(1), release)));
      peer.send(TestMessages.frames(TestMessages.requests(2)));
      // From there the second can only wait for the permit.
      Await.until("the second to be with the handler", () -> handled.get() == 2);

      connection.closeOrderly(CloseReason.SHUTDOWN);

      Await.until("the reader to give up", () -> connection.messagesInHand() == 1);
      assertThat(logs.lines(Level.WARNING, "event=request_dropped conn=7 reason=closing"))
          .hasSize(1);
      release.countDown();
      assertThat(peer.receiveStans(1)).as("the one in hand").isEqualTo(stans(1, 1));
      assertThat(peer.receive()).isEmpty();
    }
  }

  /** Work that starts during a shutdown might not end in time, and leave its request open. */
  @Test
  void permitThatComesAfterTheCloseBegan_startsNoWork() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    // So long that only the permit can end the wait.
    Duration poll = Duration.ofMinutes(1);
    try (Logs logs = Logs.of(Connection.class)) {
      open(
          SwitchConfig.builder().maxInHand(1).queuePoll(poll).inHandWait(poll).build(),
          counted(working(new CountDownLatch(1), release)));
      peer.send(TestMessages.frames(TestMessages.requests(2)));
      Await.until("the second to be with the handler", () -> handled.get() == 2);
      Await.until("the reader to wait for the permit", connection::hasWaitingReader);
      connection.closeOrderly(CloseReason.SHUTDOWN);

      release.countDown();

      assertThat(peer.receiveStans(1)).as("the one in hand").isEqualTo(stans(1, 1));
      assertThat(peer.receive()).as("the end, and no second answer").isEmpty();
      assertThat(logs.lines(Level.WARNING, "event=request_dropped conn=7 reason=closing"))
          .hasSize(1);
      assertThat(connection.freePermits()).isEqualTo(1);
    }
  }

  /** The effect of later work counts when the message is accepted, not when it is done. */
  @Test
  void laterWork_changesTheFaultCountAtOnce() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    open(
        SwitchConfig.builder().maxFaultsInARow(2).build(),
        (id, message) -> {
          IsoMessage answer = TestMessages.answerTo(message);
          return handled.incrementAndGet() == 2
              ? Outcome.later(
                  () -> {
                    assertThat(release.await(20, SECONDS)).isTrue();
                    return Optional.of(answer);
                  },
                  RESET)
              : Outcome.answer(answer, ADD);
        });

    peer.send(TestMessages.frames(TestMessages.requests(3)));

    assertThat(peer.receiveStans(2)).containsExactly("000001", "000003");
    assertThat(connection.closeReason()).as("two faults, but not in a row").isEmpty();
    release.countDown();
    assertThat(peer.receiveStans(1)).containsExactly("000002");
  }

  /** Whether a number stays the same for a while: the writer is waiting for the peer to read. */
  private static boolean stays(IntSupplier number, int value) {
    AtomicInteger looks = new AtomicInteger();
    Await.until(
        "the writer to stall or to go on",
        () -> number.getAsInt() != value || looks.incrementAndGet() > 250);
    return number.getAsInt() == value;
  }

  /**
   * Waits until every permit is taken and no more work is done, because the writer is stuck. The
   * free permits alone don't show that: while answers still flow, a waiting reader takes each
   * permit at once, and none is ever seen free.
   */
  private void awaitAStuckWriter(AtomicInteger worked) {
    Await.until(
        "the writer to be stuck and every permit to be taken",
        () -> connection.freePermits() == 0 && stays(worked::get, worked.get()));
  }

  /**
   * @return how many messages were sent. The last one waits in the queue
   */
  private int sendUntilTheWriterIsStuck() {
    int sent = 0;
    do {
      sent++;
      assertThat(sent).as("messages sent to a peer that does not read").isLessThan(100_000);
      assertThat(connection.send(TestMessages.request(sent))).isEqualTo(SendResult.MAYBE_SENT);
    } while (!stays(connection::queuedFrames, 1));
    return sent;
  }

  private MessageHandler counted(MessageHandler handler) {
    return (id, message) -> {
      handled.incrementAndGet();
      return handler.handle(id, message);
    };
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(20, SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private void assertClosedBecause(CloseReason reason) throws InterruptedException {
    assertThat(closed.await(20, SECONDS)).as("the connection closed").isTrue();
    assertThat(connection.closeReason()).contains(reason);
    assertThat(connection.isClosed()).isTrue();
  }

  private MessageHandler answering(FaultEffect effect) {
    return answering(Collections.nCopies(10_000, effect));
  }

  /** Answers each echo request, with the next effect of the list. */
  private MessageHandler answering(List<FaultEffect> effects) {
    return (id, message) -> {
      IsoMessage answer = TestMessages.answerTo(message);
      return Outcome.answer(answer, effects.get(handled.getAndIncrement()));
    };
  }

  private void open(SwitchConfig config, MessageHandler handler) throws IOException {
    open(config, handler, 0);
  }

  /**
   * @param buffer the switch's send buffer and the peer's receive buffer, or 0 for the defaults
   */
  private void open(SwitchConfig config, MessageHandler handler, int buffer) throws IOException {
    ConnectionLimits limits = config.connectionLimits();
    open(limits, handler, buffer, new ArrayBlockingQueue<>(Connection.queueSlots(limits)));
  }

  private void open(
      ConnectionLimits limits, MessageHandler handler, int buffer, BlockingQueue<Outbound> outbound)
      throws IOException {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      peer = Peer.connect(server.getLocalPort(), buffer);
      server.setSoTimeout(Math.toIntExact(SECONDS.toMillis(10)));
      Socket accepted = server.accept();
      if (buffer > 0) {
        accepted.setSendBufferSize(buffer);
      }
      watchdog = new WriteWatchdog(limits.writeTimeout());
      connection =
          new Connection(
              7,
              accepted,
              limits,
              handler,
              watchdog,
              c -> {
                cleanUps.incrementAndGet();
                closed.countDown();
              },
              outbound);
      connection.start(threads);
    }
  }

  private static List<String> stans(int from, int to) {
    return TestMessages.requests(to).stream().skip(from - 1L).map(TestMessages::stanOf).toList();
  }
}
