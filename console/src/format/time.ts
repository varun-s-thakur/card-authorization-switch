/** `2026-12-30 14:02:31.120 UTC`, without the milliseconds if asked, or null if the text is no time. */
export function formatUtc(time: string, toSeconds = false): string | null {
  const date = new Date(time);
  if (Number.isNaN(date.getTime())) {
    return null;
  }
  const iso = date.toISOString();
  return `${iso.slice(0, 10)} ${iso.slice(11, toSeconds ? 19 : 23)} UTC`;
}

/** `14:02:31`, in UTC. */
export function formatClock(date: Date): string {
  return date.toISOString().slice(11, 19);
}

/** `12s`, `2m 10s`, `3h 5m` or `2d 4h`: the two largest units, rounded down. */
export function formatDuration(milliseconds: number): string {
  const seconds = Math.floor(Math.max(0, milliseconds) / 1000);
  const minutes = Math.floor(seconds / 60);
  const hours = Math.floor(minutes / 60);
  const days = Math.floor(hours / 24);
  if (days > 0) {
    return `${days}d ${hours % 24}h`;
  }
  if (hours > 0) {
    return `${hours}h ${minutes % 60}m`;
  }
  if (minutes > 0) {
    return `${minutes}m ${seconds % 60}s`;
  }
  return `${seconds}s`;
}

/** The time since the step before: `+10.0 s` under a minute, else `+1m 45s`. */
export function formatGap(milliseconds: number): string {
  const tenths = Math.floor(Math.max(0, milliseconds) / 100);
  return tenths < 600 ? `+${(tenths / 10).toFixed(1)} s` : `+${formatDuration(milliseconds)}`;
}

/** Milliseconds from one time to another, or null if either is no time. */
export function millisecondsBetween(from: string, to: string): number | null {
  const between = Date.parse(to) - Date.parse(from);
  return Number.isNaN(between) ? null : between;
}
