// The device side of OfferMate: what only the shopper's own phone can do. In the app the edge core signs with the
// holder key in the TEE and binds a fresh device EAT (src-tauri mandate_sign, surface_confirm, presentation_*), so the
// page never holds a key and no agent, server or script can approve in the shopper's name. In a browser there is no
// device key: the web build sends approvals to the app, and the sample simulates them and says so.
import { invoke, isTauri } from "@tauri-apps/api/core";
import { ApiError, type Holder, type SurfaceProof } from "./model";

/** What the trusted surface confirms: an allowance (open mandate), its pause, resumption or revocation, or one purchase. */
export type SurfaceAction = "register" | "revoke" | "pause" | "resume" | "approve";

export interface Device {
  /** "tee": signed in the app; "simulated": the browser sample; "none": a browser with no device (web build). */
  kind: "tee" | "simulated" | "none";
  /** The phone's public holder key and its thumbprint URI: who issues the allowance. */
  holder(): Promise<Holder>;
  signMandate(mandate: Record<string, unknown>): Promise<{ jws: string; digest: string }>;
  confirm(action: SurfaceAction, subject: string, digest?: string): Promise<SurfaceProof>;
  /** Opens an OpenID4VP request in the wallet and answers it with the holder's consent; returns the claims shared. */
  present(link: string): Promise<string[]>;
  /** Opens the agent PSP's consent page (card entry and passkey) in the system browser; "sample:" links are no-ops. */
  open(url: string): Promise<void>;
  /** Opens the bank's question in the bank's own app, through the open-finance gateway's page. */
  openBank(url: string): Promise<void>;
  /** Opens a store's page in the shopper's own browser, where they are signed in and the store counts the visit. */
  openStore(url: string): Promise<void>;
}

/** What a person reads when the phone didn't confirm (cancelled, locked, or the platform refused the key). */
const NOT_CONFIRMED = "Your phone didn't confirm it. Please try again.";

interface CoreEvent { eventJws: string; deviceEat: string; jti: string }
interface View { verifier: string; queries: { claims: string[] }[] }

export function teeDevice(call: typeof invoke = invoke): Device {
  // the shell's errors are strings meant for logs; the person gets one plain sentence
  const ask = async <T>(cmd: string, args?: Record<string, unknown>): Promise<T> => {
    try {
      return await call<T>(cmd, args);
    } catch {
      throw new ApiError(0, NOT_CONFIRMED);
    }
  };
  return {
    kind: "tee",
    holder: () => ask<Holder>("holder_identity"),
    signMandate: (mandate) => ask<{ jws: string; digest: string }>("mandate_sign", { mandate }),
    async confirm(action, subject, digest) {
      const e = await ask<CoreEvent>("surface_confirm", { action, mandateId: subject, digest: digest ?? null });
      return { action, subject, eventJws: e.eventJws, deviceEat: e.deviceEat, simulated: false };
    },
    async present(link) {
      const v = await ask<View>("presentation_open", { link });
      await ask("presentation_answer");
      return v.queries.flatMap((q) => q.claims);
    },
    open: (url) => ask("offermate_open", { url }),
    openBank: (url) => call<void>("offermate_open", { url }).catch(() => { throw new ApiError(0, "Your bank's app couldn't be opened."); }),
    openStore: (url) => call<void>("open_store", { url }).catch(() => { throw new ApiError(0, "The store's page couldn't be opened."); }),
  };
}

/** The browser sample: no key, so nothing it "signs" would be accepted by the platform; every proof says simulated. */
export function simulatedDevice(): Device {
  const b64 = (o: unknown) => btoa(JSON.stringify(o)).replace(/=+$/, "");
  return {
    kind: "simulated",
    holder: async () => ({ jwk: { kty: "EC", crv: "P-256", x: "sample", y: "sample" }, iss: "urn:ietf:params:oauth:jwk-thumbprint:sha-256:sample" }),
    signMandate: async (mandate) => ({ jws: `${b64({ alg: "none" })}.${b64(mandate)}.`, digest: "sample" }),
    confirm: async (action, subject) => ({ action, subject, eventJws: "sample", deviceEat: "sample", simulated: true }),
    present: async () => ["AgeAbove18", "MaskedUID"],
    open: async () => undefined,
    openBank: async () => undefined,
    openStore: async () => undefined,
  };
}

/** A browser without the app: approvals cannot be made here. */
export function noDevice(): Device {
  const refuse = async (): Promise<never> => {
    throw new ApiError(0, "Approve this in the OfferMate app on your phone.");
  };
  return {
    kind: "none", holder: refuse, signMandate: refuse, confirm: refuse, present: refuse,
    // the web build opens the consent page itself, only on its own origin (the edge serves /consent/ there too)
    async open(url) {
      const u = new URL(url, window.location.href);
      if (u.origin !== window.location.origin || !u.pathname.startsWith("/consent/")) throw new ApiError(0, "That link can't be opened here.");
      window.open(u.href, "_blank", "noopener,noreferrer");
    },
    // the bank confirms in its own app, so a browser may ask too: only the gateway beside this site (offermate. → openfinance.)
    async openBank(url) {
      const u = new URL(url), gateway = window.location.hostname.replace(/^offermate\./, "openfinance.");
      if (u.protocol !== "https:" || u.host !== gateway || u.pathname !== "/of/oauth/authorize") throw new ApiError(0, "That link can't be opened here.");
      window.open(u.href, "_blank", "noopener,noreferrer");
    },
    async openStore(url) {
      if (new URL(url).protocol !== "https:") throw new ApiError(0, "That link can't be opened here.");
      window.open(url, "_blank", "noopener,noreferrer");
    },
  };
}

export function defaultDevice(sample: boolean): Device {
  if (sample) return simulatedDevice();
  return isTauri() ? teeDevice() : noDevice();
}
