import type { Status } from "../ui/status";
import { StatusBadge } from "../ui/StatusBadge";
import type { LiveState } from "./store";
import { useLive } from "./useLive";

export function LiveBadge() {
  const state = useLive();
  return (
    <p role="status" aria-label="Live figures">
      <StatusBadge status={badge(state)} />
    </p>
  );
}

function badge({ lost, snapshot, stale }: LiveState): Status {
  if (lost) {
    return { tone: "warn", word: "reconnecting" };
  }
  return snapshot === null || stale ? { tone: "neutral", word: "no data" } : { tone: "good", word: "live" };
}
