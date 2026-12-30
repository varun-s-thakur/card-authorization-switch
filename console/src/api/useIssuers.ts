import { useQuery } from "@tanstack/react-query";
import { createApi, unwrap } from "./client";

/** How often the screens of the advices and the issuers are read again. TanStack Query stops while the tab is hidden. */
export const READ_AGAIN_MS = 10_000;

export function useIssuers() {
  return useQuery({
    queryKey: ["issuers"],
    queryFn: ({ signal }) => unwrap(createApi().GET("/api/issuers", { signal })),
    refetchInterval: READ_AGAIN_MS,
  });
}
