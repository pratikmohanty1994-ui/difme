// What Back closes. Sheets, pages and steps register themselves while they are open; Android's Back button (the shell
// calls window.offermateBack) and Escape close the topmost one, and only with nothing left to close does the app leave.
import { onBeforeUnmount } from "vue";

interface Layer {
  close(): void;
  open(): boolean;
}
const layers: Layer[] = [];

/** Registers from a component's setup until it is unmounted. A layer whose `open` is false is passed over. */
export function useLayer(close: () => void, open: () => boolean = () => true): { isTop(): boolean } {
  const layer: Layer = { close, open };
  layers.push(layer);
  onBeforeUnmount(() => {
    const i = layers.indexOf(layer);
    if (i >= 0) layers.splice(i, 1);
  });
  return { isTop: () => top() === layer };
}

const top = (): Layer | undefined => [...layers].reverse().find((l) => l.open());

/** Closes the topmost layer; false when there is none. */
export function goBack(): boolean {
  const l = top();
  l?.close();
  return !!l;
}
