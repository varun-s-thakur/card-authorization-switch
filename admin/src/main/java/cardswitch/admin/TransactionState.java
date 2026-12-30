package cardswitch.admin;

/** The states of a transaction, as the journal stores them (docs/design.md section 21). */
enum TransactionState {
  REFUSED,
  FORWARDED,
  APPROVED,
  DECLINED,
  TIMED_OUT,
  REVERSING,
  REVERSED
}
