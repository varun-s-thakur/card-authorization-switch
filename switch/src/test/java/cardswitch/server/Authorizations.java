package cardswitch.server;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.SampleMessages;
import cardswitch.iso.Wire;
import java.util.Locale;
import java.util.SortedMap;

/** Authorization messages for the issuer side, told apart by their STAN. */
final class Authorizations {

  private Authorizations() {}

  static String stan(int number) {
    return String.format(Locale.ROOT, "%06d", number);
  }

  /** The 0100 as the switch sends it to the issuer. */
  static IsoMessage request(int stan) {
    return with(SampleMessages.of(Mti.AUTHORIZATION_REQUEST), Field.STAN, stan(stan));
  }

  /** The issuer's approval of a request, or its 0810 to an echo. */
  static IsoMessage answerTo(IsoMessage request) {
    Mti type = request.mti().response().orElseThrow();
    SortedMap<Integer, String> fields = Wire.fields(SampleMessages.of(type));
    for (Field field : type.echoedFields()) {
      fields.put(field.number(), request.get(field).orElseThrow());
    }
    return decode(type, fields);
  }

  /** The same message with another value in one field. */
  static IsoMessage with(IsoMessage message, Field field, String value) {
    SortedMap<Integer, String> fields = Wire.fields(message);
    fields.put(field.number(), value);
    return decode(message.mti(), fields);
  }

  /** The response with another code, without field 38 and the fields given. */
  static IsoMessage refusal(IsoMessage response, String code, Field... without) {
    SortedMap<Integer, String> fields = Wire.fields(response);
    fields.put(Field.RESPONSE_CODE.number(), code);
    fields.remove(Field.AUTHORIZATION_CODE.number());
    for (Field field : without) {
      fields.remove(field.number());
    }
    return decode(response.mti(), fields);
  }

  private static IsoMessage decode(Mti mti, SortedMap<Integer, String> fields) {
    if (IsoCodec.decode(Wire.message(mti.code(), fields))
        instanceof DecodeResult.Valid(IsoMessage message)) {
      return message;
    }
    throw new IllegalStateException("the test built a message that is not valid");
  }
}
