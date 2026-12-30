import { cleanup } from "@testing-library/react";
import { afterAll, afterEach, beforeAll, beforeEach, expect, vi, type MockInstance } from "vitest";
import { FakeEventSource } from "./eventSource";
import { server } from "./server";
import { FakePlot, FakeResizeObserver } from "./uplot";

vi.mock("uplot", async () => ({ default: (await import("./uplot")).FakePlot }));

let consoleError: MockInstance<typeof console.error>;

beforeAll(() => {
  server.listen({ onUnhandledFrame: "error" });
});

beforeEach(() => {
  vi.stubGlobal("ResizeObserver", FakeResizeObserver);
  vi.stubGlobal("EventSource", FakeEventSource);
  consoleError = vi.spyOn(console, "error");
});

afterEach(() => {
  cleanup();
  server.resetHandlers();
  FakePlot.made = [];
  FakeResizeObserver.made = [];
  FakeEventSource.made = [];
  vi.unstubAllGlobals();
  // A request without a fake ends up here too: MSW logs it. Restore first, so that one failure stays one.
  const logged = [...consoleError.mock.calls];
  vi.restoreAllMocks();
  vi.useRealTimers();
  expect(logged).toEqual([]);
});

afterAll(() => {
  server.close();
});
