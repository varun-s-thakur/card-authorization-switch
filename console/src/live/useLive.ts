import { useSyncExternalStore } from "react";
import { current, subscribe } from "./store";

/** The live figures. The stream is open as long as something uses this. */
export function useLive() {
  return useSyncExternalStore(subscribe, current);
}
