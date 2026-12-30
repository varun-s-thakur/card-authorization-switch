import type { ReactNode } from "react";
import { ApiError, NoAnswerError } from "../api/client";
import styles from "./States.module.css";

export function Loading({ what }: { what: string }) {
  return (
    <p className={styles.state} role="status">
      Loading {what}…
    </p>
  );
}

/** Says what is missing. */
export function Empty({ title, children }: { title: string; children?: ReactNode }) {
  return (
    <div className={styles.state}>
      <p className={styles.title}>{title}</p>
      {children}
    </div>
  );
}

export function ErrorState({ error, onRetry }: { error: unknown; onRetry: () => void }) {
  return (
    <div className={`${styles.state} ${styles.error}`} role="alert">
      <p className={styles.title}>
        <span aria-hidden="true">▲ </span>
        {message(error)}
      </p>
      {error instanceof ApiError && error.problem.detail !== undefined && <p>{error.problem.detail}</p>}
      <button type="button" onClick={onRetry}>
        Try again
      </button>
    </div>
  );
}

function message(error: unknown): string {
  if (error instanceof ApiError) {
    return `${error.problem.title} (${error.problem.status})`;
  }
  return error instanceof NoAnswerError ? error.message : "Something went wrong.";
}
