import type { Status, Tone } from "./status";
import styles from "./StatusBadge.module.css";

// Colour never stands alone: an icon with a shape of its own, and a word.
const ICONS: Record<Tone, string> = { good: "●", warn: "◆", bad: "▲", neutral: "○" };

export function StatusBadge({ status }: { status: Status }) {
  return (
    <span className={`${styles.badge} ${styles[status.tone] ?? ""}`}>
      <span aria-hidden="true">{ICONS[status.tone]} </span>
      {status.word}
    </span>
  );
}
