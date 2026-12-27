package cardswitch.acquirer;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.frame.FrameLimits;
import cardswitch.iso.frame.FrameReader;
import cardswitch.iso.frame.FrameWriter;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * A server that answers as a test says, for one connection or a fixed number of them. One platform
 * thread for each reads and writes it in turn.
 */
final class FakeSwitch implements AutoCloseable {

  private static final Duration WAIT = Duration.ofSeconds(20);

  @FunctionalInterface
  interface Behaviour {
    /** Returns false to close the connection. */
    boolean on(IsoMessage request, Socket socket, FrameWriter writer) throws IOException;
  }

  private final ServerSocket server;
  private final CompletableFuture<Void> served = new CompletableFuture<>();

  FakeSwitch(Behaviour behaviour) throws IOException {
    this(1, behaviour);
  }

  /**
   * @param connections how many are accepted; with more than one, the behaviour is called from
   *     several threads
   */
  FakeSwitch(int connections, Behaviour behaviour) throws IOException {
    server = new ServerSocket(0, connections, InetAddress.getLoopbackAddress());
    server.setSoTimeout(Math.toIntExact(WAIT.toMillis()));
    Thread.ofPlatform()
        .daemon()
        .name("test-fake-switch")
        .start(() -> accept(connections, behaviour));
  }

  int port() {
    return server.getLocalPort();
  }

  private void accept(int connections, Behaviour behaviour) {
    List<CompletableFuture<Void>> ends = new ArrayList<>();
    try {
      for (int i = 0; i < connections; i++) {
        Socket socket = server.accept();
        CompletableFuture<Void> end = new CompletableFuture<>();
        ends.add(end);
        Thread.ofPlatform()
            .daemon()
            .name("test-fake-switch-" + i)
            .start(() -> serve(socket, behaviour, end));
      }
    } catch (IOException e) {
      served.completeExceptionally(e);
      return;
    }
    var _ =
        CompletableFuture.allOf(ends.toArray(CompletableFuture[]::new))
            .whenComplete((nothing, failure) -> {
              if (failure == null) {
                served.complete(null);
              } else {
                served.completeExceptionally(failure);
              }
            });
  }

  private static void serve(Socket accepted, Behaviour behaviour, CompletableFuture<Void> end) {
    try (Socket socket = accepted) {
      FrameReader reader = FrameReader.of(socket, FrameLimits.DEFAULT);
      FrameWriter writer = new FrameWriter(socket.getOutputStream(), FrameLimits.DEFAULT);
      Optional<byte[]> frame = reader.next(WAIT);
      while (frame.isPresent()
          && behaviour.on(
              ((DecodeResult.Valid) IsoCodec.decode(frame.get())).message(), socket, writer)) {
        frame = reader.next(WAIT);
      }
      end.complete(null);
    } catch (IOException | RuntimeException e) {
      end.completeExceptionally(e);
    }
  }

  /** Fails the test if the server itself failed. */
  @Override
  public void close() throws IOException, ExecutionException, TimeoutException {
    try {
      served.get(WAIT.toMillis(), MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while waiting for the fake switch", e);
    } finally {
      server.close();
    }
  }
}
