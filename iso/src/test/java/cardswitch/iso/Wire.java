package cardswitch.iso;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Builds the bytes of a message by hand, without the production encoder or
 * bitmap, so that a test
 * can send what the encoder refuses to. A character stands for one byte, so
 * bytes above 0x7F can be
 * sent.
 */
final class Wire {

  private Wire() {
  }

  /**
   * The bytes of a message with these fields. Values are written as given,
   * without padding or
   * checks.
   */
  static byte[] message(String mti, Map<Integer, String> fields) {
    SortedMap<Integer, String> ordered = new TreeMap<>(fields);
    boolean secondary = !ordered.isEmpty() && ordered.lastKey() > 64;
    byte[] bitmaps = new byte[secondary ? 16 : 8];
    if (secondary) {
      bitmaps[0] |= (byte) 0x80;
    }
    for (int number : ordered.keySet()) {
      bitmaps[(number - 1) / 8] |= (byte) (1 << (7 - (number - 1) % 8));
    }

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(mti.getBytes(ISO_8859_1));
    out.writeBytes(bitmaps);
    ordered.forEach((number, value) -> {
      if (number == 2 || number == 32) {
        String prefix = (value.length() < 10 ? "0" : "") + value.length();
        out.writeBytes(prefix.getBytes(ISO_8859_1));
      }
      out.writeBytes(value.getBytes(ISO_8859_1));
    });
    return out.toByteArray();
  }

  /**
   * The fields of a message as field number and wire value, ready to be changed
   * by a test.
   */
  static SortedMap<Integer, String> fields(IsoMessage message) {
    SortedMap<Integer, String> fields = new TreeMap<>();
    for (Field field : message.fields()) {
      fields.put(field.number(), message.wireValue(field));
    }
    return fields;
  }
}
