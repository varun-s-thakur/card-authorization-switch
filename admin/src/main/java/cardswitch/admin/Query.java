package cardswitch.admin;

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The query parameters of one request, each checked against its form in {@code openapi.yaml}. An
 * unknown one, a repeated one and a wrong one are a {@link BadRequest}.
 */
final class Query {

  static final Pattern RRN = Pattern.compile("[ -~]{12}");
  static final Pattern STAN = Pattern.compile("[0-9]{6}");
  static final Pattern LAST4 = Pattern.compile("[0-9]{4}");
  static final Pattern CODE = Pattern.compile("[0-9]{2}");
  private static final Pattern LIMIT = Pattern.compile("[0-9]{1,3}");

  // RFC 3339. The year has four digits and is not 0, which PostgreSQL does not have.
  private static final Pattern TIME =
      Pattern.compile(
          "(?!0000)[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?"
              + "([Zz]|[+-][0-9]{2}:[0-9]{2})");

  private static final int DEFAULT_LIMIT = 50;
  private static final int MOST_ROWS = 100;

  private final Map<String, String[]> parameters;

  private Query(Map<String, String[]> parameters) {
    this.parameters = parameters;
  }

  /**
   * @param allowed the names that the path takes
   */
  static Query of(Map<String, String[]> parameters, String... allowed) {
    Set<String> names = Set.of(allowed);
    for (Map.Entry<String, String[]> parameter : parameters.entrySet()) {
      // The name is not repeated: it is as much what was sent as a value is.
      if (!names.contains(parameter.getKey())) {
        throw new BadRequest("A parameter is unknown.");
      }
      if (parameter.getValue().length != 1) {
        throw new BadRequest("The parameter " + parameter.getKey() + " is given twice.");
      }
    }
    return new Query(parameters);
  }

  Optional<String> text(String name, Pattern form) {
    String[] values = parameters.get(name);
    if (values == null) {
      return Optional.empty();
    }
    if (!form.matcher(values[0]).matches()) {
      throw BadRequest.of(name);
    }
    return Optional.of(values[0]);
  }

  <E extends Enum<E>> Optional<E> choice(String name, Class<E> type) {
    String[] values = parameters.get(name);
    if (values == null) {
      return Optional.empty();
    }
    for (E constant : type.getEnumConstants()) {
      if (constant.name().equals(values[0])) {
        return Optional.of(constant);
      }
    }
    throw BadRequest.of(name);
  }

  Optional<OffsetDateTime> time(String name) {
    return text(name, TIME)
        .map(text -> {
          try {
            return OffsetDateTime.parse(text.toUpperCase(Locale.ROOT))
                .withOffsetSameInstant(ZoneOffset.UTC);
          } catch (DateTimeException e) {
            throw BadRequest.of(name);
          }
        });
  }

  int limit() {
    int limit = text("limit", LIMIT).map(Integer::parseInt).orElse(DEFAULT_LIMIT);
    if (limit < 1 || limit > MOST_ROWS) {
      throw BadRequest.of("limit");
    }
    return limit;
  }

  Optional<Cursor> cursor() {
    String[] values = parameters.get("cursor");
    return values == null ? Optional.empty() : Optional.of(Cursor.read(values[0]));
  }
}
