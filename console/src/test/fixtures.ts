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

export const issuers: Schemas["IssuerList"] = {
  at: AT,
  items: [
    {
      id: "ISSUER_B",
      status: "DOWN",
      since: "2026-12-30T14:01:12.000Z",
      p99Ms: null,
      pendingAdvices: 37,
      lastHeardAt: "2026-12-30T14:01:43.000Z",
      inFlight: 0,
      timeoutPercent: 2.1,
      deadLetters: 1,
      oldestPendingSeconds: 130,
      p99History: [{ at: AT, value: null }],
      outages: [{ from: "2026-12-30T14:01:12.000Z", to: null, startedEarlier: false }],
      outagesCut: false,
    },
  ],
};
