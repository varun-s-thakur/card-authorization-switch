package cardswitch.server;

import static cardswitch.server.MessageHandler.FaultEffect.NONE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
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

  private static MessageHandler echo(AtomicInteger handled) {
    return (id, message) -> {
      handled.incrementAndGet();
      return MessageHandler.Outcome.answer(TestMessages.answerTo(message), NONE);
    };
  }
}
