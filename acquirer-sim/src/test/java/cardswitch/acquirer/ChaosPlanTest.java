package cardswitch.acquirer;

import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Pan;
import cardswitch.iso.card.TestCards;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class ChaosPlanTest {

  private static final int COUNT = 400;

  private static final List<Pan> CARDS = TestCards.deck("99000101", 10, 1);

  @Test
  void theSameSeed_drawsTheSamePlans() {
    assertThat(ChaosPlan.draw(7, CARDS, COUNT)).isEqualTo(ChaosPlan.draw(7, CARDS, COUNT));
  }

  @Test
  void anotherSeed_drawsOtherPlans() {
    assertThat(ChaosPlan.draw(8, CARDS, COUNT)).isNotEqualTo(ChaosPlan.draw(7, CARDS, COUNT));
  }

  @Test
  void aRun_hasEveryKind_andNoTraceNumberTwice() {
    List<ChaosPlan> plans = ChaosPlan.draw(7, CARDS, COUNT);

    assertThat(plans).extracting(ChaosPlan::kind).contains(ChaosPlan.Kind.values());
    assertThat(plans.stream().flatMap(plan -> Stream.of(plan.stan(), plan.reversalStan())))
        .hasSize(2 * COUNT)
        .doesNotHaveDuplicates();
    assertThat(plans).extracting(ChaosPlan::rrn).doesNotHaveDuplicates();
  }
}
