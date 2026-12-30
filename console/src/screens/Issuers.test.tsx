import { act, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { delay, http, HttpResponse } from "msw";
import { describe, expect, it, vi } from "vitest";
import type { Schemas } from "../api/client";
import { expectNoAxeViolations } from "../test/axe";
import { issuers } from "../test/fixtures";
import { open } from "../test/open";
import { server } from "../test/server";
import { FakePlot } from "../test/uplot";

const [down] = issuers.items as [Schemas["Issuer"]];

function answer(change: Partial<Schemas["Issuer"]> = {}) {
  const asked = { times: 0 };
  server.use(
    http.get("*/api/issuers", () => {
      asked.times++;
      return HttpResponse.json({ ...issuers, items: [{ ...down, ...change }] });
    }),
  );
  return asked;
}

const card = async (id = "ISSUER_B") => within(await screen.findByRole("article", { name: id }));
const figure = (inCard: Awaited<ReturnType<typeof card>>, name: string) =>
  inCard.getByText(name, { selector: "dt" }).nextElementSibling?.textContent;
const outages = (inCard: Awaited<ReturnType<typeof card>>) =>
  inCard.getAllByRole("listitem").map((item) => item.textContent);
const later = (seconds: number) => act(() => vi.advanceTimersByTimeAsync(seconds * 1000));

describe("the issuers screen", () => {
  it("shows a down issuer with since when, its figures and the outage that goes on", async () => {
    open("/issuers");
    const b = await card();

    b.getByText("down");
    b.getByText("2026-12-30 14:01:12 UTC", { selector: "p time" });
    expect(figure(b, "Last heard")).toBe("48s ago");
    expect(figure(b, "In flight")).toBe("0");
    expect(figure(b, "p99")).toBe("–not known");
    expect(figure(b, "Timeouts, 5 min")).toBe("2.1 %");
    expect(figure(b, "Advices waiting")).toBe("37");
    expect(figure(b, "Dead letters")).toBe("1");
    b.getByText("p99 of ISSUER_B, last 15 minutes: nothing measured.");
    // From `since` to the `at` of the answer, not to the browser's clock.
    expect(outages(b)).toEqual(["2026-12-30 14:01:12 UTC → now (1m 19s)"]);
    expect(b.getByRole("link", { name: "37 advices waiting at ISSUER_B" }).getAttribute("href")).toBe("/saf");
    expect(b.getByRole("link", { name: "1 dead letters at ISSUER_B" }).getAttribute("href")).toBe("/saf?tab=dead");
    await expectNoAxeViolations();
  });

  it("gives the length of an outage that ended, and says that an older one is at least so long", async () => {
    answer({
      status: "UP",
      outages: [
        { from: "2026-12-30T09:10:02.000Z", to: "2026-12-30T09:11:40.000Z", startedEarlier: false },
        { from: "2026-12-29T14:02:30.000Z", to: "2026-12-29T14:12:30.000Z", startedEarlier: true },
      ],
    });
    open("/issuers");

    expect(outages(await card())).toEqual([
      "2026-12-30 09:10:02 UTC → 2026-12-30 09:11:40 UTC (1m 38s)",
      "before 2026-12-29 14:02:30 UTC → 2026-12-29 14:12:30 UTC (at least 10m 0s)",
    ]);
    await expectNoAxeViolations();
  });

  it("says that more than 100 outages were cut", async () => {
    const many = Array.from({ length: 100 }, (_, i) => {
      const minute = String(i % 60).padStart(2, "0");
      const hour = String(12 - Math.floor(i / 60)).padStart(2, "0");
      return {
        from: `2026-12-30T${hour}:${minute}:00.000Z`,
        to: `2026-12-30T${hour}:${minute}:15.000Z`,
        startedEarlier: false,
      };
    });
    answer({ outages: many, outagesCut: true });
    open("/issuers");

    const b = await card();

    expect(b.getAllByRole("listitem")).toHaveLength(100);
    b.getByText("There were more: only the newest 100 are shown.");
    await expectNoAxeViolations();
  });

  it("tells no outage from outages that cannot be read", async () => {
    answer({ outages: [] });
    open("/issuers");
    (await card()).getByText("No outage.");
    screen.getByText(/can be shown up to half a minute late/);
    await expectNoAxeViolations();
  });

  it("shows unknown with the reason, and dashes for what is not known", async () => {
    answer({
      status: "UNKNOWN",
      since: null,
      lastHeardAt: null,
      inFlight: null,
      timeoutPercent: null,
      pendingAdvices: null,
      deadLetters: null,
      oldestPendingSeconds: null,
      p99History: [],
      outages: null,
    });
    open("/issuers");

    const b = await card();

    b.getByText("unknown");
    b.getByText(/Nothing is known: the metrics can’t be read/);
    for (const name of ["Last heard", "In flight", "p99", "Timeouts, 5 min", "Advices waiting", "Dead letters"]) {
      expect(figure(b, name)).toBe("–not known");
    }
    b.getByText("The outages can’t be read now.");
    b.getByText("p99 of ISSUER_B, last 15 minutes: not known.");
    expect(b.queryByText("No outage.")).toBeNull();
    await expectNoAxeViolations();
  });

  it("says that there are no issuers", async () => {
    server.use(http.get("*/api/issuers", () => HttpResponse.json({ ...issuers, items: [] })));
    open("/issuers");

    await screen.findByText("No issuers");
    await expectNoAxeViolations();
  });

  it("says that it is loading", async () => {
    server.use(http.get("*/api/issuers", () => delay("infinite")));
    open("/issuers");

    await screen.findByText("Loading the issuers…");
    await expectNoAxeViolations();
  });

  it("shows a 503 with a way to try again", async () => {
    const problem = { type: "about:blank", title: "Service Unavailable", status: 503 };
    server.use(http.get("*/api/issuers", () => HttpResponse.json(problem, { status: 503 })));
    const user = userEvent.setup();
    open("/issuers");
    await screen.findByRole("alert");
    await expectNoAxeViolations();

    answer();
    await user.click(screen.getByRole("button", { name: "Try again" }));

    await card();
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("keeps what it read when the next read fails, and says from when it is", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true, now: new Date("2026-12-30T14:02:31Z") });
    open("/issuers");
    await card();

    server.use(http.get("*/api/issuers", () => HttpResponse.error()));
    await later(11);

    await screen.findByRole("alert");
    screen.getByText("Shown as it was read at 14:02:31 UTC.");
    screen.getByRole("article", { name: "ISSUER_B" });
    vi.useRealTimers();
    await expectNoAxeViolations();
  });

  it("keeps the error of a first read while it tries again, until a read succeeds", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    server.use(http.get("*/api/issuers", () => HttpResponse.error()));
    open("/issuers");
    const button = await screen.findByRole("button", { name: "Try again" });

    server.use(http.get("*/api/issuers", () => delay("infinite")));
    await later(11);

    expect(screen.getByRole("button", { name: "Try again" })).toBe(button);
    expect(screen.queryByText("Loading the issuers…")).toBeNull();
  });

  it("reads again every 10 s and keeps the chart, but not while the tab is hidden", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const asked = answer();
    open("/issuers");
    await card();
    const made = FakePlot.made.length;

    await later(11);
    expect(asked.times).toBe(2);
    expect(FakePlot.made).toHaveLength(made);

    vi.spyOn(document, "visibilityState", "get").mockReturnValue("hidden");
    await later(30);
    expect(asked.times).toBe(2);
  });
});
