import "./styles.css";
import { mount as svelteMount, unmount } from "svelte";
import AuditExplorer from "./AuditExplorer.svelte";

export function mount(el: HTMLElement, _props?: unknown) {   // the shell passes its session; the explorer reads @difme/auth
  const app = svelteMount(AuditExplorer, { target: el });
  return () => unmount(app);
}
