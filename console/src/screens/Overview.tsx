import type { Schemas } from "../api/client";
import { formatClock } from "../format/time";
import { IssuerList } from "../live/IssuerList";
import styles from "../live/Live.module.css";
import { milliseconds, rounded } from "../live/numbers";
import { retryNow } from "../live/store";
import { Tiles } from "../live/Tiles";
import { useLive } from "../live/useLive";
import { Chart } from "../ui/Chart";
import { Loading } from "../ui/States";
import { Screen } from "./Screen";

export function Overview() {
  const { snapshot, history, stale, lost } = useLive();
  return (
    <Screen title="Overview">
      {snapshot === null && !lost && <Loading what="the live figures" />}
      {snapshot === null && lost && (
        <div className={styles.banner} role="alert">
          <p>
            <span aria-hidden="true">▲ </span>The live figures can’t be read. It is tried again by itself.
          </p>
          <button type="button" onClick={retryNow}>
            Try again
          </button>
        </div>
      )}
      {snapshot !== null && (
        <>
          {stale && <Old at={snapshot.at} />}
          <SwitchState status={snapshot.switchStatus} />
          <div className={stale ? styles.old : undefined}>
            <Tiles snapshot={snapshot} />
            <div className={styles.body}>
              <div className={styles.charts}>
                <section aria-labelledby="live-tps">
                  <h2 id="live-tps">TPS, last 15 minutes, times in UTC</h2>
                  <Chart
                    title="TPS, last 15 minutes"
                    lines={[{ name: "TPS", points: history.tps }]}
                    format={(value) => String(rounded(value))}
                    height={160}
                    axes
                  />
                </section>
                <section aria-labelledby="live-latency">
                  <h2 id="live-latency">Time in the switch (ms), last 15 minutes, times in UTC</h2>
                  <Chart
                    title="Time in the switch, last 15 minutes"
                    lines={[
                      { name: "p99", points: history.p99Ms },
                      { name: "p50", points: history.p50Ms, second: true },
                    ]}
                    format={milliseconds}
                    height={160}
                    axes
                  />
                </section>
              </div>
              <IssuerList issuers={snapshot.issuers} />
            </div>
          </div>
        </>
      )}
    </Screen>
  );
}

function Old({ at }: { at: string }) {
  const date = new Date(at);
  return (
    <div className={styles.banner} role="alert">
      <p>
        <span aria-hidden="true">◆ </span>Not live: these figures are old.
        {!Number.isNaN(date.getTime()) && ` The last are from ${formatClock(date)} UTC.`}
      </p>
      <button type="button" onClick={retryNow}>
        Try again
      </button>
    </div>
  );
}

function SwitchState({ status }: { status: Schemas["SwitchStatus"] }) {
  switch (status) {
    case "UP":
      return null;
    case "DOWN":
      return (
        <div className={styles.banner} role="alert">
          <p>
            <span aria-hidden="true">▲ </span>The switch is down: it does not answer for its figures.
          </p>
        </div>
      );
    case "UNKNOWN":
      return (
        <div className={styles.banner} role="alert">
          <p>
            <span aria-hidden="true">◆ </span>The metrics can’t be read, so nothing is known of the switch.
          </p>
        </div>
      );
    default:
      return unreachable(status);
  }
}

// The compiler refuses a new value of the API that has no case above.
function unreachable(value: never): never {
  throw new Error(`No case for ${String(value)}`);
}
