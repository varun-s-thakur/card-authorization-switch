package cardswitch.server.journal;

import cardswitch.iso.Pan;
import cardswitch.iso.SampleMessages;
import cardswitch.server.card.PanKeys;
import cardswitch.server.card.PanVault;
import cardswitch.server.card.TestKeys;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Requests for the journal, equal but for a trace number of their own. */
public final class StoredRequests {

  /** The three {@code PAN_} variables that {@link #VAULT} was made from. */
  public static final Map<String, String> KEYS = TestKeys.environment(1);

  public static final PanVault VAULT = new PanVault(PanKeys.fromEnvironment(KEYS));
  public static final Pan CARD = SampleMessages.card();
  public static final Instant SENT = Instant.parse("2026-12-24T09:59:58Z");

  private static final AtomicInteger STAN = new AtomicInteger();

  private StoredRequests() {}

  public static Authorization next() {
    IdempotencyKey key =
        new IdempotencyKey("123456", String.format("%06d", STAN.incrementAndGet()), SENT);
    return new Authorization(
        key,
        VAULT.protect(CARD, key.panContext()),
        "000000",
        12_345,
        "840",
        "150817",
        "1223",
        "REF000000001",
        "TERM0001",
        "SAMPLE MERCHANT");
  }
}
