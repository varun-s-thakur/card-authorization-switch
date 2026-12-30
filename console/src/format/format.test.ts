import { describe, expect, it } from "vitest";
import { formatAmount } from "./amount";
import { formatClock, formatDuration, formatGap, formatUtc, millisecondsBetween } from "./time";

describe("an amount", () => {
  it.each([
    [2500, "978", "25.00 EUR"],
    [5, "978", "0.05 EUR"],
    [0, "840", "0.00 USD"],
    [999999999999, "826", "9999999999.99 GBP"],
    [900, "392", "900 JPY"],
    [1234, "414", "1.234 KWD"],
    [7, "048", "0.007 BHD"],
    [2500, "999", "2500 minor units, currency 999"],
  ])("%i of %s is %s", (minorUnits, currency, shown) => {
    expect(formatAmount(minorUnits, currency)).toBe(shown);
  });
});

describe("a time", () => {
  it("is shown in UTC, whatever the zone of the browser", () => {
    expect(new Date().getTimezoneOffset()).not.toBe(0);
    expect(formatUtc("2026-12-30T14:02:31.12Z")).toBe("2026-12-30 14:02:31.120 UTC");
    expect(formatUtc("2026-12-30T14:02:31+02:00")).toBe("2026-12-30 12:02:31.000 UTC");
  });

  it("is 00:00:00 at midnight, not 24:00:00", () => {
    expect(formatUtc("2027-01-01T00:00:00Z")).toBe("2027-01-01 00:00:00.000 UTC");
    expect(formatClock(new Date("2027-01-01T00:00:00Z"))).toBe("00:00:00");
  });

  it("is null for text that is none", () => {
    expect(formatUtc("yesterday")).toBeNull();
    expect(millisecondsBetween("yesterday", "2027-01-01T00:00:00Z")).toBeNull();
  });
});

describe("an age", () => {
  it.each([
    [0, "0s"],
    [999, "0s"],
    [48_000, "48s"],
    [130_000, "2m 10s"],
    [3_900_000, "1h 5m"],
    [86_400_000, "1d 0h"],
    [187_200_000, "2d 4h"],
    [-5_000, "0s"],
  ])("%i ms is %s", (milliseconds, shown) => {
    expect(formatDuration(milliseconds)).toBe(shown);
  });
});

describe("a gap", () => {
  it.each([
    [0, "+0.0 s"],
    [10_011, "+10.0 s"],
    [59_999, "+59.9 s"],
    [105_349, "+1m 45s"],
    [-200, "+0.0 s"],
  ])("%i ms is %s", (milliseconds, shown) => {
    expect(formatGap(milliseconds)).toBe(shown);
  });
});
