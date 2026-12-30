import { useState } from "react";

/** `what` names the text for a screen reader: "Copy the requeue command". */
export function CopyButton({ text, what }: { text: string; what: string }) {
  // The outcome belongs to the text that was copied, so a new text starts without one.
  const [result, setResult] = useState<{ text: string; ok: boolean } | null>(null);

  async function copy() {
    try {
      await navigator.clipboard.writeText(text);
      setResult({ text, ok: true });
    } catch {
      setResult({ text, ok: false });
    }
  }

  return (
    <>
      <button type="button" aria-label={`Copy ${what}`} onClick={() => void copy()}>
        Copy
      </button>
      <span role="status">{result?.text === text && (result.ok ? " Copied" : " Could not copy")}</span>
    </>
  );
}
