import { act, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { delay, http, HttpResponse } from "msw";
import { describe, expect, it, vi } from "vitest";
import type { Schemas } from "../api/client";
import { expectNoAxeViolations } from "../test/axe";
import { advices, issuers } from "../test/fixtures";
import { open } from "../test/open";
import { server } from "../test/server";

const [pending, dead] = advices as [Schemas["AdviceRow"], Schemas["AdviceRow"]];

/** The query strings that reached the API, each answered with the rows of its state. */
function listen(next: (params: URLSearchParams) => string | null = () => null) {
  const asked: Record<string, string>[] = [];
  server.use(
    http.get("*/api/saf", ({ request }) => {
      const params = new URL(request.url).searchParams;
      asked.push(Object.fromEntries(params));
      const items = params.get("state") === "DEAD_LETTER" ? [dead] : [pending];
      return HttpResponse.json({ items, next: next(params) });
    }),
  );
  return asked;
}

function answerIssuers(...items: Partial<Schemas["Issuer"]>[]) {
  const [first] = issuers.items as [Schemas["Issuer"]];
  server.use(
    http.get("*/api/issuers", () =>
      HttpResponse.json({ ...issuers, items: items.map((item, i) => ({ ...first, id: `ISSUER_${i}`, ...item })) }),
    ),
  );
}

const table = (name = "Pending advices, oldest first") => screen.findByRole("table", { name });
const cells = (row: HTMLElement) => within(row).getAllByRole("cell");
const total = async (name: string) => (await screen.findByText(name, { selector: "dt" })).nextElementSibling;
const later = (seconds: number) => act(() => vi.advanceTimersByTimeAsync(seconds * 1000));

describe("the store-and-forward screen", () => {
  it("lists the pending advices with a link to each transaction", async () => {
    const asked = listen();
    open("/saf");
    await screen.findByText(/A next attempt that has passed is due/);

    const [, row] = within(await table()).getAllByRole("row") as [HTMLElement, HTMLElement];

    expect(cells(row).map((cell) => cell.textContent)).toEqual([
      "#6",
      "ISSUER_B",
      "0421",
      "3",
      "0",
      "2026-12-30 14:05:10.000 UTC",
      "timeout",
    ]);
    expect(within(row).getByRole("link", { name: "#6" }).getAttribute("href")).toBe("/transactions/6");
    expect(screen.getByRole("link", { name: "Pending" }).getAttribute("aria-current")).toBe("page");
    expect(asked).toEqual([{ state: "PENDING" }]);
    await expectNoAxeViolations();
  });

  it("keeps the tab in the address, and copies exactly the command of a dead letter", async () => {
    const asked = listen();
    const user = userEvent.setup();
    const { router } = open("/saf");
    await table();

    await user.click(screen.getByRole("link", { name: "Dead letters" }));
    const rows = within(await table("Dead letters, oldest first"));

    expect(router.state.location.search).toBe("?tab=dead");
    expect(asked.at(-1)).toEqual({ state: "DEAD_LETTER" });
    rows.getByRole("cell", { name: "96" });
    rows.getByText("switch requeue 5");
    screen.getByText(/the console does not run it/);
    await user.click(rows.getByRole("button", { name: "Copy the requeue command for transaction 5" }));
    expect(await navigator.clipboard.readText()).toBe("switch requeue 5");
    await expectNoAxeViolations();
  });

  it.each([
    ["/saf", "No advice is waiting"],
    ["/saf?tab=dead", "No dead letters"],
  ])("says at %s that there is nothing", async (path, title) => {
    server.use(http.get("*/api/saf", () => HttpResponse.json({ items: [], next: null })));

    open(path);

    await screen.findByText(title);
    await expectNoAxeViolations();
  });

  it("says that it is loading", async () => {
    server.use(http.get("*/api/saf", () => delay("infinite")));

    open("/saf");

    await screen.findByText("Loading the advices…");
    await expectNoAxeViolations();
  });

  it("shows an error with a way to try again", async () => {
    server.use(http.get("*/api/saf", () => HttpResponse.error(), { once: false }));
    const user = userEvent.setup();
    open("/saf");
    await screen.findByRole("alert");
    await expectNoAxeViolations();

    listen();
    await user.click(screen.getByRole("button", { name: "Try again" }));

    await table();
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("goes on through more than a page, and back to the oldest", async () => {
    const asked = listen((params) => (params.has("cursor") ? null : "page2"));
    const user = userEvent.setup();
    const { router } = open("/saf?tab=dead");

    await user.click(await screen.findByRole("link", { name: "Newer ›" }));
    await table("Dead letters, oldest first");

    expect(router.state.location.search).toBe("?tab=dead&cursor=page2");
    expect(asked.at(-1)).toEqual({ state: "DEAD_LETTER", cursor: "page2" });
    expect(screen.queryByRole("link", { name: "Newer ›" })).toBeNull();
    await expectNoAxeViolations();

    await user.click(screen.getByRole("link", { name: "‹ Oldest" }));
    expect(router.state.location.search).toBe("?tab=dead");
  });

  it("does not ask with a cursor that no page gave", async () => {
    const asked = listen();

    open("/saf?cursor=%21");

    await screen.findByText("This page does not exist. Go to the oldest.");
    expect(asked).toEqual([]);
    await expectNoAxeViolations();
  });

  it("adds the figures of the issuers up", async () => {
    answerIssuers(
      { pendingAdvices: 37, oldestPendingSeconds: 130, deadLetters: 1 },
      { pendingAdvices: 2, oldestPendingSeconds: 5, deadLetters: 2 },
    );

    open("/saf");

    expect((await total("Waiting"))?.textContent).toBe("39");
    expect((await total("Oldest"))?.textContent).toBe("2m 10s");
    expect((await total("Dead letters"))?.textContent).toBe("3");
  });

  it("shows a dash for a sum that one issuer is missing from", async () => {
    answerIssuers({ pendingAdvices: 37, deadLetters: 1 }, { pendingAdvices: null, oldestPendingSeconds: null });

    open("/saf");

    expect((await total("Waiting"))?.textContent).toBe("–not known");
    expect((await total("Oldest"))?.textContent).toBe("–not known");
    expect((await total("Dead letters"))?.textContent).toBe("2");
    await expectNoAxeViolations();
  });

  it("says that there is no oldest when nothing waits", async () => {
    answerIssuers({ pendingAdvices: 0, oldestPendingSeconds: 0 });

    open("/saf");

    expect((await total("Oldest"))?.textContent).toBe("none");
  });

  it("says that the totals are loading, apart from the table", async () => {
    server.use(http.get("*/api/issuers", () => delay("infinite")));
    open("/saf");

    await table();
    screen.getByText("Loading the totals…");
    await expectNoAxeViolations();
  });

  it("shows an error for the totals alone, and tries again", async () => {
    server.use(http.get("*/api/issuers", () => HttpResponse.error()));
    const user = userEvent.setup();
    open("/saf");
    await screen.findByRole("alert");
    await table();
    await expectNoAxeViolations();

    answerIssuers({ pendingAdvices: 4 });
    await user.click(screen.getByRole("button", { name: "Try again" }));

    await expect.poll(async () => (await total("Waiting"))?.textContent).toBe("4");
  });

  it("keeps the rows and the totals when the next read fails, and says from when they are", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true, now: new Date("2026-12-30T14:02:31Z") });
    open("/saf");
    await table();
    await total("Waiting");

    server.use(
      http.get("*/api/saf", () => HttpResponse.error()),
      http.get("*/api/issuers", () => HttpResponse.error()),
    );
    await later(11);

    expect(await screen.findAllByText("Shown as it was read at 14:02:31 UTC.")).toHaveLength(2);
    await table();
    expect((await total("Waiting"))?.textContent).toBe("37");
  });

  it("keeps the error of a first read while it tries again", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    server.use(http.get("*/api/saf", () => HttpResponse.error()));
    open("/saf");
    const button = await screen.findByRole("button", { name: "Try again" });

    server.use(http.get("*/api/saf", () => delay("infinite")));
    await later(11);

    expect(screen.getByRole("button", { name: "Try again" })).toBe(button);
    expect(screen.queryByText("Loading the advices…")).toBeNull();
  });

  it("reads again every 10 s, but not while the tab is hidden", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const asked = listen();
    open("/saf");
    await table();

    await later(11);
    expect(asked).toHaveLength(2);

    vi.spyOn(document, "visibilityState", "get").mockReturnValue("hidden");
    await later(30);
    expect(asked).toHaveLength(2);
  });
});
