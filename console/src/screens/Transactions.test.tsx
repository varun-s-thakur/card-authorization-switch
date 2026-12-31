import { act, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { delay, http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";
import { expectNoAxeViolations } from "../test/axe";
import { transactions } from "../test/fixtures";
import { open } from "../test/open";
import { server } from "../test/server";

/** The query strings that reached the API, each answered with these rows. */
function listen(items = [transactions.REVERSED], next: (params: URLSearchParams) => string | null = () => null) {
  const asked: Record<string, string>[] = [];
  server.use(
    http.get("*/api/transactions", ({ request }) => {
      const params = new URL(request.url).searchParams;
      asked.push(Object.fromEntries(params));
      return HttpResponse.json({ items, next: next(params) });
    }),
  );
  return asked;
}

const field = (name: string) => screen.getByLabelText<HTMLInputElement>(name);
const table = () => screen.findByRole("table", { name: "Transactions, newest first" });

const FILTERS = [
  ["rrn", "RRN", "636414000007", "636414000007"],
  ["stan", "STAN", "000007", "000007"],
  ["panLast4", "Card, last 4", "1234", "1234"],
  ["state", "State", "TIMED_OUT", "TIMED_OUT"],
  ["responseCode", "Response code", "68", "68"],
  ["from", "From (UTC)", "2026-12-30 14:00", "2026-12-30T14:00:00Z"],
  ["to", "To (UTC)", "2026-12-30 14:05:30", "2026-12-30T14:05:30Z"],
] as const;

describe("the transactions screen", () => {
  it("lists a row with its masked card, amount, state and code, and a link to its trail", async () => {
    open("/transactions");

    const cells = within(await table());
    expect(cells.getAllByRole("cell", { name: "990002******1234" })).toHaveLength(7);
    expect(cells.getAllByRole("cell", { name: "25.00 EUR" })).toHaveLength(7);
    expect(cells.getAllByRole("link")[0]?.getAttribute("href")).toBe("/transactions/1");
  });

  it.each(FILTERS)("sends %s from the address and shows it in its field", async (name, label, typed, sent) => {
    const asked = listen();

    open(`/transactions?${new URLSearchParams({ [name]: typed })}`);
    await table();

    expect(asked).toEqual([{ [name]: sent }]);
    expect(field(label).value).toBe(typed);
  });

  it("puts what was typed into the address with Enter, and drops the cursor", async () => {
    const asked = listen();
    const user = userEvent.setup();
    const { router } = open("/transactions?cursor=abc");
    await table();

    await user.type(field("STAN"), "000007");
    await user.selectOptions(field("State"), "REVERSED");
    await user.type(field("From (UTC)"), "2026-12-30 14:00{Enter}");
    await table();

    expect(Object.fromEntries(new URLSearchParams(router.state.location.search))).toEqual({
      stan: "000007",
      state: "REVERSED",
      from: "2026-12-30 14:00",
    });
    expect(asked.at(-1)).toEqual({ stan: "000007", state: "REVERSED", from: "2026-12-30T14:00:00Z" });
  });

  it("reads the same search again when the button is pressed", async () => {
    const asked = listen();
    const user = userEvent.setup();
    open("/transactions");
    await table();

    await user.click(screen.getByRole("button", { name: "Search" }));

    await expect.poll(() => asked.length).toBe(2);
  });

  it.each([
    ["rrn", "123", "An RRN has 12 characters."],
    ["stan", "7", "A STAN has 6 digits."],
    ["panLast4", "12", "Give the last 4 digits of the card."],
    ["state", "LOST", "No such state."],
    ["responseCode", "x", "A response code has 2 digits."],
    ["from", "2026-02-31 10:00", "Give a UTC time"],
    ["to", "yesterday", "Give a UTC time"],
  ])("does not search with a bad %s from the address", async (name, value, message) => {
    const asked = listen();

    open(`/transactions?${new URLSearchParams({ [name]: value })}`);

    await screen.findByText("Not searched");
    screen.getByText(new RegExp(message));
    expect(asked).toEqual([]);
    await expectNoAxeViolations();
  });

  it("does not search when “to” is not after “from”", async () => {
    const asked = listen();

    open("/transactions?from=2026-12-30+14:00&to=2026-12-30+14:00");

    await screen.findByText(/must be after/);
    expect(asked).toEqual([]);
  });

  it("does not search with a cursor that no page gave", async () => {
    const asked = listen();

    open("/transactions?cursor=%21");

    expect((await screen.findByRole("alert")).textContent).toContain("This page does not exist");
    expect(asked).toEqual([]);
    await expectNoAxeViolations();
  });

  it("does not send a bad value that was typed, and keeps the address", async () => {
    const asked = listen();
    const user = userEvent.setup();
    const { router } = open("/transactions");
    await table();

    await user.type(field("RRN"), "123{Enter}");

    expect(screen.getByRole("alert").textContent).toContain("An RRN has 12 characters");
    expect(field("RRN").getAttribute("aria-invalid")).toBe("true");
    expect(router.state.location.search).toBe("");
    expect(asked).toHaveLength(1);
  });

  it("takes 4 digits of a card and refuses a fifth", async () => {
    const user = userEvent.setup();
    const { router } = open("/transactions");

    await user.type(field("Card, last 4"), "12345");

    expect(field("Card, last 4").value).toBe("1234");
    screen.getByText(/Only the last 4 digits/);
    await user.keyboard("{Enter}");
    expect(router.state.location.search).toBe("?panLast4=1234");
  });

  it("takes nothing of a whole card number that is pasted", async () => {
    const user = userEvent.setup();
    open("/transactions");

    await user.click(field("Card, last 4"));
    await user.paste("9".repeat(16));

    expect(field("Card, last 4").value).toBe("");
  });

  it("removes a longer card value from the address, and does not send it", async () => {
    const asked = listen();

    const { router } = open(`/transactions?panLast4=${"9".repeat(16)}&stan=000007`);
    await table();

    expect(router.state.location.search).toBe("?stan=000007");
    expect(router.state.historyAction).toBe("REPLACE");
    expect(asked).toEqual([{ stan: "000007" }]);
  });

  it("removes a longer card value that comes second in the address", async () => {
    const { router } = open(`/transactions?panLast4=1234&panLast4=${"9".repeat(16)}`);
    await table();

    expect(router.state.location.search).toBe("?panLast4=1234");
  });

  it("lets letters that came with the address be deleted", async () => {
    const user = userEvent.setup();
    open("/transactions?panLast4=abcd");

    await user.type(field("Card, last 4"), "{Backspace}");

    expect(field("Card, last 4").value).toBe("abc");
  });

  it("goes to older rows and back to the newest, with the filters kept", async () => {
    const asked = listen([transactions.REVERSED], (params) => (params.has("cursor") ? null : "page2"));
    const user = userEvent.setup();
    const { router } = open("/transactions?state=REVERSED");

    await user.click(await screen.findByRole("link", { name: "Older ›" }));
    await table();
    expect(router.state.location.search).toBe("?state=REVERSED&cursor=page2");
    expect(asked.at(-1)).toEqual({ state: "REVERSED", cursor: "page2" });
    expect(screen.queryByRole("link", { name: "Older ›" })).toBeNull();

    await user.click(screen.getByRole("link", { name: "‹ Newest" }));
    expect(router.state.location.search).toBe("?state=REVERSED");
  });

  it("shows the search of the page before after the browser's Back, in the fields too", async () => {
    listen();
    const user = userEvent.setup();
    const { router } = open("/transactions?stan=000001");
    await user.clear(field("STAN"));
    await user.type(field("STAN"), "000002{Enter}");

    await act(() => router.navigate(-1));

    expect(field("STAN").value).toBe("000001");
  });

  it("says that it is loading", async () => {
    server.use(http.get("*/api/transactions", () => delay("infinite")));

    open("/transactions");

    expect((await screen.findByRole("status")).textContent).toBe("Loading transactions…");
    await expectNoAxeViolations();
  });

  it("says so when nothing matches", async () => {
    listen([]);

    open("/transactions");

    await screen.findByText("No transactions found");
    await expectNoAxeViolations();
  });

  it("shows a refused search with what is wrong", async () => {
    server.use(
      http.get("*/api/transactions", () =>
        HttpResponse.json(
          { type: "about:blank", title: "Bad Request", status: 400, detail: "cursor" },
          { status: 400 },
        ),
      ),
    );

    open("/transactions");

    const alert = await screen.findByRole("alert");
    expect(alert.textContent).toContain("Bad Request (400)");
    expect(alert.textContent).toContain("cursor");
  });

  it("shows a 503 after its retries, and the rows when tried again", async () => {
    let up = false;
    let asked = 0;
    server.use(
      http.get("*/api/transactions", () => {
        asked += 1;
        return up
          ? HttpResponse.json({ items: [transactions.APPROVED], next: null })
          : HttpResponse.json({ type: "about:blank", title: "Service Unavailable", status: 503 }, { status: 503 });
      }),
    );
    const user = userEvent.setup();
    open("/transactions");
    expect((await screen.findByRole("alert")).textContent).toContain("Service Unavailable (503)");
    expect(asked).toBe(3);
    await expectNoAxeViolations();

    up = true;
    await user.click(screen.getByRole("button", { name: "Try again" }));

    await table();
  });

  it("keeps the rows when reading them again fails, and says when they are from", async () => {
    let up = true;
    server.use(
      http.get("*/api/transactions", () =>
        up
          ? HttpResponse.json({ items: [transactions.APPROVED], next: null })
          : HttpResponse.json({ type: "about:blank", title: "Service Unavailable", status: 503 }, { status: 503 }),
      ),
    );
    const user = userEvent.setup();
    open("/transactions");
    await table();

    up = false;
    await user.click(screen.getByRole("button", { name: "Search" }));

    expect((await screen.findByRole("alert")).textContent).toContain("Service Unavailable (503)");
    screen.getByText(/Shown as it was read at \d\d:\d\d:\d\d UTC/);
    await table();
    await expectNoAxeViolations();

    up = true;
    await user.click(screen.getByRole("button", { name: "Try again" }));
    await expect.poll(() => screen.queryByRole("alert")).toBeNull();
  });

  it("passes axe with rows", async () => {
    open("/transactions");
    await table();

    await expectNoAxeViolations();
  });
});
