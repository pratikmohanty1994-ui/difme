// The trusted surface (ADR-034 §5). In the app the human's confirmation is signed in the core: the holder key lives
// in the TEE and the event carries a fresh device EAT (src-tauri `surface_confirm`), so the page never holds a key
// and no agent can produce one. In a browser (dev server, tests) it is simulated and says so.
import { invoke, isTauri } from "@tauri-apps/api/core";
import { surfaceEvent, type SurfaceEvent } from "./bank";

/** vc-mandate-svc's names for the actions the surface confirms (SurfaceEvents.ACTIONS). */
const SERVER_ACTION: Partial<Record<SurfaceEvent["action"], string>> = { "sign-mandate": "register", "revoke-mandate": "revoke" };

interface CoreEvent { eventJws: string; deviceEat: string; jti: string }

export type Confirm = (action: SurfaceEvent["action"], subject: string, digest?: string) => Promise<SurfaceEvent>;

/** The core's signer: used inside the app for every action the platform takes a surface event for. */
export function teeConfirm(call: typeof invoke = invoke, now: () => number = Date.now): Confirm {
  return async (action, subject, digest) => {
    const server = SERVER_ACTION[action];
    // funding a task has no platform endpoint yet (Phase 3): it stays simulated, and labelled so
    if (!server) return surfaceEvent(action, subject, now());
    const e = await call<CoreEvent>("surface_confirm", { action: server, mandateId: subject, digest: digest ?? null });
    return { action, subject, at: now(), signature: e.jti, eventJws: e.eventJws, deviceEat: e.deviceEat, simulated: false };
  };
}

export const simulatedConfirm: Confirm = async (action, subject) => surfaceEvent(action, subject);

export const confirmOnSurface: Confirm = isTauri() ? teeConfirm() : simulatedConfirm;
