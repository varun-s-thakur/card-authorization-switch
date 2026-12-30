import type { ReactNode } from "react";
import { Link } from "react-router";
import type { Schemas } from "../api/client";
import type { Status } from "../ui/status";
import { StatusBadge } from "../ui/StatusBadge";
import { Unknown } from "../ui/Values";
import { deadLetterLevel, inFlightLevel, p99Level, safLevel, timeoutsLevel } from "./limits";
import styles from "./Live.module.css";
import { milliseconds, rounded } from "./numbers";

/** The six figures of now. Each is judged as it is shown, so that the number and its word never disagree. */
export function Tiles({ snapshot }: { snapshot: Schemas["Snapshot"] }) {
  const { tps, p99Ms, inFlight, timeoutsPerMinute, pendingAdvices, deadLetters, issuers } = snapshot;
  const p99 = p99Ms === null ? null : rounded(p99Ms);
  const timeouts = timeoutsPerMinute === null ? null : Math.round(timeoutsPerMinute);
  return (
    <dl className={styles.tiles}>
      <Tile name="TPS">{tps === null ? <Unknown /> : rounded(tps)}</Tile>
      <Tile name="p99" level={p99Level(p99)}>
        {p99 === null ? <Unknown /> : milliseconds(p99)}
      </Tile>
      <Tile name="In flight" level={inFlight === null ? inFlightLevel([]) : inFlightLevel(issuers)}>
        {inFlight ?? <Unknown />}
      </Tile>
      <Tile name="Timeouts/min" level={timeoutsLevel(timeouts)}>
        {timeouts ?? <Unknown />}
      </Tile>
      <Tile name="Advices waiting" level={safLevel(pendingAdvices, issuers)}>
        {pendingAdvices === null ? <Unknown /> : <Link to="/saf">{pendingAdvices}</Link>}
      </Tile>
      <Tile name="Dead letters" level={deadLetterLevel(deadLetters)}>
        {deadLetters === null ? <Unknown /> : <Link to="/saf?tab=dead">{deadLetters}</Link>}
      </Tile>
    </dl>
  );
}

function Tile({ name, level, children }: { name: string; level?: Status; children: ReactNode }) {
  return (
    <div className={styles.tile}>
      <dt>{name}</dt>
      <dd className={styles.value}>{children}</dd>
      {level !== undefined && (
        <dd>
          <StatusBadge status={level} />
        </dd>
      )}
    </div>
  );
}
