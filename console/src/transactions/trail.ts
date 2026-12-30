import type { Schemas } from "../api/client";

// What happened to one payment, in words (docs/design.md sections 30 to 36 say what each event means). The journal
// stores that an answer was decided and not that it was sent, so the words say "decided".

/** `previousAt` is the time of the step before, for the gap between them; null for the first. */
export type Step = { key: string; at: string; previousAt: string | null; text: string };

type Detail = Schemas["TransactionDetail"];
type Event = Schemas["TrailEvent"];
type Entry = Omit<Step, "previousAt">;

export function trailSteps(detail: Detail): Step[] {
  const entries: Entry[] = [];
  const reversals = [...detail.reversals];
  let requeued = false;

  // The events keep their order. An 0400 goes before the first event that is not older: it caused that event.
  function addReversalsUpTo(time: number) {
    for (let next = reversals[0]; next !== undefined && Date.parse(next.receivedAt) <= time; next = reversals[0]) {
      entries.push(reversalEntry(next));
      reversals.shift();
    }
  }
  for (const event of detail.trail) {
    addReversalsUpTo(Date.parse(event.at));
    requeued ||= event.event === "requeued";
    entries.push({ key: `event-${event.id}`, at: event.at, text: sentence(event, detail, requeued) });
  }
  entries.push(...reversals.map(reversalEntry));

  return entries.map((entry, index) => ({ ...entry, previousAt: entries[index - 1]?.at ?? null }));
}

function reversalEntry(reversal: Schemas["Reversal"]): Entry {
  return {
    key: `reversal-${reversal.stan}-${reversal.transmittedAt}`,
    at: reversal.receivedAt,
    text: `0400 received from the acquirer (STAN ${reversal.stan})`,
  };
}

function sentence(event: Event, detail: Detail, requeued: boolean): string {
  const { issuerId, responseCode } = detail.transaction;
  const decided = responseCode === null ? "" : `: decided ${responseCode}`;
  const note = event.detail === null ? "" : ` (${event.detail})`;
  switch (event.event) {
    case "received":
      if (event.toState === "FORWARDED") {
        return issuerId === null ? "0100 received and forwarded" : `0100 received, forwarded to ${issuerId}`;
      }
      return event.toState === "REFUSED" ? `0100 received and refused${decided}` : "0100 received";
    case "state_changed":
      return stateChange(event, detail, requeued, decided);
    case "reversed_before_request":
      return "The 0400 came before its 0100: the 0100 was stored as refused, decided 91";
    case "advice_refused":
      return `The issuer refused the reversal advice${note}: it will be tried again`;
    case "dead_letter":
      return `Dead letter${note}: the switch stops trying until someone requeues it`;
    case "requeued":
      return `Put back in the queue by hand${note}`;
    case "lost_race":
      return `Another change came first${note}: this step changed nothing`;
    default:
      // The API leaves this set open (admin/openapi.yaml): a new event shows its name and is not lost.
      return `${event.event}${note}`;
  }
}

function stateChange(event: Event, detail: Detail, requeued: boolean, decided: string): string {
  const to = event.toState;
  switch (to) {
    case "APPROVED":
      return "The issuer approved: decided 00";
    case "DECLINED":
      return `The issuer declined${decided}`;
    case "REFUSED":
      return `The request did not leave the switch${decided}`;
    case "TIMED_OUT":
      return `${timedOut(event.detail)}, reversal advice queued`;
    case "REVERSING":
      return "The approval is to be undone, as the acquirer asked: reversal advice queued";
    case "REVERSED":
      return `${confirmed(event.detail, detail.advice, requeued)}: REVERSED`;
    case "FORWARDED":
    case null:
      return `State changed${to === null ? "" : ` to ${to}`}`;
    default:
      return unreachable(to);
  }
}

// The reasons of docs/design.md section 30, as the switch writes them into `detail`.
function timedOut(reason: string | null): string {
  switch (reason) {
    case "timeout":
      return "No answer from the issuer in time (timeout): decided 68";
    case "link_lost":
      return "The link to the issuer was lost while waiting: decided 68";
    case "unusable_answer":
      return "The issuer’s answer did not say what became of it: decided 68";
    case "acquirer_reversal":
      return "Reversed by the acquirer while waiting for the issuer";
    case "recovered":
      return "Found unfinished and timed out: decided 68";
    case null:
      return "Timed out";
    default:
      return `Timed out (${reason})`;
  }
}

/** The journal keeps no time for each attempt, so only their number is given. */
function confirmed(note: string | null, advice: Detail["advice"], requeued: boolean): string {
  const code = /^advice confirmed with ([0-9]{2})$/.exec(note ?? "")?.[1];
  const what = `Advice confirmed${code === undefined ? "" : ` with ${code}`}`;
  // A requeue sets the count to 1 and not to 0 (docs/design.md section 37).
  const count = advice === null ? 0 : advice.attempts - (requeued ? 1 : 0);
  if (count <= 0) {
    return what;
  }
  const attempts = count === 1 ? "1 attempt" : `${count} attempts`;
  return `${what} after ${attempts}${requeued ? " since the requeue" : ""}`;
}

// The compiler refuses a new state of the API that has no case above.
function unreachable(value: never): never {
  throw new Error(`No case for ${String(value)}`);
}
