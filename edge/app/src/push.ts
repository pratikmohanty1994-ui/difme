// A push from the bank arrived while the app is open (src-tauri/src/push.rs). It says only that there is something to look at.
import { listen } from "@tauri-apps/api/event";
import { isTauri } from "@tauri-apps/api/core";

/** Calls back at each push. Returns how to stop. */
export function onPush(f: () => void): () => void {
  if (!isTauri()) return () => {};
  const stop = listen("push", f);
  return () => void stop.then((s) => s(), () => undefined);
}
