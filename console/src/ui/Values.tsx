import { formatAmount } from "../format/amount";
import { formatDuration, formatGap, formatUtc, millisecondsBetween } from "../format/time";
import styles from "./Values.module.css";

// A null is "not known" and shows as a dash, never as 0 or as an old value.

export function Unknown() {
  return (
    <>
      <span aria-hidden="true">–</span>
      <span className="visually-hidden">not known</span>
    </>
  );
}

export function Amount({ minorUnits, currency }: { minorUnits: number | null; currency: string }) {
  return minorUnits === null ? (
    <Unknown />
  ) : (
    <span className={styles.number}>{formatAmount(minorUnits, currency)}</span>
  );
}

export function UtcTime({ time, toSeconds = false }: { time: string | null; toSeconds?: boolean }) {
  const text = time === null ? null : formatUtc(time, toSeconds);
  if (time === null || text === null) {
    return <Unknown />;
  }
  return (
    <time className={styles.number} dateTime={time}>
      {text}
    </time>
  );
}

export function Gap({ from, to }: { from: string | null; to: string | null }) {
  const between = from === null || to === null ? null : millisecondsBetween(from, to);
  return between === null ? <Unknown /> : <span className={styles.number}>{formatGap(between)}</span>;
}

/** Counted from the `at` of the answer and not from the browser's clock, which may be wrong. */
export function Age({ since, at }: { since: string | null; at: string }) {
  const between = since === null ? null : millisecondsBetween(since, at);
  return between === null ? <Unknown /> : <span className={styles.number}>{formatDuration(between)}</span>;
}
