package cardswitch.server;

import static cardswitch.server.MessageHandler.FaultEffect.NONE;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class ShutdownTest {

  private static final int SMALL_BUFFER = 4096;
  private static final int UNREAD_REQUESTS = 5000;

  @Test
  void shutdown_sendsTheQueuedAnswersEvenIfABadFrameArrivesMeanwhile() throws Exception {
    AtomicInteger handled = new AtomicInteger();
    SwitchConfig config =
        SwitchConfig.builder()
            .port(0)
            .outboundQueueFrames(10_000)
            .writeTimeout(Duration.ofSeconds(30))
            .drainTimeout(Duration.ofSeconds(30))
            .build();
    AcquirerListener listener =
        AcquirerListener.open(
            config, echo(handled), socket -> socket.setSendBufferSize(SMALL_BUFFER));
    try (Peer slow = Peer.connect(listener.port(), SMALL_BUFFER)) {
      slow.send(TestMessages.frames(TestMessages.requests(UNREAD_REQUESTS)));
      Await.until("all requests handled", () -> handled.get() == UNREAD_REQUESTS);
      Connection connection = listener.connections().getFirst();
      assertThat(connection.queuedFrames()).as("answers not yet written").isPositive();

      CompletableFuture<Void> shutdown = CompletableFuture.runAsync(listener::close);
      Await.until("the orderly close to start", () -> connection.closeReason().isPresent());
      // A length that is out of bounds: it must not cost the peer its queued answers.
      slow.send(new byte[] {2, 1});

      assertThat(slow.receiveStans(UNREAD_REQUESTS)).hasSize(UNREAD_REQUESTS);
      assertThat(slow.receive()).as("the end of the stream, not a reset").isEmpty();
      slow.shutdownOutput();
      shutdown.get(30, SECONDS);
    } finally {
      listener.close();
    }
  }

  @Test
  void shutdown_endsWithAnIdlePeerAndAPeerThatNeverReads() throws Exception {
    AtomicInteger handled = new AtomicInteger();
    // A long write timeout and a queue that never fills: only the drain deadline
    // can end this.
    SwitchConfig config =
        SwitchConfig.builder()
            .port(0)
            .outboundQueueFrames(10_000)
            .writeTimeout(Duration.ofSeconds(30))
            .drainTimeout(Duration.ofMillis(500))
            .build();
    AcquirerListener listener =
        AcquirerListener.open(
            config, echo(handled), socket -> socket.setSendBufferSize(SMALL_BUFFER));
    Logs logs = Logs.of(AcquirerListener.class);
    try (Peer idle = Peer.connect(listener.port());
        Peer deaf = Peer.connect(listener.port(), SMALL_BUFFER)) {
      idle.send(TestMessages.request(1));
      assertThat(idle.receive()).isPresent();
      deaf.send(TestMessages.frames(TestMessages.requests(UNREAD_REQUESTS)));
      Await.until("all requests handled", () -> handled.get() == UNREAD_REQUESTS + 1);
      List<Connection> connections = listener.connections();
      assertThat(connections).hasSize(2);
      assertThat(connections)
          .as("a connection with answers it can't send")
          .anyMatch(c -> c.queuedFrames() > 0);

      CompletableFuture.runAsync(listener::close).get(30, SECONDS);
      // The drain deadline ended every thread; shutdown did not have to give up on
      // one.
      assertThat(logs.lines(Level.SEVERE, "event=bug")).isEmpty();

      assertThat(connections).allMatch(Connection::isClosed);
      assertThat(connections)
          .allSatisfy(c -> assertThat(c.closeReason()).contains(Connection.CloseReason.SHUTDOWN));
      assertThat(listener.connections()).isEmpty();
      assertThat(listener.isTerminated()).as("no thread left").isTrue();
      idle.awaitEnd();
      deaf.awaitEnd();
      assertThatThrownBy(() -> Peer.connect(listener.port())).isInstanceOf(IOException.class);
    } finally {
      logs.close();
      listener.close();
    }
  }

  /** What waits for an issuer is not waited for: it ends by an interrupt after the drain. */
  @Test
  void shutdown_interruptsTheWorkThatIsLeftAfterTheDrain() throws Exception {
    CountDownLatch started = new CountDownLatch(2);
    AtomicInteger interrupted = new AtomicInteger();
    MessageHandler waiting =
        (id, message) ->
            MessageHandler.Outcome.later(
                () -> {
                  started.countDown();
                  try {
                    var _ = new CountDownLatch(1).await(5, MINUTES);
                  } catch (InterruptedException e) {
                    interrupted.incrementAndGet();
                    throw e;
                  }
                  return Optional.of(TestMessages.answerTo(message));
                },
                NONE);
    SwitchConfig config =
        SwitchConfig.builder().port(0).drainTimeout(Duration.ofMillis(300)).build();
    AcquirerListener listener = AcquirerListener.open(config, waiting);
    try (Logs logs = Logs.of(AcquirerListener.class);
        Peer here = Peer.connect(listener.port());
        Peer gone = Peer.connect(listener.port())) {
      here.send(TestMessages.request(1));
      gone.send(TestMessages.request(2));
      assertThat(started.await(20, SECONDS)).isTrue();
      // Its work goes on without a connection, and must not be forgotten.
      listener.connections().forEach(c -> c.closeNow(Connection.CloseReason.IO_ERROR));
      here.awaitEnd();

      CompletableFuture.runAsync(listener::close).get(30, SECONDS);

      assertThat(interrupted).hasValue(2);
      assertThat(listener.isTerminated()).as("no thread left").isTrue();
      assertThat(logs.lines(Level.SEVERE, "event=bug")).isEmpty();
    } finally {
      listener.close();
    }
  }

  /** Work that ends within the drain is stored and answered as usual. */
  @Test
  void shutdown_letsWorkFinishWithinTheDrain() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    MessageHandler waiting =
        (id, message) ->
            MessageHandler.Outcome.later(
                () -> {
                  started.countDown();
                  assertThat(release.await(20, SECONDS)).isTrue();
                  return Optional.of(TestMessages.answerTo(message));
                },
                NONE);
    SwitchConfig config =
        SwitchConfig.builder().port(0).drainTimeout(Duration.ofSeconds(30)).build();
    AcquirerListener listener = AcquirerListener.open(config, waiting);
    try (Peer peer = Peer.connect(listener.port())) {
      peer.send(TestMessages.request(1));
      assertThat(started.await(20, SECONDS)).isTrue();
      Connection connection = listener.connections().getFirst();

      CompletableFuture<Void> shutdown = CompletableFuture.runAsync(listener::close);
      Await.until("the orderly close to start", () -> connection.closeReason().isPresent());
      release.countDown();

      assertThat(peer.receiveStans(1)).containsExactly("000001");
      assertThat(peer.receive()).isEmpty();
      peer.hangUp();
      shutdown.get(30, SECONDS);
      assertThat(listener.isTerminated()).isTrue();
    } finally {
      release.countDown();
      listener.close();
    }
  }

  /** A second caller may end the program as soon as it returns, so the line has to be out then. */
  @Test
  void aSecondCallerOfClose_returnsOnlyAfterTheStopLine() throws Exception {
    CountDownLatch logging = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Logger logger = Logger.getLogger(AcquirerListener.class.getName());
    // Holds the first caller inside the stop line.
    Handler slowConsole =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record.getMessage().equals("event=stop")) {
              logging.countDown();
              try {
                assertThat(release.await(30, SECONDS)).isTrue();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    logger.addHandler(slowConsole);
    AcquirerListener listener =
        AcquirerListener.open(SwitchConfig.builder().port(0).build(), echo(new AtomicInteger()));
    try {
      Thread first = Thread.ofPlatform().name("test-first-close").start(listener::close);
      assertThat(logging.await(30, SECONDS)).isTrue();

      Thread second = Thread.ofPlatform().name("test-second-close").start(listener::close);
      Await.until(
          "the second caller to wait or to return",
          () ->
              second.getState() == Thread.State.TIMED_WAITING
                  || second.getState() == Thread.State.TERMINATED);

      assertThat(second.getState()).isEqualTo(Thread.State.TIMED_WAITING);
      release.countDown();
      assertThat(first.join(Duration.ofSeconds(30))).isTrue();
      assertThat(second.join(Duration.ofSeconds(30))).isTrue();
    } finally {
      release.countDown();
      logger.removeHandler(slowConsole);
      listener.close();
    }
  }

  private static MessageHandler echo(AtomicInteger handled) {
    return (id, message) -> {
      handled.incrementAndGet();
      return MessageHandler.Outcome.answer(TestMessages.answerTo(message), NONE);
    };
  }
}
