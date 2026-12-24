package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class JournalStateTest {

  /** The table of docs/design.md section 21. */
  @ParameterizedTest
  @EnumSource
  void onlyForwarded_canChange(JournalState from) {
    Set<JournalState> next = EnumSet.allOf(JournalState.class);
    next.removeIf(to -> !from.canBecome(to));

    assertThat(next)
        .isEqualTo(
            from == JournalState.FORWARDED
                ? EnumSet.of(JournalState.REFUSED, JournalState.APPROVED, JournalState.DECLINED)
                : EnumSet.noneOf(JournalState.class));
  }
}
