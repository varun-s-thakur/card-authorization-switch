package cardswitch.server.journal;

import java.time.Instant;
import java.time.LocalDate;

/** What {@link SettlementStore#settle} did. */
public sealed interface SettlementResult {

  /**
   * The day is settled and committed, by this call or an earlier one.
   *
   * @param createdAt when its items were picked
   */
  record Settled(Instant createdAt) implements SettlementResult {}

  /**
   * A later day has been settled and this one never was. Nothing has changed.
   *
   * @param next the first day after it that is settled
   */
  record LaterDaySettled(LocalDate next) implements SettlementResult {}
}
