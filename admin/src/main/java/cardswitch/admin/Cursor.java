package cardswitch.admin;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where a page ended: the two values it was sorted by. Its form is not promised to anyone, so it
 * can change. PostgreSQL keeps microseconds, and so does this.
 */
record Cursor(Instant at, long id) {

  private static final Pattern ENCODED = Pattern.compile("[A-Za-z0-9_-]{1,64}");
  private static final Pattern DECODED = Pattern.compile("([0-9]{1,17})\\.([0-9]{1,11})");
  private static final long MICROS = 1_000_000;

  static Cursor read(String text) {
    if (ENCODED.matcher(text).matches()) {
      try {
        Matcher parts = DECODED.matcher(new String(Base64.getUrlDecoder().decode(text), US_ASCII));
        if (parts.matches()) {
          long micros = Long.parseLong(parts.group(1));
          return new Cursor(
              Instant.ofEpochSecond(micros / MICROS, micros % MICROS * 1000),
              Long.parseLong(parts.group(2)));
        }
      } catch (IllegalArgumentException e) {
        // Not base64 after all.
      }
    }
    throw BadRequest.of("cursor");
  }

  String write() {
    long micros = ChronoUnit.MICROS.between(Instant.EPOCH, at);
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString((micros + "." + id).getBytes(US_ASCII));
  }

  OffsetDateTime time() {
    return at.atOffset(ZoneOffset.UTC);
  }
}
