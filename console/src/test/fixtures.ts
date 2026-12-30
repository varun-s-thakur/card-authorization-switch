import type { Schemas } from "../api/client";

// Made-up rows of test cards, masked, with a BIN that starts with 99. The types are those of openapi.yaml.

const AT = "2026-12-30T14:02:31.000Z";

function transaction(
  id: number,
  state: Schemas["TransactionState"],
  responseCode: string | null,
): Schemas["Transaction"] {
  return {
    id,
    receivedAt: "2026-12-30T14:01:07.120Z",
    panMasked: "990002******1234",
    amountMinor: 2500,
    currency: "978",
    issuerId: state === "REFUSED" ? null : "ISSUER_B",
    state,
    responseCode,
  };
}

/** One of each state: the compiler asks for a new one. */
export const transactions: Record<Schemas["TransactionState"], Schemas["Transaction"]> = {
  REFUSED: transaction(1, "REFUSED", "14"),
  FORWARDED: transaction(2, "FORWARDED", null),
  APPROVED: transaction(3, "APPROVED", "00"),
  DECLINED: transaction(4, "DECLINED", "51"),
  TIMED_OUT: transaction(5, "TIMED_OUT", "68"),
  REVERSING: transaction(6, "REVERSING", "68"),
  REVERSED: transaction(7, "REVERSED", "68"),
};

const pending: Schemas["Advice"] = {
  state: "PENDING",
  reason: "timeout",
  attempts: 3,
  refusals: 0,
  nextMti: "0421",
  nextAttemptAt: "2026-12-30T14:05:10.000Z",
  responseCode: null,
  createdAt: "2026-12-30T14:01:17.131Z",
  updatedAt: AT,
};

export const advices: Schemas["AdviceRow"][] = [
  {
    transactionId: 6,
    transactionState: "REVERSING",
    issuerId: "ISSUER_B",
    panMasked: "990002******1234",
    amountMinor: 2500,
    currency: "978",
    advice: pending,
  },
  {
    transactionId: 5,
    transactionState: "TIMED_OUT",
    issuerId: "ISSUER_B",
    panMasked: "990002******5678",
    amountMinor: 900,
    currency: "392",
    advice: { ...pending, state: "DEAD_LETTER", nextMti: null, nextAttemptAt: null, responseCode: "96", refusals: 10 },
  },
];

export const detail: Schemas["TransactionDetail"] = {
  transaction: transactions.REVERSED,
  fields: {
    acquirerId: "990100",
    stan: "000007",
    transmittedAt: "2026-12-30T14:01:07.000Z",
    processingCode: "000000",
    localTime: "140107",
    localDate: "1230",
    rrn: "636414000007",
    terminalId: "TERM0001",
    merchantId: "MERCHANT0000001",
    authCode: null,
    issuerStan: "000042",
    issuerTransmittedAt: "2026-12-30T14:01:07.130Z",
    updatedAt: AT,
  },
  trail: [
    {
      id: 1,
      at: "2026-12-30T14:01:07.120Z",
      event: "received",
      fromState: null,
      toState: "FORWARDED",
      detail: null,
    },
    {
      id: 2,
      at: "2026-12-30T14:01:17.131Z",
      event: "state_changed",
      fromState: "FORWARDED",
      toState: "TIMED_OUT",
      detail: "timeout",
    },
  ],
  trailCut: false,
  reversals: [],
  advice: { ...pending, state: "DONE", nextMti: null, nextAttemptAt: null, responseCode: "00" },
};

const issuerNow: Schemas["IssuerNow"] = {
  id: "ISSUER_A",
  status: "UP",
  since: "2026-12-30T09:00:00.000Z",
  p99Ms: 12,
  inFlight: 20,
  pendingAdvices: 0,
  oldestPendingSeconds: 0,
};

/** A quiet moment with one issuer up and one down. */
export const snapshot: Schemas["Snapshot"] = {
  at: AT,
  switchStatus: "UP",
  tps: 412.4,
  p50Ms: 8.1,
  p99Ms: 18.2,
  inFlight: 23,
  timeoutsPerMinute: 0,
  pendingAdvices: 37,
  deadLetters: 0,
  issuers: [
    issuerNow,
    {
      id: "ISSUER_B",
      status: "DOWN",
      since: "2026-12-30T14:01:12.000Z",
      p99Ms: null,
      inFlight: 3,
      pendingAdvices: 37,
      oldestPendingSeconds: 130,
    },
  ],
};

/** `count` points, 5 s apart, the last one 5 s before the snapshot above. */
export function points(count: number, value: number | null): Schemas["Point"][] {
  return Array.from({ length: count }, (_, i) => ({
    at: new Date(Date.parse(AT) - (count - i) * 5000).toISOString(),
    value,
  }));
}

export const history: Schemas["History"] = { tps: points(3, 400), p50Ms: points(3, 8), p99Ms: points(3, 20) };

export const issuers: Schemas["IssuerList"] = {
  at: AT,
  items: [
    {
      id: "ISSUER_B",
      status: "DOWN",
      since: "2026-12-30T14:01:12.000Z",
      p99Ms: null,
      inFlight: 0,
      pendingAdvices: 37,
      oldestPendingSeconds: 130,
      lastHeardAt: "2026-12-30T14:01:43.000Z",
      timeoutPercent: 2.1,
      deadLetters: 1,
      p99History: [{ at: AT, value: null }],
      outages: [{ from: "2026-12-30T14:01:12.000Z", to: null, startedEarlier: false }],
      outagesCut: false,
    },
  ],
};
