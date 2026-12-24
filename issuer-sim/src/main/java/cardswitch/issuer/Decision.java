package cardswitch.issuer;

import cardswitch.iso.ResponseCode;

/** What the issuer decided about one authorization. */
public sealed interface Decision {

  ResponseCode code();

  /**
   * An approval.
   *
   * @param authorizationCode field 38 of the answer
   */
  record Approved(String authorizationCode) implements Decision {
    @Override
    public ResponseCode code() {
      return ResponseCode.APPROVED;
    }
  }

  record Declined(ResponseCode code) implements Decision {}
}
