package cardswitch.server;

import cardswitch.iso.IsoMessage;

/** How the exchange of one request with an issuer ended. */
sealed interface IssuerReply {

  /** The issuer's answer to this request: every field it echoes equals the one sent. */
  record Answered(IsoMessage answer) implements IssuerReply {}

  /** Certain: the request never left the switch, so there is nothing to reverse. */
  record NotSent() implements IssuerReply {}

  /** Not sent either: another request with this STAN still waits on the same connection. */
  record StanInUse() implements IssuerReply {}

  /** The request may have reached the issuer, and no usable answer came. */
  record NoAnswer(Reason reason) implements IssuerReply {}

  /** Why there is no answer. */
  enum Reason {
    TIMEOUT,
    LINK_LOST
  }
}
