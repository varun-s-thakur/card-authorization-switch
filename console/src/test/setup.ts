import { cleanup } from "@testing-library/react";
import { afterAll, afterEach, beforeAll, beforeEach, expect, vi, type MockInstance } from "vitest";
import { server } from "./server";

let consoleError: MockInstance<typeof console.error>;

beforeAll(() => {
  server.listen({ onUnhandledFrame: "error" });
});

beforeEach(() => {
  consoleError = vi.spyOn(console, "error");
});

afterEach(() => {
  cleanup();
  server.resetHandlers();
  // A request without a fake ends up here too: MSW logs it. Restore first, so that one failure stays one.
  const logged = [...consoleError.mock.calls];
  vi.restoreAllMocks();
  vi.useRealTimers();
  expect(logged).toEqual([]);
});

afterAll(() => {
  server.close();
});
