package cardswitch.issuer;

/** The ways in which a simulated issuer can be down (docs/design.md section 29). */
public enum Outage {
  /** It works. */
  NONE,
  /** The port and all connections are closed: the system refuses a connect. */
  REFUSE,
  /** All connections are closed, and a new one is closed as soon as it is accepted. */
  HANG_UP,
  /** Everything is accepted, read and decided, and nothing is answered. */
  SILENT
}
