import "./styles.css";
import { mount as svelteMount, unmount } from "svelte";
import AccountOpenings from "./AccountOpenings.svelte";

export function mount(el: HTMLElement, _props?: unknown) {
  const app = svelteMount(AccountOpenings, { target: el });
  return () => unmount(app);
}
