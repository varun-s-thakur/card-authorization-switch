package cardswitch.issuer;

import static java.lang.System.Logger.Level.WARNING;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Optional;

/**
 * Reads the lines that a person types to take the simulator down and bring it back (docs/design.md
 * section 29). The end of the input ends only this reader.
 */
final class Commands {

  private static final System.Logger LOG = System.getLogger(Commands.class.getName());

  /** A longer line is an unknown command, whatever it starts with. The rest of it is not kept. */
  static final int LONGEST_LINE = 64;

  private static final Map<String, Outage> KNOWN =
      Map.of(
          "refuse", Outage.REFUSE,
          "hang-up", Outage.HANG_UP,
          "silent", Outage.SILENT,
          "up", Outage.NONE);

  private final InputStream in;
  private final IssuerSim sim;

  Commands(InputStream in, IssuerSim sim) {
    this.in = new BufferedInputStream(in);
    this.sim = sim;
  }

  /**
   * Starts the reader. It is a daemon thread, because nothing can interrupt a read of the console,
   * and a platform thread, because such a read would hold on to the carrier of a virtual one.
   */
  Thread start() {
    return Thread.ofPlatform().name("issuer-commands").daemon().start(this::run);
  }

  private void run() {
    try {
      Optional<String> line = nextLine();
      while (line.isPresent()) {
        obey(line.orElseThrow());
        line = nextLine();
      }
    } catch (IOException e) {
      LOG.log(WARNING, "event=commands_failed error=" + e.getClass().getSimpleName());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void obey(String line) throws InterruptedException {
    boolean tooLong = line.length() > LONGEST_LINE;
    String command = line.strip();
    if (command.isEmpty() && !tooLong) {
      return;
    }
    Optional<Outage> kind = tooLong ? Optional.empty() : Optional.ofNullable(KNOWN.get(command));
    if (kind.isEmpty()) {
      // Not repeated: it could be a card number.
      LOG.log(WARNING, "event=unknown_command known=refuse,hang-up,silent,up");
      return;
    }
    sim.outage(kind.orElseThrow());
  }

  /**
   * The next line, or empty at the end of the input. Of a line that is too long it returns one
   * character more than the limit. A byte is a character: the commands are ASCII.
   */
  private Optional<String> nextLine() throws IOException {
    StringBuilder line = new StringBuilder();
    int next = in.read();
    if (next < 0) {
      return Optional.empty();
    }
    while (next >= 0 && next != '\n') {
      if (line.length() <= LONGEST_LINE) {
        line.append((char) next);
      }
      next = in.read();
    }
    return Optional.of(line.toString());
  }
}
