import type { Schemas } from "../api/client";

export type Tone = "good" | "warn" | "bad" | "neutral";
export type Status = { tone: Tone; word: string };

export function issuerStatus(status: Schemas["IssuerStatus"]): Status {
  switch (status) {
    case "UP":
      return { tone: "good", word: "up" };
    case "DOWN":
      return { tone: "bad", word: "down" };
    case "UNKNOWN":
      // Unknown is not up (design 45).
      return { tone: "warn", word: "unknown" };
    default:
      return unreachable(status);
  }
}

export function transactionStatus(state: Schemas["TransactionState"]): Status {
  switch (state) {
    case "APPROVED":
      return { tone: "good", word: state };
    case "TIMED_OUT":
    case "REVERSING":
      return { tone: "warn", word: state };
    case "REFUSED":
    case "FORWARDED":
    case "DECLINED":
    case "REVERSED":
      return { tone: "neutral", word: state };
    default:
      return unreachable(state);
  }
}

export function adviceStatus(state: Schemas["Advice"]["state"]): Status {
  switch (state) {
    case "PENDING":
      return { tone: "warn", word: "pending" };
    case "DONE":
      return { tone: "good", word: "done" };
    case "DEAD_LETTER":
      return { tone: "bad", word: "dead letter" };
    default:
      return unreachable(state);
  }
}

// The compiler refuses a new value of the API that has no case above.
function unreachable(value: never): never {
  throw new Error(`No case for ${String(value)}`);
}
