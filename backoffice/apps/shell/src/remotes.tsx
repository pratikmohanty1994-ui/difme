import { lazy, useEffect, useRef, useState, type ComponentType } from "react";
import { loadRemote, registerRemotes } from "@module-federation/enhanced/runtime";
import { session } from "@difme/auth";

export type RemoteSpec =
  | { id: string; label: string; kind: "mf"; entry: string; module: string; flag?: string; groups: string[] }
  | { id: string; label: string; kind: "mf-mount"; entry: string; module: string; /** the remote's own name, when it carries more than one part */ remote?: string; flag?: string; groups: string[] }
  | { id: string; label: string; kind: "element"; entry: string; tag: string; flag?: string; groups: string[] };

export type ShellConfig = { oidc: { authority: string; clientId: string }; ofrepUrl: string; remotes: RemoteSpec[] };

const registered = new Set<string>();
const nameOf = (r: RemoteSpec) => (("remote" in r && r.remote) || r.id).replace(/-/g, "_");
function register(r: Extract<RemoteSpec, { kind: "mf" | "mf-mount" }>) {
  if (registered.has(nameOf(r))) return;
  registerRemotes([{ name: nameOf(r), entry: r.entry }]);
  registered.add(nameOf(r));
}

const cache = new Map<string, ComponentType>();

/** React remote: default export of the exposed module is a React component. */
export function reactRemote(r: Extract<RemoteSpec, { kind: "mf" }>): ComponentType {
  if (!cache.has(r.id)) {
    register(r);
    cache.set(r.id, lazy(async () => {
      const mod = await loadRemote<{ default: ComponentType }>(`${nameOf(r)}/${r.module.replace("./", "")}`);
      if (!mod) throw new Error(`remote ${r.id} unavailable`);
      return mod;
    }));
  }
  return cache.get(r.id)!;
}

/** Non-React remote via Module Federation exposing mount(el, props) → unmount (Svelte 5). */
export function MountRemote({ spec }: { spec: Extract<RemoteSpec, { kind: "mf-mount" }> }) {
  const el = useRef<HTMLDivElement>(null);
  const [failure, setFailure] = useState<unknown>();
  useEffect(() => {
    register(spec);
    let unmount: (() => void) | undefined;
    let gone = false;
    loadRemote<{ mount: (el: HTMLElement, props: unknown) => () => void }>(`${nameOf(spec)}/${spec.module.replace("./", "")}`)
      .then((m) => {
        if (!m) throw new Error(`remote ${spec.id} unavailable`);
        if (!gone && el.current) unmount = m.mount(el.current, { session });
      })
      .catch(setFailure);
    return () => { gone = true; unmount?.(); };
  }, [spec]);
  if (failure) throw failure;   // to the shell's boundary
  return <div ref={el} />;
}

/** Framework-neutral web component remote (Angular Elements). */
export function ElementRemote({ spec }: { spec: Extract<RemoteSpec, { kind: "element" }> }) {
  const host = useRef<HTMLDivElement>(null);
  const [failure, setFailure] = useState<unknown>();
  useEffect(() => {
    let node: HTMLElement | undefined;
    let gone = false;
    import(/* webpackIgnore: true */ spec.entry).then(() => {
      if (gone) return;
      node = document.createElement(spec.tag);
      (node as HTMLElement & { token?: string }).token = session.getState().user?.access_token;
      host.current?.appendChild(node);
    }).catch(setFailure);
    return () => { gone = true; node?.remove(); };
  }, [spec]);
  if (failure) throw failure;
  return <div ref={host} />;
}
