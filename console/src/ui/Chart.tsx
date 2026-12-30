import { useEffect, useRef, useState } from "react";
import uPlot from "uplot";
import "uplot/dist/uPlot.min.css";
import type { Schemas } from "../api/client";
import { formatClock } from "../format/time";
import styles from "./Chart.module.css";

/** The most points a chart holds: 15 minutes at one every 5 s (docs/design.md section 45). */
export const MOST_POINTS = 181;

/** A second line is dashed and in the second colour, so that it is told apart without the colour too. */
export type Line = { name: string; points: readonly Schemas["Point"][]; second?: boolean };

type Props = {
  /** What is drawn and over which time: "p99 of ISSUER_B, last 15 minutes". */
  title: string;
  lines: readonly Line[];
  format: (value: number) => string;
  height: number;
  /** With the time and the values written beside the lines. A small chart goes without. */
  axes?: boolean;
};

/**
 * Lines over time on a canvas, made once and then given new data. A canvas says nothing to a screen reader, so a
 * sentence below it does. A null is a gap in the line.
 */
export function Chart({ title, lines, format, height, axes = false }: Props) {
  const box = useRef<HTMLDivElement>(null);
  const chart = useRef<uPlot | null>(null);
  const [pointed, setPointed] = useState<number | null>(null);
  // What the canvas is made from: a change of the values alone does not make it again.
  const styleOfLines = lines.map((line) => (line.second === true ? "second" : "first")).join(" ");
  const { times, values } = aligned(lines);

  useEffect(() => {
    const target = box.current;
    if (target === null) {
      return;
    }
    // Read at each draw, so that a change to the dark theme is picked up.
    const colour = (name: string) => () => getComputedStyle(target).getPropertyValue(name);
    const axis = {
      show: axes,
      stroke: colour("--colour-muted"),
      grid: { stroke: colour("--colour-border"), width: 1 },
      ticks: { stroke: colour("--colour-border"), width: 1 },
    };
    const plot = new uPlot(
      {
        width: target.clientWidth || 200,
        height,
        legend: { show: false },
        cursor: { y: false, drag: { x: false, y: false } },
        // Our own labels of time: uPlot would write them in the browser's zone.
        axes: [
          { ...axis, values: (_, splits) => splits.map((at) => formatClock(new Date(at * 1000)).slice(0, 5)) },
          axis,
        ],
        // From 0, so that the height of the line says how large the value is.
        scales: { y: { range: (_, __, max) => [0, max > 0 ? max * 1.1 : 1] } },
        series: [
          {},
          ...styleOfLines
            .split(" ")
            .map((style) =>
              style === "second"
                ? { width: 2, stroke: colour("--colour-series-2"), dash: [6, 4] }
                : { width: 2, stroke: colour("--colour-series-1") },
            ),
        ],
        hooks: {
          setCursor: [
            (u) => {
              setPointed(u.cursor.idx ?? null);
            },
          ],
        },
      },
      undefined,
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
  }, [height, axes, styleOfLines]);

  // After the effect above, also when both run again.
  useEffect(() => {
    const data = aligned(lines);
    chart.current?.setData([data.times.map((at) => at / 1000), ...data.values]);
  }, [lines, height, axes, styleOfLines]);

  const under = pointed === null ? undefined : times[pointed];

  return (
    <figure className={styles.chart}>
      {lines.length > 1 && (
        <ul className={styles.legend} aria-hidden="true">
          {lines.map((line) => (
            <li key={line.name}>
              <span className={line.second === true ? styles.secondKey : styles.firstKey} /> {line.name}
            </li>
          ))}
        </ul>
      )}
      <div ref={box} aria-hidden="true" />
      <p className={styles.pointed} aria-hidden="true">
        {under !== undefined &&
          `${formatClock(new Date(under))} UTC: ${lines
            .map((line, i) => {
              const value = values[i]?.[pointed ?? 0] ?? null;
              const shown = value === null ? "–" : format(value);
              return lines.length > 1 ? `${line.name} ${shown}` : shown;
            })
            .join(", ")}`}
      </p>
      <figcaption>
        {lines.map((line) => (
          <span key={line.name}>
            {sentence(lines.length > 1 ? `${title}, ${line.name}` : title, line.points.slice(-MOST_POINTS), format)}
          </span>
        ))}
      </figcaption>
    </figure>
  );
}

/** One list of times for all lines, in milliseconds, and for each line its value at each of them. */
function aligned(lines: readonly Line[]) {
  const byTime = lines.map(
    (line) => new Map(line.points.slice(-MOST_POINTS).map((point) => [Date.parse(point.at), point.value])),
  );
  const times = [...new Set(byTime.flatMap((points) => [...points.keys()]))].sort((a, b) => a - b).slice(-MOST_POINTS);
  return { times, values: byTime.map((points) => times.map((at) => points.get(at) ?? null)) };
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
