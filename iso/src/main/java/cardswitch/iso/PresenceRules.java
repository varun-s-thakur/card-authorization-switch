package cardswitch.iso;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Which fields each message type carries, and the error-reply rule: docs/design.md section 13. The
 * encoder and the decoder both ask here.
 */
final class PresenceRules {

  private enum Presence {
    MANDATORY,
    /** Mandatory, except in a reply that reports a format error or an invalid transaction. */
    ECHO,
    /** Mandatory in an approval, not allowed otherwise. */
    IF_APPROVED,
    OPTIONAL
  }

  private static final Map<Mti, Map<Field, Presence>> TABLE = table();

  private PresenceRules() {}

  /**
   * The fields that are missing or not allowed, in ascending field order.
   *
   * @param wellFormed the message, holding only the fields that passed their format rule
   * @param malformed fields that were present but failed it. They are already reported, so they are
   *     not judged again here.
   */
  static List<Violation> check(IsoMessage wellFormed, Set<Field> malformed) {
    Map<Field, Presence> row = TABLE.get(wellFormed.mti());
    Optional<ResponseCode> code = wellFormed.responseCode();
    boolean errorReply =
        code.equals(Optional.of(ResponseCode.FORMAT_ERROR))
            || code.equals(Optional.of(ResponseCode.INVALID_TRANSACTION));
    boolean approved = code.equals(Optional.of(ResponseCode.APPROVED));

    List<Violation> violations = new ArrayList<>();
    for (Field field : Field.values()) {
      if (malformed.contains(field)) {
        continue;
      }
      Presence presence = row.get(field);
      boolean present = wellFormed.has(field);
      boolean required =
          presence == Presence.MANDATORY
              || (presence == Presence.ECHO && !errorReply)
              || (presence == Presence.IF_APPROVED && approved);
      boolean forbidden = presence == null || (presence == Presence.IF_APPROVED && !approved);
      if (required && !present) {
        violations.add(violation(Violation.Kind.MISSING, field));
      } else if (forbidden && present) {
        violations.add(violation(Violation.Kind.NOT_ALLOWED, field));
      }
    }
    return violations;
  }

  /** See {@link Mti#echoedFields()}. */
  static Set<Field> echoedBy(Mti mti) {
    Set<Field> echoed = EnumSet.noneOf(Field.class);
    TABLE
        .get(mti)
        .forEach((field, presence) -> {
          if (presence == Presence.ECHO) {
            echoed.add(field);
          }
        });
    return Collections.unmodifiableSet(echoed);
  }

  private static Violation violation(Violation.Kind kind, Field field) {
    return new Violation(kind, field, Violation.NOT_ON_WIRE, 0);
  }

  private static Map<Mti, Map<Field, Presence>> table() {
    Map<Mti, Map<Field, Presence>> table = new EnumMap<>(Mti.class);
    for (Mti mti : Mti.values()) {
      table.put(mti, Collections.unmodifiableMap(row(mti)));
    }
    return Collections.unmodifiableMap(table);
  }

  private static Map<Field, Presence> row(Mti mti) {
    Map<Field, Presence> row = new EnumMap<>(Field.class);
    switch (mti) {
      case NETWORK_REQUEST ->
          add(
              row,
              Presence.MANDATORY,
              Field.TRANSMISSION_DATE_TIME,
              Field.STAN,
              Field.NETWORK_MANAGEMENT_CODE);
      case NETWORK_RESPONSE -> {
        add(
            row,
            Presence.ECHO,
            Field.TRANSMISSION_DATE_TIME,
            Field.STAN,
            Field.NETWORK_MANAGEMENT_CODE);
        add(row, Presence.MANDATORY, Field.RESPONSE_CODE);
      }
      case AUTHORIZATION_REQUEST ->
          add(
              row,
              Presence.MANDATORY,
              Field.PAN,
              Field.PROCESSING_CODE,
              Field.AMOUNT,
              Field.TRANSMISSION_DATE_TIME,
              Field.STAN,
              Field.LOCAL_TIME,
              Field.LOCAL_DATE,
              Field.ACQUIRER_ID,
              Field.RETRIEVAL_REFERENCE,
              Field.TERMINAL_ID,
              Field.MERCHANT_ID,
              Field.CURRENCY);
      case AUTHORIZATION_RESPONSE -> {
        addEchoedByResponses(row);
        add(row, Presence.IF_APPROVED, Field.AUTHORIZATION_CODE);
      }
      case REVERSAL_REQUEST, REVERSAL_ADVICE, REVERSAL_ADVICE_REPEAT -> {
        add(
            row,
            Presence.MANDATORY,
            Field.PAN,
            Field.PROCESSING_CODE,
            Field.AMOUNT,
            Field.TRANSMISSION_DATE_TIME,
            Field.STAN,
            Field.LOCAL_TIME,
            Field.LOCAL_DATE,
            Field.ACQUIRER_ID,
            Field.RETRIEVAL_REFERENCE,
            Field.TERMINAL_ID,
            Field.MERCHANT_ID,
            Field.CURRENCY,
            Field.ORIGINAL_DATA_ELEMENTS);
        add(row, Presence.OPTIONAL, Field.AUTHORIZATION_CODE);
      }
      case REVERSAL_RESPONSE, REVERSAL_ADVICE_RESPONSE -> {
        addEchoedByResponses(row);
        add(row, Presence.ECHO, Field.ORIGINAL_DATA_ELEMENTS);
      }
    }
    return row;
  }

  /**
   * What an answer to an authorization or a reversal has in common. The card number is not in it.
   */
  private static void addEchoedByResponses(Map<Field, Presence> row) {
    add(
        row,
        Presence.ECHO,
        Field.PROCESSING_CODE,
        Field.AMOUNT,
        Field.TRANSMISSION_DATE_TIME,
        Field.STAN,
        Field.ACQUIRER_ID,
        Field.RETRIEVAL_REFERENCE,
        Field.TERMINAL_ID,
        Field.CURRENCY);
    add(row, Presence.MANDATORY, Field.RESPONSE_CODE);
  }

  private static void add(Map<Field, Presence> row, Presence presence, Field... fields) {
    for (Field field : fields) {
      row.put(field, presence);
    }
  }
}
