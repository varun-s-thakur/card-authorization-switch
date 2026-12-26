package cardswitch.server.journal;

/**
 * An acquirer's {@code 0400} (docs/design.md section 32).
 *
 * @param key identifies the {@code 0400} itself
 * @param original the key of the {@code 0100} that it undoes, from field 90
 */
public record Reversal(IdempotencyKey key, IdempotencyKey original) {}
