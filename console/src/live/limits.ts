import type { Schemas } from "../api/client";
import type { Status, Tone } from "../ui/status";

// When a figure is amber or red (docs/design.md section 45, with the reason for each). All limits are here.

const P99_MS = { warn: 50, bad: 1000 };
// Of one issuer's 256 places.
const IN_FLIGHT = { warn: 128, bad: 230 };
const TIMEOUTS_PER_MINUTE = { warn: 1, bad: 10 };
const WAITING_ADVICES = 1;
/** Red when the oldest advice has waited longer than this. */
const OLDEST_ADVICE_SECONDS = 3600;
const DEAD_LETTERS = 1;

const WORDS: Record<Tone, string> = { good: "ok", warn: "warning", bad: "critical", neutral: "not known" };

const level = (tone: Tone): Status => ({ tone, word: WORDS[tone] });

function byLimits(value: number | null, limits: { warn: number; bad: number }): Status {
  if (value === null) {
    return level("neutral");
  }
  return level(value >= limits.bad ? "bad" : value >= limits.warn ? "warn" : "good");
}

export const p99Level = (milliseconds: number | null) => byLimits(milliseconds, P99_MS);

export const timeoutsLevel = (perMinute: number | null) => byLimits(perMinute, TIMEOUTS_PER_MINUTE);

/** The limit is for one issuer, so the fullest one counts, not the sum. */
export function inFlightLevel(issuers: readonly Schemas["IssuerNow"][]): Status {
  const known = issuers.flatMap((issuer) => (issuer.inFlight === null ? [] : [issuer.inFlight]));
  const fullest = byLimits(known.length === 0 ? null : Math.max(...known), IN_FLIGHT);
  // "ok" for all is only true if each is known.
  return fullest.tone === "good" && known.length < issuers.length ? level("neutral") : fullest;
}

export function safLevel(waiting: number | null, issuers: readonly Schemas["IssuerNow"][]): Status {
  if (waiting === null) {
    return level("neutral");
  }
  // An age that is not known can't be said to be over the limit: advices that wait are a warning then.
  const overdue = ({ oldestPendingSeconds: age }: Schemas["IssuerNow"]) => age !== null && age > OLDEST_ADVICE_SECONDS;
  if (issuers.some(overdue)) {
    return level("bad");
  }
  return level(waiting >= WAITING_ADVICES ? "warn" : "good");
}

export const deadLetterLevel = (count: number | null) =>
  level(count === null ? "neutral" : count >= DEAD_LETTERS ? "bad" : "good");
