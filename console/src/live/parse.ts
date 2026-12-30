import type { Schemas } from "../api/client";

// The stream's JSON comes from outside, so its shape is checked here and nowhere else. A field that is added to
// openapi.yaml does not compile until it has its check.

type Check<T> = (value: unknown) => value is T;
type Shape<T> = { [K in keyof T]-?: Check<T[K]> };

const text: Check<string> = (value): value is string => typeof value === "string";
const textOrNull: Check<string | null> = (value): value is string | null => value === null || text(value);
const numberOrNull: Check<number | null> = (value): value is number | null =>
  value === null || (typeof value === "number" && Number.isFinite(value));

function oneOf<T extends string>(...words: T[]): Check<T> {
  return (value): value is T => words.some((word) => word === value);
}

function shaped<T>(shape: Shape<T>): Check<T> {
  return (value): value is T => {
    if (typeof value !== "object" || value === null) {
      return false;
    }
    const fields = new Map<string, unknown>(Object.entries(value));
    return Object.entries<(field: unknown) => boolean>(shape).every(([name, check]) => check(fields.get(name)));
  };
}

function listOf<T>(check: Check<T>): Check<T[]> {
  return (value): value is T[] => Array.isArray(value) && value.every(check);
}

const issuer = shaped<Schemas["IssuerNow"]>({
  id: text,
  status: oneOf("UP", "DOWN", "UNKNOWN"),
  since: textOrNull,
  p99Ms: numberOrNull,
  inFlight: numberOrNull,
  pendingAdvices: numberOrNull,
  oldestPendingSeconds: numberOrNull,
});

const snapshot = shaped<Schemas["Snapshot"]>({
  at: text,
  switchStatus: oneOf("UP", "DOWN", "UNKNOWN"),
  tps: numberOrNull,
  p50Ms: numberOrNull,
  p99Ms: numberOrNull,
  inFlight: numberOrNull,
  timeoutsPerMinute: numberOrNull,
  pendingAdvices: numberOrNull,
  deadLetters: numberOrNull,
  issuers: listOf(issuer),
});

const points = listOf(shaped<Schemas["Point"]>({ at: text, value: numberOrNull }));
const history = shaped<Schemas["History"]>({ tps: points, p50Ms: points, p99Ms: points });

function parse<T>(data: unknown, check: Check<T>): T | null {
  if (typeof data !== "string") {
    return null;
  }
  let value: unknown;
  try {
    value = JSON.parse(data);
  } catch {
    return null;
  }
  return check(value) ? value : null;
}

/** The data of a `snapshot` event, or null if it is not one. */
export const parseSnapshot = (data: unknown) => parse(data, snapshot);

/** The data of a `history` event, or null if it is not one. */
export const parseHistory = (data: unknown) => parse(data, history);
