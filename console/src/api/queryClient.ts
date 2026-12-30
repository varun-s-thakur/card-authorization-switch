import { QueryClient } from "@tanstack/react-query";
import { ApiError, NoAnswerError } from "./client";

const RETRIES = 2;

/** Only what may pass by itself is tried again: a 503 and no answer. A 400 or 404 never changes. */
export function shouldRetry(failures: number, error: unknown): boolean {
  if (failures >= RETRIES) {
    return false;
  }
  return error instanceof NoAnswerError || (error instanceof ApiError && error.problem.status === 503);
}

export function createQueryClient(retryDelayMs?: number): QueryClient {
  return new QueryClient({
    defaultOptions: {
      queries: {
        retry: shouldRetry,
        ...(retryDelayMs === undefined ? {} : { retryDelay: retryDelayMs }),
        // The server is on this machine: the browser's idea of "offline" says nothing about it.
        networkMode: "always",
      },
    },
  });
}
