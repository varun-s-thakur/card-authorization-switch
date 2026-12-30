import { describe, expect, it } from "vitest";
import type { Schemas } from "../api/client";
import { detail, transactions } from "../test/fixtures";
import { trailSteps } from "./trail";

// The events are those that the switch writes: switch/src/main, server/journal/Journal.java and SafStore.java.

type State = Schemas["TransactionState"];

let nextId = 0;
function event(
  second: number,
  name: string,
  fromState: State | null = null,
  toState: State | null = null,
  note: string | null = null,
): Schemas["TrailEvent"] {
  nextId += 1;
  return { id: nextId, at: at(second), event: name, fromState, toState, detail: note };
}

const at = (second: number) => new Date(Date.UTC(2026, 11, 30, 14, 0, second)).toISOString();

const received = (to: State) => event(0, "received", null, to);
const changed = (second: number, from: State, to: State, note: string | null = null) =>
  event(second, "state_changed", from, to, note);

const reversal = (second: number): Schemas["Reversal"] => ({
  stan: "000009",
  transmittedAt: at(second),
  receivedAt: at(second),
});

function texts(
  state: State,
  trail: Schemas["TrailEvent"][],
  more: Partial<Schemas["TransactionDetail"]> & { responseCode?: string | null } = {},
) {
  const { responseCode = transactions[state].responseCode, ...rest } = more;
  const transaction = { ...transactions[state], responseCode };
  return trailSteps({ ...detail, advice: null, ...rest, transaction, trail }).map((step) => step.text);
}

function done(attempts: number): Schemas["Advice"] {
  if (detail.advice === null) {
    throw new Error("The fixture has an advice.");
  }
  return { ...detail.advice, attempts };
}

describe("the trail", () => {
  it.each<[State, string, string]>([
    ["APPROVED", "00", "The issuer approved: decided 00"],
    ["DECLINED", "51", "The issuer declined: decided 51"],
  ])("tells a payment that ended as %s", (to, code, last) => {
    expect(texts(to, [received("FORWARDED"), changed(1, "FORWARDED", to)], { responseCode: code })).toEqual([
      "0100 received, forwarded to ISSUER_B",
      last,
    ]);
  });

  it.each(["14", "91"])("tells a request that was refused at once with %s", (code) => {
    expect(texts("REFUSED", [received("REFUSED")], { responseCode: code })).toEqual([
      `0100 received and refused: decided ${code}`,
    ]);
  });

  it("tells a request that the link did not take", () => {
    const trail = [received("FORWARDED"), changed(1, "FORWARDED", "REFUSED")];

    expect(texts("REFUSED", trail, { responseCode: "91" })[1]).toBe("The request did not leave the switch: decided 91");
  });

  it("tells a timeout up to the confirmed reversal, with the number of attempts", () => {
    const trail = [
      received("FORWARDED"),
      changed(10, "FORWARDED", "TIMED_OUT", "timeout"),
      changed(115, "TIMED_OUT", "REVERSED", "advice confirmed with 00"),
    ];

    expect(texts("REVERSED", trail, { advice: done(3) })).toEqual([
      "0100 received, forwarded to ISSUER_B",
      "No answer from the issuer in time (timeout): decided 68, reversal advice queued",
      "Advice confirmed with 00 after 3 attempts: REVERSED",
    ]);
  });

  it.each([
    ["link_lost", "The link to the issuer was lost while waiting: decided 68, reversal advice queued"],
    ["unusable_answer", "The issuer’s answer did not say what became of it: decided 68, reversal advice queued"],
    ["recovered", "Found unfinished and timed out: decided 68, reversal advice queued"],
    ["acquirer_reversal", "Reversed by the acquirer while waiting for the issuer, reversal advice queued"],
    ["a_new_reason", "Timed out (a_new_reason), reversal advice queued"],
  ])("says why there was no answer: %s", (reason, text) => {
    const trail = [received("FORWARDED"), changed(10, "FORWARDED", "TIMED_OUT", reason)];

    expect(texts("TIMED_OUT", trail)[1]).toBe(text);
  });

  it("puts the 0400 before the change that it caused", () => {
    const trail = [
      received("FORWARDED"),
      changed(1, "FORWARDED", "APPROVED"),
      changed(30, "APPROVED", "REVERSING", "acquirer_reversal"),
      changed(31, "REVERSING", "REVERSED", "advice confirmed with 94"),
    ];

    expect(texts("REVERSED", trail, { reversals: [reversal(30)], advice: done(1) }).slice(2)).toEqual([
      "0400 received from the acquirer (STAN 000009)",
      "The approval is to be undone, as the acquirer asked: reversal advice queued",
      "Advice confirmed with 94 after 1 attempt: REVERSED",
    ]);
  });

  it("puts a later 0400, which changed nothing, at its time", () => {
    const trail = [received("FORWARDED"), changed(1, "FORWARDED", "DECLINED")];

    expect(texts("DECLINED", trail, { reversals: [reversal(5)] })[2]).toBe(
      "0400 received from the acquirer (STAN 000009)",
    );
  });

  it("tells an 0400 that came before its 0100", () => {
    const trail = [event(2, "reversed_before_request", null, "REFUSED")];

    expect(texts("REFUSED", trail, { reversals: [reversal(2)] })).toEqual([
      "0400 received from the acquirer (STAN 000009)",
      "The 0400 came before its 0100: the 0100 was stored as refused, decided 91",
    ]);
  });

  it("tells refusals up to a dead letter, a requeue and the confirmation", () => {
    const trail = [
      received("FORWARDED"),
      changed(10, "FORWARDED", "TIMED_OUT", "timeout"),
      event(40, "advice_refused", null, null, "refusal 9 with 96"),
      event(50, "dead_letter", null, null, "refusal 10 with 96"),
      event(60, "requeued", null, null, "after 11 attempts and 10 refusals, the last with 96"),
      changed(61, "TIMED_OUT", "REVERSED", "advice confirmed with 00"),
    ];

    expect(texts("REVERSED", trail, { advice: done(2) }).slice(2)).toEqual([
      "The issuer refused the reversal advice (refusal 9 with 96): it will be tried again",
      "Dead letter (refusal 10 with 96): the switch stops trying until someone requeues it",
      "Put back in the queue by hand (after 11 attempts and 10 refusals, the last with 96)",
      "Advice confirmed with 00 after 1 attempt since the requeue: REVERSED",
    ]);
  });

  it("tells a lost race", () => {
    const trail = [event(1, "lost_race", null, null, "wanted FORWARDED to APPROVED")];

    expect(texts("TIMED_OUT", trail)).toEqual([
      "Another change came first (wanted FORWARDED to APPROVED): this step changed nothing",
    ]);
  });

  it("shows an event it does not know by its name", () => {
    expect(texts("APPROVED", [event(1, "something_new")])).toEqual(["something_new"]);
  });

  it("gives each step the time of the step before", () => {
    const trail = [received("FORWARDED"), changed(10, "FORWARDED", "TIMED_OUT", "timeout")];

    const steps = trailSteps({ ...detail, trail, reversals: [reversal(5)] });

    expect(steps.map((step) => step.previousAt)).toEqual([null, at(0), at(5)]);
  });

  it("never says that an answer was sent to the acquirer", () => {
    const trail = [received("FORWARDED"), changed(10, "FORWARDED", "TIMED_OUT", "timeout")];

    expect(texts("TIMED_OUT", trail).join()).not.toMatch(/sent/i);
  });
});
