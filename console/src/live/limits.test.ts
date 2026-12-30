import { describe, expect, it } from "vitest";
import { snapshot } from "../test/fixtures";
import { deadLetterLevel, inFlightLevel, p99Level, safLevel, timeoutsLevel } from "./limits";

const [issuer] = snapshot.issuers as [(typeof snapshot.issuers)[number]];

describe("the limits", () => {
  it.each([
    [p99Level, null, "neutral"],
    [p99Level, 49, "good"],
    [p99Level, 50, "warn"],
    [p99Level, 999, "warn"],
    [p99Level, 1000, "bad"],
    [timeoutsLevel, null, "neutral"],
    [timeoutsLevel, 0, "good"],
    [timeoutsLevel, 1, "warn"],
    [timeoutsLevel, 9, "warn"],
    [timeoutsLevel, 10, "bad"],
    [deadLetterLevel, null, "neutral"],
    [deadLetterLevel, 0, "good"],
    [deadLetterLevel, 1, "bad"],
  ])("%o of %s is %s", (of, value, tone) => {
    expect(of(value).tone).toBe(tone);
  });

  it.each([
    [[127], "good"],
    [[128], "warn"],
    [[229], "warn"],
    [[230], "bad"],
    // Of one issuer: two half full ones are not one that is full.
    [[100, 100], "good"],
    [[100, 230], "bad"],
    // One that is not known may be the full one.
    [[100, null], "neutral"],
    [[128, null], "warn"],
    [[], "neutral"],
  ])("in flight %j is %s", (inFlight, tone) => {
    expect(inFlightLevel(inFlight.map((count) => ({ ...issuer, inFlight: count }))).tone).toBe(tone);
  });

  it.each([
    [null, 0, "neutral"],
    [0, 0, "good"],
    [1, 10, "warn"],
    [5, 3600, "warn"],
    [5, 3601, "bad"],
    [5, null, "warn"],
  ])("%s advices, the oldest of %s s, are %s", (waiting, oldest, tone) => {
    expect(safLevel(waiting, [{ ...issuer, oldestPendingSeconds: oldest }]).tone).toBe(tone);
  });

  it("has a word for each, so that colour is not alone", () => {
    expect([p99Level(1), p99Level(50), p99Level(1000), p99Level(null)].map((status) => status.word)).toEqual([
      "ok",
      "warning",
      "critical",
      "not known",
    ]);
  });
});
