import { describe, expect, it } from "vitest";
import { history, snapshot } from "../test/fixtures";
import { parseHistory, parseSnapshot } from "./parse";

describe("the stream's data", () => {
  it("is taken when it has the shape of the API", () => {
    expect(parseSnapshot(JSON.stringify(snapshot))).toEqual(snapshot);
    expect(parseHistory(JSON.stringify(history))).toEqual(history);
  });

  it.each([
    ["no text", 7],
    ["no JSON", "{"],
    ["not an object", "null"],
    ["a field missing", JSON.stringify({ ...snapshot, tps: undefined })],
    ["a text for a number", JSON.stringify({ ...snapshot, p99Ms: "18" })],
    ["an unknown status", JSON.stringify({ ...snapshot, switchStatus: "FINE" })],
    ["a wrong issuer", JSON.stringify({ ...snapshot, issuers: [{ id: "A" }] })],
  ])("is refused: %s", (_, data) => {
    expect(parseSnapshot(data)).toBeNull();
  });

  it("is refused for a history with a wrong point", () => {
    expect(parseHistory(JSON.stringify({ ...history, tps: [{ value: 1 }] }))).toBeNull();
  });
});
