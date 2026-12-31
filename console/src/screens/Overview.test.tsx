import { act, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { Schemas } from "../api/client";
import { expectNoAxeViolations } from "../test/axe";
import { FakeEventSource } from "../test/eventSource";
import { history, points, snapshot } from "../test/fixtures";
import { open } from "../test/open";
import { FakePlot } from "../test/uplot";
import { MOST_POINTS } from "../ui/Chart";

/** The stream that is open now: there is never more than one. */
function stream(): FakeEventSource {
  const living = FakeEventSource.made.filter((source) => source.readyState !== FakeEventSource.CLOSED);
  expect(living).toHaveLength(1);
  return living[0] as FakeEventSource;
}

const living = () => FakeEventSource.made.filter((source) => source.readyState !== FakeEventSource.CLOSED);

const after = (milliseconds: number) => {
  act(() => {
    vi.advanceTimersByTime(milliseconds);
  });
};

const send = (change: Partial<Schemas["Snapshot"]> = {}) => {
  act(() => {
    stream().send("snapshot", { ...snapshot, ...change });
  });
};

const connect = (change: Partial<Schemas["Snapshot"]> = {}) => {
  act(() => {
    stream().send("history", history);
  });
  send(change);
};

/** A snapshot this many steps of 5 s after the fixture's. */
const later = (steps: number) => new Date(Date.parse(snapshot.at) + steps * 5000).toISOString();

const badge = () => screen.getByRole("status", { name: "Live figures" }).textContent;

const tile = (name: string) => {
  const term = screen.getByText(name, { selector: "dt" });
  return term.parentElement?.textContent.slice(name.length);
};

const show = (visibility: "visible" | "hidden") => {
  vi.spyOn(document, "visibilityState", "get").mockReturnValue(visibility);
  act(() => {
    document.dispatchEvent(new Event("visibilitychange"));
  });
};

/** The data of the chart of TPS that is there now. */
const tps = () => {
  const plot = FakePlot.made.filter((each) => !each.destroyed)[0] as FakePlot;
  return plot.data as [number[], (number | null)[]];
};

beforeEach(() => {
  vi.useFakeTimers({ now: new Date("2026-12-30T14:02:32Z") });
});

describe("the Overview", () => {
  it("opens one stream and loads until the first figures", async () => {
    open("/");

    screen.getByText("Loading the live figures…");
    expect(badge()).toContain("no data");
    expect(stream().url).toBe("/api/stream");
    vi.useRealTimers();
    await expectNoAxeViolations();
  });

  it("shows the figures, each with its word, and the issuers", async () => {
    open("/");

    connect();

    expect(badge()).toContain("live");
    expect(tile("TPS")).toBe("412");
    expect(tile("p99")).toContain("18 ms");
    expect(tile("p99")).toContain("ok");
    expect(tile("In flight")).toContain("23");
    expect(tile("Timeouts/min")).toContain("0");
    expect(tile("Advices waiting")).toContain("37");
    expect(tile("Advices waiting")).toContain("warning");
    expect(tile("Dead letters")).toContain("ok");
    const issuers = within(screen.getByRole("region", { name: "Issuers" })).getAllByRole("listitem");
    expect(issuers[0]?.textContent).toContain("up");
    expect(issuers[0]?.textContent).toContain("p99 12 ms, advices waiting 0");
    expect(issuers[1]?.textContent).toContain("down since 14:01:12 UTC");
    screen.getByText("TPS, last 15 minutes: now 412, lowest 400, highest 412.");
    screen.getByText("Time in the switch, last 15 minutes, p99: now 18 ms, lowest 18 ms, highest 20 ms.");
    vi.useRealTimers();
    await expectNoAxeViolations();
  });

  it("says that there are no issuers when the database named none", async () => {
    open("/");

    connect({ issuers: [] });

    screen.getByText("No issuers");
    vi.useRealTimers();
    await expectNoAxeViolations();
  });

  it("shows a dash for a figure that is not known, never a 0", () => {
    open("/");

    connect({
      tps: null,
      p99Ms: null,
      inFlight: null,
      timeoutsPerMinute: null,
      pendingAdvices: null,
      deadLetters: null,
    });

    for (const name of ["TPS", "p99", "In flight", "Timeouts/min", "Advices waiting", "Dead letters"]) {
      expect(tile(name)).toContain("–not known");
      expect(tile(name)).not.toContain("0");
    }
  });

  it.each([
    ["DOWN", "The switch is down"],
    ["UNKNOWN", "The metrics can’t be read"],
  ] as const)("says in words that the switch is %s", async (switchStatus, words) => {
    open("/");

    connect({ switchStatus });

    expect(screen.getByRole("alert").textContent).toContain(words);
    vi.useRealTimers();
    await expectNoAxeViolations();
  });

  it("turns grey after 12 s without a snapshot, says from when the figures are and connects again", async () => {
    open("/");
    connect();
    const first = stream();

    after(11_999);
    expect(screen.queryByRole("alert")).toBeNull();
    expect(badge()).toContain("live");
    after(1);

    expect(screen.getByRole("alert").textContent).toContain("Not live");
    expect(screen.getByRole("alert").textContent).toContain("The last are from 14:02:31 UTC.");
    expect(badge()).toContain("reconnecting");
    // A stream that says nothing is not waited for.
    expect(first.readyState).toBe(FakeEventSource.CLOSED);
    expect(stream()).not.toBe(first);
    // It stays grey, however often it connects.
    after(60_000);
    expect(screen.getByRole("alert").textContent).toContain("Not live");
    expect(badge()).toContain("reconnecting");
    vi.useRealTimers();
    await expectNoAxeViolations();
  });

  it("says that there are no figures when the first stream sends nothing for 12 s, and goes on when one does", async () => {
    open("/");

    after(11_999);
    screen.getByText("Loading the live figures…");
    after(1);

    expect(screen.getByRole("alert").textContent).toContain("can’t be read");
    expect(screen.queryByText("Loading the live figures…")).toBeNull();
    expect(badge()).toContain("reconnecting");
    vi.useRealTimers();
    await expectNoAxeViolations();
    connect();
    expect(screen.queryByRole("alert")).toBeNull();
    expect(badge()).toContain("live");
  });

  it("says that it reconnects when the connection is lost, and is live again with a new history", async () => {
    open("/");
    connect();

    act(() => {
      stream().lose();
    });
    expect(badge()).toContain("reconnecting");
    // The browser opens it again by itself: no second one.
    expect(FakeEventSource.made.filter((source) => source.readyState !== FakeEventSource.CLOSED)).toHaveLength(1);
    after(12_000);
    expect(screen.getByRole("alert").textContent).toContain("Not live");
    vi.useRealTimers();
    await expectNoAxeViolations();
    act(() => {
      stream().send("history", { ...history, tps: points(2, 300) });
    });
    send({ at: later(3) });

    expect(badge()).toContain("live");
    expect(screen.queryByRole("alert")).toBeNull();
    // The new history in place of the old points, so none twice.
    expect(tps()[1]).toEqual([300, 300, 412.4]);
  });

  it("tries again after a refusal, with a pause that doubles up to 60 s", () => {
    open("/");

    for (const pause of [5_000, 10_000, 20_000, 40_000, 60_000, 60_000]) {
      act(() => {
        stream().refuse();
      });
      expect(badge()).toContain("reconnecting");
      after(pause - 1);
      expect(living()).toHaveLength(0);
      after(1);
      expect(living()).toHaveLength(1);
    }
    // After a history the pause starts at 5 s again.
    connect();
    act(() => {
      stream().refuse();
    });
    after(5_000);
    expect(living()).toHaveLength(1);
  });

  it("offers to try again at once when nothing could be read", async () => {
    open("/");
    act(() => {
      stream().refuse();
    });
    screen.getByText("The live figures can’t be read. It is tried again by itself.", { exact: false });
    vi.useRealTimers();
    await expectNoAxeViolations();

    await userEvent.click(screen.getByRole("button", { name: "Try again" }));

    expect(living()).toHaveLength(1);
  });

  it("closes the stream while the tab is hidden, and opens it again", () => {
    open("/");
    connect();

    show("hidden");
    expect(living()).toHaveLength(0);
    after(60_000);
    expect(living()).toHaveLength(0);
    show("visible");

    expect(living()).toHaveLength(1);
    // What was there is old, and says so until something new comes.
    expect(badge()).toContain("no data");
    connect({ at: later(12) });
    expect(badge()).toContain("live");
  });

  it("stays live across a short hiding", () => {
    open("/");
    connect();

    show("hidden");
    after(3_000);
    show("visible");

    expect(badge()).toContain("live");
  });

  it("opens no stream on another screen, and closes it on the way there", async () => {
    const { router } = open("/issuers");
    expect(FakeEventSource.made).toHaveLength(0);
    expect(screen.queryByRole("status", { name: "Live figures" })).toBeNull();

    await act(() => router.navigate("/"));
    connect();
    await act(() => router.navigate("/issuers"));
    expect(living()).toHaveLength(0);

    // Nothing of before is shown as if it were new.
    await act(() => router.navigate("/"));
    screen.getByText("Loading the live figures…");
  });

  it("keeps no more than 181 points, and none twice", () => {
    open("/");
    act(() => {
      stream().send("history", { ...history, tps: points(MOST_POINTS + 9, 1) });
    });

    send();
    expect(tps()[0]).toHaveLength(MOST_POINTS);
    // Half a step later is the same moment, with the newer value.
    send({ at: new Date(Date.parse(snapshot.at) + 1000).toISOString(), tps: 2 });
    expect(tps()[0].at(-2)).toBe(Date.parse(points(1, 0)[0]?.at ?? "") / 1000);
    expect(tps()[1].slice(-2)).toEqual([1, 2]);
    // One from before the newest point adds nothing.
    send({ at: later(-10), tps: 3 });
    expect(tps()[1].at(-1)).toBe(2);
    // A step later is a point of its own.
    send({ at: later(2), tps: 4 });
    expect(tps()[1].slice(-2)).toEqual([2, 4]);
  });

  it("ignores what is not a snapshot", () => {
    open("/");
    connect();

    act(() => {
      stream().send("snapshot", "{");
      stream().send("snapshot", { at: later(1) });
    });

    expect(tile("TPS")).toBe("412");
    after(12_000);
    expect(badge()).toContain("reconnecting");
  });
});
