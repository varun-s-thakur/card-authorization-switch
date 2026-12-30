import type { Schemas } from "../api/client";
import { useIssuers } from "../api/useIssuers";
import { formatDuration } from "../format/time";
import { ReadError, useLastError } from "../ui/ReadError";
import { Loading } from "../ui/States";
import { Unknown } from "../ui/Values";
import styles from "./Saf.module.css";

/** The advices of all issuers, added up. */
export function Summary() {
  const { data, error, dataUpdatedAt, refetch } = useIssuers();
  const failed = useLastError(error, data);
  return (
    <>
      <ReadError error={failed} readAt={data === undefined ? 0 : dataUpdatedAt} onRetry={() => void refetch()} />
      {data === undefined && failed === null && <Loading what="the totals" />}
      {data !== undefined && <Totals issuers={data.items} />}
    </>
  );
}

function Totals({ issuers }: { issuers: Schemas["Issuer"][] }) {
  const waiting = total(
    issuers.map((issuer) => issuer.pendingAdvices),
    add,
  );
  const oldest = total(
    issuers.map((issuer) => issuer.oldestPendingSeconds),
    Math.max,
  );
  const dead = total(
    issuers.map((issuer) => issuer.deadLetters),
    add,
  );
  return (
    <dl className={styles.totals}>
      <div>
        <dt>Waiting</dt>
        <dd>{waiting ?? <Unknown />}</dd>
      </div>
      <div>
        <dt>Oldest</dt>
        {/* The switch reports 0 when nothing waits, which is no age. */}
        <dd>{oldest === null ? <Unknown /> : waiting === 0 ? "none" : formatDuration(oldest * 1000)}</dd>
      </div>
      <div>
        <dt>Dead letters</dt>
        <dd>{dead ?? <Unknown />}</dd>
      </div>
    </dl>
  );
}

const add = (a: number, b: number) => a + b;

// One issuer that is not known makes the whole not known: a part of a sum would read as all of it.
function total(values: (number | null)[], combine: (a: number, b: number) => number): number | null {
  return values.reduce<number | null>((sum, value) => (sum === null || value === null ? null : combine(sum, value)), 0);
}
