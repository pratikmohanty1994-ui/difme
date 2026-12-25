// The phones that may pay from the customer's wallet account (ADR-016), through the bank's facade. The app remembers, on
// this device, which links the customer has already seen: whoever links another phone can't take that notice away.
import type { BankCall } from "./invest";
import { uuid7 } from "./delegation";

export interface Phone {
  id: string;
  linkedAt: string; // ISO time
  /** Set when it may no longer pay. */
  removedAt?: string;
  /** Set aside for what it pays offline (minor units). */
  offlineMinor: number;
  /** When what a removed phone left goes back to the account. */
  releasedAt?: string;
}

/** A phone that asks to be linked. */
export interface Asking {
  request: string;
  id: string;
  /** Both phones show it. */
  code: string;
  askedAt: string;
}

export interface PhonesApi {
  /** Those that wait for a linked phone's answer. */
  asking(): Promise<Asking[]>;
  /** Those that may pay, then those removed in the last 90 days. */
  list(): Promise<Phone[]>;
  remove(id: string): Promise<void>;
  /** Sets money aside for what the phone pays offline; false: taken, and done as soon as the bank's ledger answers. */
  setAside(id: string, amountMinor: number): Promise<boolean>;
}

const PATH = "/bank/v1/wallet/devices";

export function gatewayPhones(call: BankCall): PhonesApi {
  /** A request whose answer never came: asked again it keeps its key, so the money moves once. */
  let open: { what: string; key: string } | null = null;
  return {
    asking: async () => {
      const r = await call("GET", PATH);
      if (r.status !== 200) throw new Error(`HTTP ${r.status}`);
      return ((JSON.parse(r.body) as { waiting?: { request_id: string; device_id: string; code: string; asked_at: string }[] }).waiting ?? [])
        .map((w) => ({ request: w.request_id, id: w.device_id, code: w.code, askedAt: w.asked_at }));
    },
    list: async () => {
      const r = await call("GET", PATH);
      if (r.status !== 200) throw new Error(`Your linked phones can't be shown now (HTTP ${r.status}).`);
      const b = JSON.parse(r.body) as Record<"devices" | "removed", { device_id: string; registered_at: string; removed_at?: string; offline_minor?: number; released_at?: string | null }[]>;
      return [...b.devices, ...b.removed].map((d) => ({ id: d.device_id, linkedAt: d.registered_at, offlineMinor: d.offline_minor ?? 0, ...(d.removed_at ? { removedAt: d.removed_at } : {}), ...(d.released_at ? { releasedAt: d.released_at } : {}) }));
    },
    remove: async (id) => {
      const r = await call("DELETE", `${PATH}/${encodeURIComponent(id)}`);
      // 404: it was removed already
      if (r.status !== 204 && r.status !== 404) throw new Error(`The phone was not removed (HTTP ${r.status}). Try again.`);
    },
    setAside: async (id, amountMinor) => {
      const what = `${id} ${amountMinor}`;
      if (open?.what !== what) open = { what, key: uuid7() };
      const r = await call("POST", `${PATH}/${encodeURIComponent(id)}/offline`, { amount_minor: amountMinor }, open.key);
      if (r.status >= 500) throw new Error("The bank did not answer. Try again with the same amount: it is set aside only once.");
      open = null;
      if (r.status === 201 || r.status === 202) return r.status === 201;
      let why = "";
      try { why = String((JSON.parse(r.body) as { message?: string }).message ?? ""); } catch { /* no reason given */ }
      throw new Error(why || `The amount was not set aside (HTTP ${r.status}).`);
    },
  };
}

const SEEN = "difme-phones-seen";
/** One link: a phone that is linked again, or under a name that was there before, is a new one. */
const link = (p: Phone) => `${p.id} ${p.linkedAt}`;

function seen(): string[] {
  try {
    const l: unknown = JSON.parse(localStorage.getItem(SEEN) ?? "[]");
    return Array.isArray(l) ? l.filter((x): x is string => typeof x === "string") : [];
  } catch {
    return [];
  }
}

export const unseen = (phones: Phone[]): Phone[] => {
  const known = seen();
  return phones.filter((p) => !known.includes(link(p)));
};

export function markSeen(...phones: Phone[]): void {
  localStorage.setItem(SEEN, JSON.stringify([...new Set([...seen(), ...phones.map(link)])].slice(-200)));
}

export const at = (iso: string): string => new Date(iso).toLocaleString("en-IN", { dateStyle: "medium", timeStyle: "short" });
