import { Link } from "react-router";
import type { Schemas } from "../api/client";
import { formatClock } from "../format/time";
import { issuerStatus } from "../ui/status";
import { StatusBadge } from "../ui/StatusBadge";
import { Empty } from "../ui/States";
import { Unknown } from "../ui/Values";
import styles from "./Live.module.css";
import { milliseconds } from "./numbers";

export function IssuerList({ issuers }: { issuers: readonly Schemas["IssuerNow"][] }) {
  return (
    <section aria-labelledby="live-issuers">
      <h2 id="live-issuers">
        <Link to="/issuers">Issuers</Link>
      </h2>
      {issuers.length === 0 ? (
        <Empty title="No issuers">
          <p>None could be read from the database.</p>
        </Empty>
      ) : (
        <ul className={styles.issuers}>
          {issuers.map((issuer) => (
            <Issuer key={issuer.id} issuer={issuer} />
          ))}
        </ul>
      )}
    </section>
  );
}

function Issuer({ issuer }: { issuer: Schemas["IssuerNow"] }) {
  return (
    <li>
      <h3>{issuer.id}</h3>
      <p>
        <StatusBadge status={issuerStatus(issuer.status)} />
        {issuer.status === "DOWN" && issuer.since !== null && <Since time={issuer.since} />}
      </p>
      <p>
        p99 {issuer.p99Ms === null ? <Unknown /> : milliseconds(issuer.p99Ms)}, advices waiting{" "}
        {issuer.pendingAdvices ?? <Unknown />}
      </p>
    </li>
  );
}

function Since({ time }: { time: string }) {
  const date = new Date(time);
  return Number.isNaN(date.getTime()) ? null : (
    <>
      {" "}
      since <time dateTime={time}>{formatClock(date)}</time> UTC
    </>
  );
}
