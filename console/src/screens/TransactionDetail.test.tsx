import { act, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { delay, http, HttpResponse } from "msw";
import { describe, expect, it, vi } from "vitest";
import type { Schemas } from "../api/client";
import { expectNoAxeViolations } from "../test/axe";
import { detail, transactions } from "../test/fixtures";
import { open } from "../test/open";
import { server } from "../test/server";

/** Counts the reads of the transaction, each answered with what `answer` holds then. */
function listen(answer: { state: Schemas["TransactionState"] }) {
  const asked = { times: 0 };
  server.use(
    http.get("*/api/transactions/:id", () => {
      asked.times += 1;
      return HttpResponse.json({ ...detail, transaction: transactions[answer.state] });
    }),
  );
  return asked;
}

const trail = () => screen.findByRole("list", { name: "Trail" });
const seconds = (count: number) => act(() => vi.advanceTimersByTimeAsync(count * 1000));
const heading = (name: string) => screen.findByRole("heading", { name });

describe("the detail of a transaction", () => {
  it("shows the fields, the advice and the trail with the gap to the step before", async () => {
    open("/transactions/7");
    await heading("Trail");

    screen.getByText("636414000007");
    screen.getByText("990002******1234");
    screen.getByRole("heading", { name: "Reversal advice" });
    const steps = within(await trail()).getAllByRole("listitem");
    expect(steps.map((step) => step.textContent)).toEqual([
      "2026-12-30 14:01:07.120 UTC0100 received, forwarded to ISSUER_B",
      "2026-12-30 14:01:17.131 UTC+10.0 sNo answer from the issuer in time (timeout): decided 68, reversal advice queued",
    ]);
    await expectNoAxeViolations();
  });

  it("says that a long trail is cut", async () => {
    server.use(http.get("*/api/transactions/:id", () => HttpResponse.json({ ...detail, trailCut: true })));

    open("/transactions/7");

    await screen.findByText("The trail is cut here: only its first 2 events are shown.");
    await expectNoAxeViolations();
  });

  it.each([
    ["the RRN", "636414000007"],
    ["the id", "7"],
  ])("copies %s", async (what, text) => {
    const user = userEvent.setup();
    open("/transactions/7");

    await user.click(await screen.findByRole("button", { name: `Copy ${what}` }));

    expect(await navigator.clipboard.readText()).toBe(text);
  });

  it("leads back to the search that it was opened from", async () => {
    server.use(http.get("*/api/transactions", () => HttpResponse.json({ items: [transactions.REVERSED], next: null })));
    const user = userEvent.setup();
    const { router } = open("/transactions?state=REVERSED");
    const rows = await screen.findByRole("table");
    await user.click(within(rows).getByRole("link", { name: "2026-12-30 14:01:07.120 UTC" }));
    await heading("Trail");

    await user.click(screen.getByRole("link", { name: "‹ Transactions" }));

    expect(router.state.location.search).toBe("?state=REVERSED");
  });

  it.each(["FORWARDED", "TIMED_OUT", "REVERSING"] as const)("reads a %s one again every 5 s", async (state) => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const asked = listen({ state });
    open("/transactions/7");
    await heading("Trail");

    await seconds(5);

    await expect.poll(() => asked.times).toBe(2);
  });

  it.each(["REFUSED", "APPROVED", "DECLINED", "REVERSED"] as const)("reads a %s one only once", async (state) => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const asked = listen({ state });
    open("/transactions/7");
    await heading("Trail");

    await seconds(30);

    expect(asked.times).toBe(1);
  });

  it("stops reading once it is final", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const answer: { state: Schemas["TransactionState"] } = { state: "REVERSING" };
    const asked = listen(answer);
    open("/transactions/7");
    await heading("Trail");

    answer.state = "REVERSED";
    await seconds(5);
    await screen.findByText("REVERSED");
    await seconds(30);

    expect(asked.times).toBe(2);
  });

  it("does not read while the tab is hidden", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const asked = listen({ state: "TIMED_OUT" });
    open("/transactions/7");
    await heading("Trail");

    vi.spyOn(document, "visibilityState", "get").mockReturnValue("hidden");
    await seconds(30);

    expect(asked.times).toBe(1);
  });

  it("keeps what it read when the next read fails, and says from when it is", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true, now: new Date("2026-12-30T14:02:31Z") });
    listen({ state: "REVERSING" });
    open("/transactions/7");
    await heading("Trail");

    server.use(http.get("*/api/transactions/:id", () => HttpResponse.error()));
    await seconds(8);

    await screen.findByRole("alert");
    screen.getByText("Shown as it was read at 14:02:31 UTC.");
    screen.getByRole("heading", { name: "Trail" });
    vi.useRealTimers();
    await expectNoAxeViolations();
  });

  it("says that it is loading", async () => {
    server.use(http.get("*/api/transactions/:id", () => delay("infinite")));

    open("/transactions/7");

    expect((await screen.findByRole("status")).textContent).toBe("Loading the transaction…");
    await expectNoAxeViolations();
  });

  it.each([
    [400, "Bad Request"],
    [404, "Not Found"],
    [503, "Service Unavailable"],
  ])("shows a %i with a way to try again", async (status, title) => {
    server.use(
      http.get("*/api/transactions/:id", () => HttpResponse.json({ type: "about:blank", title, status }, { status })),
    );
    const user = userEvent.setup();
    open("/transactions/7");
    expect((await screen.findByRole("alert")).textContent).toContain(`${title} (${status})`);
    await expectNoAxeViolations();

    server.use(http.get("*/api/transactions/:id", () => HttpResponse.json(detail)));
    await user.click(screen.getByRole("button", { name: "Try again" }));

    await heading("Trail");
  });
});
