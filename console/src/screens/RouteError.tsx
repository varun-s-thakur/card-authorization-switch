import { ErrorState } from "../ui/States";
import { useRouteError } from "react-router";

/** A screen that failed while rendering. Loading the page again is the only way back to a known state. */
export function RouteError() {
  const error = useRouteError();
  return (
    <ErrorState
      error={error}
      onRetry={() => {
        window.location.reload();
      }}
    />
  );
}
