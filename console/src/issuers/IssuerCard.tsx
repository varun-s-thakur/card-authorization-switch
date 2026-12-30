import type { ReactNode } from "react";
import { Link } from "react-router";
import type { Schemas } from "../api/client";
import { Chart } from "../ui/Chart";
import { issuerStatus } from "../ui/status";
import { StatusBadge } from "../ui/StatusBadge";
import { Age, Unknown, UtcTime } from "../ui/Values";
import styles from "./Issuers.module.css";

const milliseconds = (value: number) => `${value < 10 ? value.toFixed(1) : Math.round(value)} ms`;

/** `at` is when the answer was made: every age counts from it. */
export function IssuerCard({ issuer, at }: { issuer: Schemas["Issuer"]; at: string }) {
  const heading = `issuer-${issuer.id}`;
  return (
    <article className={styles.card} aria-labelledby={heading}>
      <h2 id={heading}>{issuer.id}</h2>
      <p>
        <StatusBadge status={issuerStatus(issuer.status)} /> <Since issuer={issuer} />
      </p>
      <dl className={styles.figures}>
        <Figure name="Last heard">
          {issuer.lastHeardAt === null ? (
            <Unknown />
          ) : (
            <>
              <Age since={issuer.lastHeardAt} at={at} /> ago
            </>
          )}
        </Figure>
        <Figure name="In flight">{issuer.inFlight ?? <Unknown />}</Figure>
        <Figure name="p99">{issuer.p99Ms === null ? <Unknown /> : milliseconds(issuer.p99Ms)}</Figure>
        <Figure name="Timeouts, 5 min">
          {issuer.timeoutPercent === null ? <Unknown /> : `${issuer.timeoutPercent.toFixed(1)} %`}
        </Figure>
        <Figure name="Advices waiting">
          {issuer.pendingAdvices === null ? (
            <Unknown />
          ) : (
            <Link to="/saf" aria-label={`${issuer.pendingAdvices} advices waiting at ${issuer.id}`}>
              {issuer.pendingAdvices}
            </Link>
          )}
        </Figure>
        <Figure name="Dead letters">
          {issuer.deadLetters === null ? (
            <Unknown />
          ) : (
            <Link to="/saf?tab=dead" aria-label={`${issuer.deadLetters} dead letters at ${issuer.id}`}>
              {issuer.deadLetters}
            </Link>
          )}
        </Figure>
      </dl>
      <Chart
        title={`p99 of ${issuer.id}, last 15 minutes`}
        lines={[{ name: "p99", points: issuer.p99History }]}
        format={milliseconds}
        height={48}
      />
      <h3>Outages, last 24 hours</h3>
      <Outages issuer={issuer} at={at} />
    </article>
  );
}

function Since({ issuer }: { issuer: Schemas["Issuer"] }) {
  if (issuer.status === "UNKNOWN") {
    return <span>Nothing is known: the metrics can’t be read, or the switch does not answer them.</span>;
  }
  return (
    <span>
      since <UtcTime time={issuer.since} toSeconds />
    </span>
  );
}

function Outages({ issuer, at }: { issuer: Schemas["Issuer"]; at: string }) {
  if (issuer.outages === null) {
    return <p>The outages can’t be read now.</p>;
  }
  if (issuer.outages.length === 0) {
    return <p>No outage.</p>;
  }
  return (
    <>
      <ul className={styles.outages}>
        {issuer.outages.map((outage) => (
          // The start of the 24 hours moves at each read, so it is no key.
          <li key={outage.startedEarlier ? "earlier" : outage.from}>
            {/* One from before the 24 hours has only their start for `from`. */}
            {outage.startedEarlier && "before "}
            <UtcTime time={outage.from} toSeconds />
            {" → "}
            {outage.to === null ? "now" : <UtcTime time={outage.to} toSeconds />}
            {outage.startedEarlier ? " (at least " : " ("}
            <Age since={outage.from} at={outage.to ?? at} />)
          </li>
        ))}
      </ul>
      {issuer.outagesCut && <p>There were more: only the newest {issuer.outages.length} are shown.</p>}
    </>
  );
}

function Figure({ name, children }: { name: string; children: ReactNode }) {
  return (
    <div>
      <dt>{name}</dt>
      <dd>{children}</dd>
    </div>
  );
}
