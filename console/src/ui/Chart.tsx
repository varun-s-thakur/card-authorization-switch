import { useEffect, useRef, useState } from "react";
import uPlot from "uplot";
import "uplot/dist/uPlot.min.css";
import type { Schemas } from "../api/client";
import { formatClock } from "../format/time";
import styles from "./Chart.module.css";

/** The most points a chart holds: 15 minutes at one every 5 s (docs/design.md section 45). */
export const MOST_POINTS = 181;

type Props = {
  /** What is drawn and over which time: "p99 of ISSUER_B, last 15 minutes". */
  title: string;
  points: readonly Schemas["Point"][];
  format: (value: number) => string;
  height: number;
};

/**
 * A line over time on a canvas, made once and then given new data. A canvas says nothing to a screen reader, so a
 * sentence below it does. A null is a gap in the line.
 */
export function Chart({ title, points, format, height }: Props) {
  const box = useRef<HTMLDivElement>(null);
  const chart = useRef<uPlot | null>(null);
  const [pointed, setPointed] = useState<number | null>(null);
  const shown = points.slice(-MOST_POINTS);

  useEffect(() => {
    const target = box.current;
    if (target === null) {
      return;
    }
    const plot = new uPlot(
      {
        width: target.clientWidth || 200,
        height,
        legend: { show: false },
        cursor: { y: false, drag: { x: false, y: false } },
        axes: [{ show: false }, { show: false }],
        // From 0, so that the height of the line says how large the value is.
        scales: { y: { range: (_, __, max) => [0, max > 0 ? max * 1.1 : 1] } },
        // Read at each draw, so that a change to the dark theme is picked up.
        series: [{}, { width: 2, stroke: () => getComputedStyle(target).getPropertyValue("--colour-link") }],
        hooks: {
          setCursor: [
            (u) => {
              setPointed(u.cursor.idx ?? null);
            },
          ],
        },
      },
      [[], []],
      target,
    );
    chart.current = plot;
    const resized = new ResizeObserver(([entry]) => {
      const width = entry?.contentRect.width ?? 0;
      if (width > 0) {
        plot.setSize({ width, height });
      }
    });
    resized.observe(target);
    return () => {
      resized.disconnect();
      plot.destroy();
      chart.current = null;
    };
  }, [height]);

  // After the effect above, also when both run again.
  useEffect(() => {
    const latest = points.slice(-MOST_POINTS);
    chart.current?.setData([latest.map((point) => Date.parse(point.at) / 1000), latest.map((point) => point.value)]);
  }, [points, height]);

  const under = pointed === null ? undefined : shown[pointed];

  return (
    <figure className={styles.chart}>
      <div ref={box} aria-hidden="true" />
      <p className={styles.pointed} aria-hidden="true">
        {under !== undefined &&
          `${formatClock(new Date(under.at))} UTC: ${under.value === null ? "–" : format(under.value)}`}
      </p>
      <figcaption>{sentence(title, shown, format)}</figcaption>
    </figure>
  );
}

function sentence(title: string, points: readonly Schemas["Point"][], format: (value: number) => string): string {
  // No point at all: the history could not be read. That is not the same as a quiet time.
  if (points.length === 0) {
    return `${title}: not known.`;
  }
  const measured = points.flatMap((point) => (point.value === null ? [] : [point.value]));
  if (measured.length === 0) {
    return `${title}: nothing measured.`;
  }
  // The newest point and not the newest value: an old one is never "now".
  const last = points[points.length - 1]?.value ?? null;
  const now = last === null ? "not known" : format(last);
  return `${title}: now ${now}, lowest ${format(Math.min(...measured))}, highest ${format(Math.max(...measured))}.`;
}
