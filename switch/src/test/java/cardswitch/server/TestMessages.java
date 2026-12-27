package cardswitch.server;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.ResponseCode;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.IntStream;

/** Echo messages for the connection tests, told apart by their STAN. */
final class TestMessages {

  private TestMessages() {}

  static IsoMessage request(int stan) {
    return fields(Mti.NETWORK_REQUEST, String.format(Locale.ROOT, "%06d", stan)).build();
  }

  static List<IsoMessage> requests(int count) {
    return IntStream.rangeClosed(1, count).mapToObj(TestMessages::request).toList();
  }

  static IsoMessage answerTo(DecodeResult received) {
    if (!(received instanceof DecodeResult.Valid(IsoMessage request))) {
      throw new IllegalStateException("the test sent a message that does not decode");
    }
    return fields(Mti.NETWORK_RESPONSE, stanOf(request))
        .responseCode(ResponseCode.APPROVED)
        .build();
  }

  /** The answer that a handler gives at once, if any. */
  static Optional<IsoMessage> answerOf(MessageHandler.Outcome outcome) {
    if (outcome instanceof MessageHandler.Outcome.Done(Optional<IsoMessage> answer, var _)) {
      return answer;
    }
    throw new AssertionError("the handler wants to go on later");
  }

  static String stanOf(IsoMessage message) {
    return message.get(Field.STAN).orElseThrow();
  }

  /** The messages as frames, one after another, so that a test can send them in one write. */
  static byte[] frames(List<IsoMessage> messages) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    messages.forEach(message -> out.writeBytes(frame(IsoCodec.encode(message))));
    return out.toByteArray();
  }

  /** The length prefix and these bytes, for a message that the encoder refuses. */
  static byte[] frame(byte[] body) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(body.length >>> 8);
    out.write(body.length);
    out.writeBytes(body);
    return out.toByteArray();
  }

  private static IsoMessage.Builder fields(Mti mti, String stan) {
    return IsoMessage.builder(mti)
        .set(Field.TRANSMISSION_DATE_TIME, "1223093817")
        .set(Field.STAN, stan)
        .set(Field.NETWORK_MANAGEMENT_CODE, "301");
  }
}
