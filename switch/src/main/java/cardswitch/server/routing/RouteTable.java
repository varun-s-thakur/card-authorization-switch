package cardswitch.server.routing;

import cardswitch.iso.Pan;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Which issuer a card belongs to, by the first 8 digits of its number (docs/design.md section 26).
 * Never changed once built: a change of the routes makes a new table.
 */
public final class RouteTable {

  /**
   * One card range.
   *
   * @param binLow the first 8 digits of the lowest card, 8 digits long
   * @param binHigh the same of the highest card; it belongs to the range too
   * @param issuerId as in the {@code issuer} table
   */
  public record Route(int binLow, int binHigh, String issuerId) {
    public Route {
      Objects.requireNonNull(issuerId, "issuerId");
      if (binLow > binHigh) {
        throw new IllegalArgumentException("a range starts at its lower end");
      }
    }
  }

  private static final int BIN_LENGTH = 8;

  private final TreeMap<Integer, Route> byLowerEnd = new TreeMap<>();

  /**
   * @throws IllegalArgumentException if two ranges overlap, which the database does not allow
   */
  public RouteTable(List<Route> routes) {
    for (Route route : routes) {
      byLowerEnd.put(route.binLow(), route);
    }
    if (byLowerEnd.size() < routes.size() || hasOverlap()) {
      throw new IllegalArgumentException("two routes overlap");
    }
  }

  /** Empty if no range holds the card. */
  public Optional<String> issuerFor(Pan pan) {
    int bin = Integer.parseInt(pan.digits().substring(0, BIN_LENGTH));
    // Ranges don't overlap, so only the one that starts closest below can hold the number.
    return Optional.ofNullable(byLowerEnd.floorEntry(bin))
        .map(Map.Entry::getValue)
        .filter(route -> bin <= route.binHigh())
        .map(Route::issuerId);
  }

  /** The number of ranges. */
  public int size() {
    return byLowerEnd.size();
  }

  private boolean hasOverlap() {
    int previousEnd = -1;
    for (Route route : byLowerEnd.values()) {
      if (route.binLow() <= previousEnd) {
        return true;
      }
      previousEnd = route.binHigh();
    }
    return false;
  }
}
