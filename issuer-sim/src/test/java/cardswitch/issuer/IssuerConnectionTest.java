package cardswitch.issuer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Field;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.SampleMessages;
import cardswitch.iso.Wire;
import cardswitch.iso.card.TestCards;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.SortedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class IssuerConnectionTest {

  private static final String BIN = "99000101";

  private static byte[] echo(String stan) {
    SortedMap<Integer, String> fields = Wire.fields(SampleMessages.of(Mti.NETWORK_REQUEST));
    fields.put(Field.STAN.number(), stan);
    return Wire.message(Mti.NETWORK_REQUEST.code(), fields);
  }

  @Test
  void awaitSent_waitsForTheAnswerOnItsWay_andTheNextOneIsLost() throws Exception {
    IssuerSimConfig config = IssuerSimConfig.builder(BIN).latency(Duration.ZERO).build();
    List<Pan> cards = TestCards.deck(BIN, 1, 1);
    Responder responder = new Responder(config, new IssuerRules(cards, 1, 1, 0, 1, 1));
    Silence silence = new Silence();
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        StuckSocket stuck = new StuckSocket(server.getLocalPort(), false);
        TestClient client = new TestClient(server.accept())) {
      IssuerConnection connection =
          new IssuerConnection(1, stuck, config, responder, silence, _ -> {});
      connection.start();
      try {
        client.send(echo("000001"));
        assertThat(stuck.writing.await(20, SECONDS)).as("the first answer is stuck").isTrue();
        client.send(TestClient.authorization(cards.getFirst(), 1, "RRN000000001"));
        Await.until("the purchase is decided", () -> !responder.decisions().isEmpty());

        silence.set(true);
        assertThat(connection.awaitSent(Duration.ofMillis(50))).as("while stuck").isFalse();
        stuck.letGo.countDown();
        assertThat(connection.awaitSent(Duration.ofSeconds(20))).isTrue();
        silence.set(false);
        client.send(echo("000003"));

        assertThat(client.receive().get(Field.STAN)).contains("000001");
        assertThat(client.receive().get(Field.STAN)).as("not the purchase").contains("000003");
      } finally {
        connection.close("test");
      }
      assertThat(connection.awaitEnd(Duration.ofSeconds(20))).isTrue();
    }
  }
}
