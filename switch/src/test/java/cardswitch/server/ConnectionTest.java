package cardswitch.server;

import static cardswitch.server.MessageHandler.FaultEffect.ADD;
import static cardswitch.server.MessageHandler.FaultEffect.NONE;
import static cardswitch.server.MessageHandler.FaultEffect.RESET;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.IsoMessage;
import cardswitch.iso.frame.FrameLimits;
import cardswitch.server.Connection.CloseReason;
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
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class ConnectionTest {

  private static final int SMALL_BUFFER = 4096;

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
              && writerStaysAt(capacity - 1)) {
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
    Await.until("the answer in hand to be queued", () -> !connection.isHandling());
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
    BlockingQueue<byte[]> closingBeforeTheOfferReturns =
        new ArrayBlockingQueue<>(100) {
          private static final long serialVersionUID = 1L;

          @Override
          public boolean offer(byte[] frame) {
            boolean offered = super.offer(frame);
            // Not for the wake-up that the close itself queues.
            if (frame.length > 0) {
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

  /** Whether the writer takes nothing for a while: it is waiting for the peer to read. */
  private boolean writerStaysAt(int queued) {
    AtomicInteger looks = new AtomicInteger();
    Await.until(
        "the writer to stall or to go on",
        () -> connection.queuedFrames() != queued || looks.incrementAndGet() > 250);
    return connection.queuedFrames() == queued;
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
    open(limits, handler, buffer, new ArrayBlockingQueue<>(limits.outboundQueueFrames() + 3));
  }

  private void open(
      ConnectionLimits limits, MessageHandler handler, int buffer, BlockingQueue<byte[]> outbound)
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
