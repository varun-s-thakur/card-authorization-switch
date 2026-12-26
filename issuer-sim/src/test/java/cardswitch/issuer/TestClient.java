package cardswitch.issuer;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.SampleMessages;
import cardswitch.iso.Wire;
import cardswitch.iso.frame.FrameLimits;
import cardswitch.iso.frame.FrameReader;
import cardswitch.iso.frame.FrameWriter;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.Optional;
import java.util.SortedMap;

/** A plain client of the simulator: it sends a message and reads what comes back. */
final class TestClient implements AutoCloseable {

  private static final Duration WAIT = Duration.ofSeconds(20);

  private final Socket socket;
  private final FrameReader reader;
  private final FrameWriter writer;

  TestClient(int port) throws IOException {
    this(new Socket(InetAddress.getLoopbackAddress(), port));
  }

  TestClient(Socket socket) throws IOException {
    this.socket = socket;
    reader = FrameReader.of(socket, FrameLimits.DEFAULT);
    writer = new FrameWriter(socket.getOutputStream(), FrameLimits.DEFAULT);
  }

  /** An {@code 0100} for this card, with every mandatory field. */
  static IsoMessage authorization(Pan card, long amount, String rrn) {
    SortedMap<Integer, String> sample = Wire.fields(SampleMessages.of(Mti.AUTHORIZATION_REQUEST));
    IsoMessage.Builder request = IsoMessage.builder(Mti.AUTHORIZATION_REQUEST).pan(card);
    for (Field field : Field.values()) {
      String value = sample.get(field.number());
      if (value != null
          && field != Field.PAN
          && field != Field.AMOUNT
          && field != Field.RETRIEVAL_REFERENCE) {
        request.set(field, value);
      }
    }
    return request.amount(amount).set(Field.RETRIEVAL_REFERENCE, rrn).build();
  }

  /** The advice as the switch sends it, for a request it has sent before. */
  static IsoMessage advice(Mti type, IsoMessage original, String stan) {
    SortedMap<Integer, String> fields = Wire.fields(original);
    fields.put(
        Field.ORIGINAL_DATA_ELEMENTS.number(),
        "0100"
            + fields.get(Field.STAN.number())
            + fields.get(Field.TRANSMISSION_DATE_TIME.number())
            + "0".repeat(11 - fields.get(Field.ACQUIRER_ID.number()).length())
            + fields.get(Field.ACQUIRER_ID.number())
            + "0".repeat(11));
    fields.put(Field.STAN.number(), stan);
    IsoMessage.Builder advice = IsoMessage.builder(type).pan(original.pan().orElseThrow());
    for (Field field : Field.values()) {
      if (field != Field.PAN && fields.containsKey(field.number())) {
        advice.set(field, fields.get(field.number()));
      }
    }
    return advice.build();
  }

  void send(IsoMessage message) throws IOException {
    send(IsoCodec.encode(message));
  }

  void send(byte[] message) throws IOException {
    writer.write(message);
  }

  void sendRaw(byte... bytes) throws IOException {
    socket.getOutputStream().write(bytes);
  }

  /** Sends nothing more. The simulator then closes the connection. */
  void endOutput() throws IOException {
    socket.shutdownOutput();
  }

  /** The next answer. */
  IsoMessage receive() throws IOException {
    byte[] frame = reader.next(WAIT).orElseThrow(() -> new IOException("closed"));
    DecodeResult decoded = IsoCodec.decode(frame);
    if (decoded instanceof DecodeResult.Valid valid) {
      return valid.message();
    }
    throw new IOException("not a valid message: " + decoded.getClass().getSimpleName());
  }

  /** True if the simulator closed the connection without sending anything. */
  boolean isClosedByPeer() throws IOException {
    try {
      Optional<byte[]> frame = reader.next(WAIT);
      return frame.isEmpty();
    } catch (java.net.SocketException e) {
      // A reset: it closed with bytes of ours unread.
      return true;
    }
  }

  @Override
  public void close() throws IOException {
    socket.close();
  }
}
