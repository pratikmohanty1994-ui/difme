import { watch, type WatchSource } from "vue";

/** A screen that has just opened starts at its top. */
export function startAtTop(...of: WatchSource[]): void {
  watch(of, () => { if (typeof scrollTo === "function") scrollTo(0, 0); }, { flush: "post" });
}
