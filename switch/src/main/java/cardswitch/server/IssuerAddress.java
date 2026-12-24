package cardswitch.server;

import java.util.Objects;

/**
 * An issuer and where it listens.
 *
 * @param id as in the {@code issuer} table
 * @param host an address, or a name that is looked up again for each connect. A lookup has no limit
 *     of ours
 */
record IssuerAddress(String id, String host, int port) {

  private static final int LARGEST_PORT = 0xFFFF;

  IssuerAddress {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(host, "host");
    if (port < 1 || port > LARGEST_PORT) {
      throw new IllegalArgumentException("port must be 1 to " + LARGEST_PORT);
    }
  }
}
