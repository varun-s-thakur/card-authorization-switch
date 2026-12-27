package cardswitch.server;

import static cardswitch.server.MessageHandler.FaultEffect.NONE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class AcquirerListenerTest {

  private static final MessageHandler ECHO =
      (id, message) -> MessageHandler.Outcome.answer(TestMessages.answerTo(message), NONE);

  private static final SwitchConfig TWO_CONNECTIONS =
      SwitchConfig.builder().port(0).maxConnections(2).build();

  @Test
  void connectionAboveTheCap_isClosedAtOnce() throws IOException {
    try (AcquirerListener listener = AcquirerListener.open(TWO_CONNECTIONS, ECHO);
        Peer first = Peer.connect(listener.port());
        Peer second = Peer.connect(listener.port())) {
      assertAnswered(first);
      assertAnswered(second);

      try (Peer third = Peer.connect(listener.port())) {
        third.awaitEnd();
      }

      assertThat(listener.connections()).hasSize(2);
      assertAnswered(first);
    }
  }

  @Test
  void connectionThatEnds_givesItsPermitBack() throws IOException {
    try (AcquirerListener listener = AcquirerListener.open(TWO_CONNECTIONS, ECHO);
        Peer staying = Peer.connect(listener.port())) {
      assertAnswered(staying);
      try (Peer leaving = Peer.connect(listener.port())) {
        assertAnswered(leaving);
      }
      Await.until("the closed connection to end", () -> listener.connections().size() == 1);

      try (Peer next = Peer.connect(listener.port())) {
        assertAnswered(next);
      }
    }
  }

  /** Without this, a peer that sends and hangs up again and again gets work without a limit. */
  @Test
  void connectionThatEndsWithWorkInHand_keepsItsPlaceUntilTheWorkEnds() throws Exception {
    CountDownLatch started = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    MessageHandler working =
        (id, message) ->
            MessageHandler.Outcome.later(
                () -> {
                  started.countDown();
                  await(release);
                  return Optional.of(TestMessages.answerTo(message));
                },
                NONE);
    SwitchConfig config = SwitchConfig.builder().port(0).maxConnections(1).build();
    try (AcquirerListener listener = AcquirerListener.open(config, working)) {
      try (Peer first = Peer.connect(listener.port())) {
        first.send(TestMessages.request(1), TestMessages.request(2));
        await(started);
        listener.connections().getFirst().closeNow(Connection.CloseReason.IO_ERROR);
      }
      assertThat(listener.connections()).as("the socket is gone").isEmpty();

      try (Peer refused = Peer.connect(listener.port())) {
        refused.awaitEnd();
      }
      assertThat(listener.refusedConnections()).isEqualTo(1);
      release.countDown();

      Await.until("the place to be free", () -> isAnswered(listener.port()));
    } finally {
      release.countDown();
    }
  }

  private static boolean isAnswered(int port) {
    try (Peer peer = Peer.connect(port)) {
      peer.send(TestMessages.request(3));
      return peer.receive().isPresent();
    } catch (IOException refused) {
      return false;
    }
  }

  @Test
  void failedAccept_isTriedAgainAndShutdownStillEnds() throws IOException {
    SwitchConfig config =
        SwitchConfig.builder().port(0).acceptRetryPause(Duration.ofMillis(10)).build();
    AcquirerListener listener = AcquirerListener.open(config, ECHO);
    Logs logs = Logs.of(AcquirerListener.class);
    try {
      // Closing the socket underneath makes every accept fail while the listener is
      // open.
      listener.serverSocket().close();
      Await.until(
          "a second try", () -> logs.lines(Level.SEVERE, "event=accept_failed").size() >= 2);
    } finally {
      logs.close();
      listener.close();
    }

    assertThat(listener.isTerminated()).isTrue();
  }

  @Test
  void socketThatCannotBeSetUp_givesItsPermitBackAndAcceptingGoesOn() throws IOException {
    assertFailedSetUpIsSurvived(() -> {
      throw new IllegalStateException("the first socket fails");
    });
  }

  @Test
  void threadThatCannotBeStarted_doesNotEndTheAcceptLoop() throws IOException {
    // Stands in for the JVM's "unable to create native thread".
    assertFailedSetUpIsSurvived(() -> {
      throw new OutOfMemoryError("the first socket fails");
    });
  }

  private static void assertFailedSetUpIsSurvived(Runnable failure) throws IOException {
    SwitchConfig config = SwitchConfig.builder().port(0).maxConnections(1).build();
    AtomicInteger setUps = new AtomicInteger();
    try (AcquirerListener listener =
            AcquirerListener.open(
                config,
                ECHO,
                socket -> {
                  if (setUps.getAndIncrement() == 0) {
                    failure.run();
                  }
                });
        Peer failed = Peer.connect(listener.port())) {
      failed.awaitEnd();

      try (Peer next = Peer.connect(listener.port())) {
        assertAnswered(next);
      }
    }
  }

  @Test
  void connectionWhoseThreadsCannotStart_isLoggedAsABugAndNotAsAShutdown() throws IOException {
    AcquirerListener listener = AcquirerListener.open(TWO_CONNECTIONS, ECHO);
    Logs logs = Logs.of(Connection.class);
    try {
      // From here on no thread can be started; the accept loop already runs.
      listener.threads().shutdown();

      try (Peer failed = Peer.connect(listener.port())) {
        failed.awaitEnd();
      }

      Await.until(
          "the connection to end",
          () -> !logs.lines(Level.INFO, "event=disconnect conn=1 ").isEmpty());
      assertThat(logs.lines(Level.INFO, "event=disconnect "))
          .containsExactly("event=disconnect conn=1 reason=bug");
      Await.until("the registry to be empty", () -> listener.connections().isEmpty());
    } finally {
      logs.close();
      listener.close();
    }
  }

  @Test
  void shutdownThatIsInterrupted_leavesNoConnectionBehind() throws Exception {
    CountDownLatch admitting = new CountDownLatch(1);
    CountDownLatch goOn = new CountDownLatch(1);
    AcquirerListener listener =
        AcquirerListener.open(
            SwitchConfig.builder().port(0).build(),
            ECHO,
            socket -> {
              admitting.countDown();
              await(goOn);
            });
    try (Peer late = Peer.connect(listener.port())) {
      await(admitting);
      // Shutdown gives up its waits while the accept thread still has a socket in
      // hand.
      Thread.currentThread().interrupt();
      listener.close();
      assertThat(Thread.interrupted()).as("the interrupt is kept").isTrue();
      goOn.countDown();

      late.awaitEnd();
      Await.until("no thread left", listener::isTerminated);
      assertThat(listener.connections()).isEmpty();
    } finally {
      goOn.countDown();
      listener.close();
    }
  }

  @Test
  void socketAcceptedAsShutdownBegins_isClosedWithoutBeingStarted() throws Exception {
    CountDownLatch admitting = new CountDownLatch(1);
    CountDownLatch goOn = new CountDownLatch(1);
    AcquirerListener listener =
        AcquirerListener.open(
            SwitchConfig.builder().port(0).build(),
            ECHO,
            socket -> {
              admitting.countDown();
              await(goOn);
            });
    Logs logs = Logs.of(AcquirerListener.class);
    Thread shutdown = Thread.ofPlatform().name("test-shutdown").unstarted(listener::close);
    try (Peer late = Peer.connect(listener.port())) {
      await(admitting);
      shutdown.start();
      // The server socket closes after shutdown has marked itself as begun.
      Await.until("shutdown to begin", () -> listener.serverSocket().isClosed());
      goOn.countDown();

      late.awaitEnd();
      assertThat(shutdown.join(Duration.ofSeconds(20))).isTrue();
      assertThat(logs.lines(Level.INFO, "event=connect ")).isEmpty();
    } finally {
      goOn.countDown();
      logs.close();
      listener.close();
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(20, SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void assertAnswered(Peer peer) throws IOException {
    peer.send(TestMessages.request(1));
    assertThat(peer.receive()).isPresent();
  }
}
