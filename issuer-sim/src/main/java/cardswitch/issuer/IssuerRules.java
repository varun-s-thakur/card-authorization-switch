package cardswitch.issuer;

import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * The issuer's answer to an authorization (docs/design.md section 29) and the balances of its
 * cards. Safe to use from many threads: a balance is checked and changed under that card's lock.
 */
public final class IssuerRules {

  /** One card. Its monitor guards its balance. */
  private static final class Account {
    private long balance;

    Account(long balance) {
      this.balance = balance;
    }
  }

  // Filled in the constructor and only read after it, so it needs no lock.
  private final Map<Pan, Account> accounts = new HashMap<>();
  private final long limit;
  private final int declinePercent;
  private final long seed;

  /**
   * @param balance what each card holds at the start, in minor units
   * @param limit the largest amount of one purchase, in minor units
   * @param declinePercent how many of 100 otherwise good requests get {@code 05}
   */
  public IssuerRules(List<Pan> cards, long balance, long limit, int declinePercent, long seed) {
    cards.forEach(card -> accounts.put(card, new Account(balance)));
    this.limit = limit;
    this.declinePercent = declinePercent;
    this.seed = seed;
  }

  /**
   * Decides, and takes the amount from the balance if the answer is an approval. The first rule
   * that matches wins: unknown card {@code 14}, over the limit {@code 61}, over the balance {@code
   * 51}, picked by chance {@code 05}.
   *
   * @param rrn field 37, from which the random choices are made
   */
  public Decision decide(Pan card, long amount, String rrn) {
    Account account = accounts.get(card);
    if (account == null) {
      return new Decision.Declined(ResponseCode.INVALID_CARD_NUMBER);
    }
    if (amount > limit) {
      return new Decision.Declined(ResponseCode.EXCEEDS_LIMIT);
    }
    synchronized (account) {
      if (amount > account.balance) {
        return new Decision.Declined(ResponseCode.INSUFFICIENT_FUNDS);
      }
      if (Chance.picks(seed, rrn, Chance.Choice.DECLINE, declinePercent)) {
        return new Decision.Declined(ResponseCode.DO_NOT_HONOUR);
      }
      account.balance -= amount;
    }
    int code = Chance.of(seed, rrn, Chance.Choice.AUTHORIZATION_CODE).nextInt(1_000_000);
    return new Decision.Approved(String.valueOf(1_000_000 + code).substring(1));
  }

  /** What a card has left; empty for a card this issuer does not have. */
  public OptionalLong balance(Pan card) {
    Account account = accounts.get(card);
    if (account == null) {
      return OptionalLong.empty();
    }
    synchronized (account) {
      return OptionalLong.of(account.balance);
    }
  }
}
