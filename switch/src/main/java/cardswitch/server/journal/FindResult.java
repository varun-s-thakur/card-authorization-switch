package cardswitch.server.journal;

/** What a look into the journal found. */
public sealed interface FindResult {

  record Found(StoredAuthorization row) implements FindResult {}

  /** There is no row with this key. */
  record NotFound() implements FindResult {}

  /** The journal could not be read. */
  record Failed() implements FindResult {}
}
