import type { Schemas } from "../api/client";
import { MOST_POINTS } from "../ui/Chart";
import { parseHistory, parseSnapshot } from "./parse";

// The one stream of the app (docs/design.md section 45). It is open while something shows it and the tab can be seen.

/** Without a snapshot for this long the figures are not live. */
export const STALE_AFTER_MS = 12_000;
// The browser opens a lost stream again by itself, but not one that was refused, such as with a 503.
const FIRST_PAUSE_MS = 5_000;
const LONGEST_PAUSE_MS = 60_000;
// Two points closer than half a step are the same moment.
const STEP_MS = 5_000;

export type LiveState = {
  /** The connection failed or says nothing, and is being opened again. */
  lost: boolean;
  /** The last one that came, however old: see `stale`. */
  snapshot: Schemas["Snapshot"] | null;
  /** The last 15 minutes, each list at most `MOST_POINTS` long. */
  history: Schemas["History"];
  /** No snapshot for `STALE_AFTER_MS`: what is shown is old. */
  stale: boolean;
};

const NOTHING: LiveState = { lost: false, snapshot: null, history: { tps: [], p50Ms: [], p99Ms: [] }, stale: false };

let state = NOTHING;
const listeners = new Set<() => void>();
let source: EventSource | null = null;
let pause = FIRST_PAUSE_MS;
let receivedAt: number | null = null;
// Turns the figures grey.
let greying: number | undefined;
// Opens a connection again that says nothing: a proxy can keep it open after the server has gone.
let silence: number | undefined;
let retry: number | undefined;

function set(change: Partial<LiveState>) {
  state = { ...state, ...change };
  for (const listener of listeners) {
    listener();
  }
}

function disconnect() {
  window.clearTimeout(silence);
  window.clearTimeout(retry);
  source?.close();
  source = null;
}

function connect() {
  disconnect();
  const stream = new EventSource("/api/stream");
  source = stream;
  stream.addEventListener("history", (event) => {
    const history = parseHistory(event.data);
    if (history !== null) {
      pause = FIRST_PAUSE_MS;
      // In place of what was there, so that there is no gap and no point twice.
      set({ lost: false, history: bounded(history) });
      listen();
    }
  });
  stream.addEventListener("snapshot", (event) => {
    const snapshot = parseSnapshot(event.data);
    if (snapshot !== null) {
      received(snapshot);
      listen();
    }
  });
  stream.addEventListener("error", () => {
    set({ lost: true });
    if (stream.readyState === EventSource.CLOSED) {
      disconnect();
      retry = window.setTimeout(connect, pause);
      pause = Math.min(pause * 2, LONGEST_PAUSE_MS);
    }
  });
  listen();
}

function listen() {
  window.clearTimeout(silence);
  silence = window.setTimeout(() => {
    connect();
    // Said, not only done: before the first snapshot nothing else would tell that there are no figures. Last, since a
    // listener may end the subscription, and a stream opened after that would stay.
    set({ lost: true });
  }, STALE_AFTER_MS);
}

function received(snapshot: Schemas["Snapshot"]) {
  receivedAt = Date.now();
  window.clearTimeout(greying);
  greying = window.setTimeout(() => {
    set({ stale: true });
  }, STALE_AFTER_MS);
  const { history } = state;
  set({
    lost: false,
    stale: false,
    snapshot,
    history: {
      tps: added(history.tps, snapshot.at, snapshot.tps),
      p50Ms: added(history.p50Ms, snapshot.at, snapshot.p50Ms),
      p99Ms: added(history.p99Ms, snapshot.at, snapshot.p99Ms),
    },
  });
}

function bounded(history: Schemas["History"]): Schemas["History"] {
  return {
    tps: history.tps.slice(-MOST_POINTS),
    p50Ms: history.p50Ms.slice(-MOST_POINTS),
    p99Ms: history.p99Ms.slice(-MOST_POINTS),
  };
}

/** The points with this one at their end. The history can reach a little past the snapshot that follows it. */
function added(points: Schemas["Point"][], at: string, value: number | null): Schemas["Point"][] {
  const last = points.at(-1);
  const since = last === undefined ? Infinity : Date.parse(at) - Date.parse(last.at);
  if (since < 0) {
    return points;
  }
  const kept = since < STEP_MS / 2 ? points.slice(0, -1) : points;
  return [...kept, { at, value }].slice(-MOST_POINTS);
}

/** Connects again now, without waiting for the pause to end. */
export function retryNow() {
  pause = FIRST_PAUSE_MS;
  connect();
}

function visibility() {
  if (document.visibilityState === "hidden") {
    disconnect();
    return;
  }
  // A timer in a hidden tab can be late: what is old now says so at once.
  if (receivedAt !== null && Date.now() - receivedAt >= STALE_AFTER_MS) {
    set({ stale: true });
  }
  retryNow();
}

export function subscribe(listener: () => void) {
  listeners.add(listener);
  if (listeners.size === 1) {
    document.addEventListener("visibilitychange", visibility);
    if (document.visibilityState !== "hidden") {
      retryNow();
    }
  }
  return () => {
    listeners.delete(listener);
    if (listeners.size === 0) {
      document.removeEventListener("visibilitychange", visibility);
      disconnect();
      window.clearTimeout(greying);
      // Nothing is kept: the next screen to open would show it as live.
      state = NOTHING;
      receivedAt = null;
    }
  };
}

export const current = () => state;
