import { act, render, screen } from "@testing-library/react";
import { StrictMode } from "react";
import { describe, expect, it } from "vitest";
import type { Schemas } from "../api/client";
import { FakePlot, FakeResizeObserver } from "../test/uplot";
import { Chart, MOST_POINTS } from "./Chart";

const point = (second: number, value: number | null): Schemas["Point"] => ({
  at: new Date(Date.UTC(2026, 11, 30, 14, 0, second)).toISOString(),
  value,
});

const chart = (points: Schemas["Point"][]) => (
  <StrictMode>
    <Chart title="p99, last 15 minutes" points={points} format={(value) => `${value} ms`} height={48} />
  </StrictMode>
);

const living = () => FakePlot.made.filter((plot) => !plot.destroyed);
const theOne = () => {
  const [plot] = living() as [FakePlot];
  return plot;
};

describe("the chart", () => {
  it("is destroyed as often as it is made, also under strict mode", () => {
    const view = render(chart([point(0, 8)]));
    expect(FakePlot.made).toHaveLength(2);
    expect(living()).toHaveLength(1);
    expect(theOne().data).toEqual([[1798639200], [8]]);

    view.unmount();

    expect(living()).toEqual([]);
    expect(FakeResizeObserver.made.filter((observer) => observer.observing)).toEqual([]);
  });

  it("takes new data without making a new chart, with a gap for null", () => {
    const view = render(chart([point(0, 8)]));
    const plot = theOne();

    view.rerender(chart([point(0, 8), point(15, null), point(30, 12)]));

    expect(FakePlot.made).toHaveLength(2);
    expect(theOne()).toBe(plot);
    expect(plot.data).toEqual([
      [1798639200, 1798639215, 1798639230],
      [8, null, 12],
    ]);
  });

  it("holds no more points than it has room for", () => {
    render(chart(Array.from({ length: MOST_POINTS + 5 }, (_, i) => point(i, i))));

    const [times, values] = theOne().data as [number[], number[]];

    expect(times).toHaveLength(MOST_POINTS);
    expect(values[0]).toBe(5);
  });

  it("follows the width of its box", () => {
    render(chart([point(0, 8)]));
    const observer = FakeResizeObserver.made.find((each) => each.observing);

    act(() => observer?.resize(320));
    act(() => observer?.resize(0));

    expect(theOne().sizes).toEqual([{ width: 320, height: 48 }]);
  });

  it("shows the point under the pointer", () => {
    render(chart([point(0, 8), point(15, null)]));
    const pointAt = (idx: number | null) => {
      act(() => theOne().options.hooks.setCursor[0]?.({ cursor: { idx } }));
    };

    pointAt(0);
    screen.getByText("14:00:00 UTC: 8 ms");
    pointAt(1);
    screen.getByText("14:00:15 UTC: –");
    pointAt(null);
    expect(screen.queryByText(/14:00:/)).toBeNull();
  });

  it.each([
    [[point(0, 12), point(15, 40), point(30, 8)], "now 8 ms, lowest 8 ms, highest 40 ms."],
    // An old value is never "now".
    [[point(0, 12), point(15, null)], "now not known, lowest 12 ms, highest 12 ms."],
    [[point(0, null)], "nothing measured."],
    [[], "not known."],
  ])("says in a sentence what it shows", (points, words) => {
    render(chart(points));

    screen.getByText(`p99, last 15 minutes: ${words}`);
  });
});
