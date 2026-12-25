package cardswitch.server.journal;

import static cardswitch.server.journal.JournalState.APPROVED;
import static cardswitch.server.journal.JournalState.DECLINED;
import static cardswitch.server.journal.JournalState.FORWARDED;
import static cardswitch.server.journal.JournalState.REFUSED;
import static cardswitch.server.journal.JournalState.REVERSED;
import static cardswitch.server.journal.JournalState.REVERSING;
import static cardswitch.server.journal.JournalState.TIMED_OUT;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class JournalStateTest {

  private static final Map<JournalState, Set<JournalState>> ALLOWED =
      Map.of(
          FORWARDED, Set.of(REFUSED, APPROVED, DECLINED, TIMED_OUT),
          APPROVED, Set.of(REVERSING),
          TIMED_OUT, Set.of(REVERSED),
          REVERSING, Set.of(REVERSED),
          REFUSED, Set.of(),
          DECLINED, Set.of(),
          REVERSED, Set.of());

  /** The tables of docs/design.md sections 21 and 30. */
  @ParameterizedTest
  @EnumSource
  void onlyTheChangesOfTheDesign_areAllowed(JournalState from) {
    Set<JournalState> next = EnumSet.allOf(JournalState.class);
    next.removeIf(to -> !from.canBecome(to));

    assertThat(next).isEqualTo(ALLOWED.get(from));
  }
}
