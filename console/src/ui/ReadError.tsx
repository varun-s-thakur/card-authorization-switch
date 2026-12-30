import { useState } from "react";
import { formatClock } from "../format/time";
import { ErrorState } from "./States";

/**
 * The error to show for a query that is read again and again. TanStack Query forgets the error of a query without data
 * as soon as it asks again, which would swap the error and its button for "Loading" every few seconds. A component
 * that uses this is made anew when its query changes.
 */
export function useLastError(error: unknown, data: unknown): unknown {
  const [kept, setKept] = useState<unknown>(null);
  if (error !== null && error !== kept) {
    setKept(error);
  } else if (error === null && data !== undefined && kept !== null) {
    setKept(null);
  }
  return data === undefined ? (error ?? kept) : error;
}

type Props = {
  error: unknown;
  /** When what is still on the screen was read, or 0 if nothing was. */
  readAt: number;
  onRetry: () => void;
};

/** A read that failed. What was read before stays, and says how old it is. */
export function ReadError({ error, readAt, onRetry }: Props) {
  if (error === null) {
    return null;
  }
  return (
    <>
      <ErrorState error={error} onRetry={onRetry} />
      {readAt > 0 && <p>Shown as it was read at {formatClock(new Date(readAt))} UTC.</p>}
    </>
  );
}
