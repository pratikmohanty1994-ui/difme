// The phones that may pay from the customer's wallet account (ADR-016), through the bank's facade. The app remembers, on
// this device, which links the customer has already seen: whoever links another phone can't take that notice away.
import type { BankCall } from "./invest";

export interface Phone {
  id: string;
  linkedAt: string; // ISO time
  /** Set when it may no longer pay. */
  removedAt?: string;
}

export interface PhonesApi {
  /** Those that may pay, then those removed in the last 90 days. */
  list(): Promise<Phone[]>;
  remove(id: string): Promise<void>;
}

const PATH = "/bank/v1/wallet/devices";

export function gatewayPhones(call: BankCall): PhonesApi {
  return {
    list: async () => {
      const r = await call("GET", PATH);
      if (r.status !== 200) throw new Error(`Your linked phones can't be shown now (HTTP ${r.status}).`);
      const b = JSON.parse(r.body) as Record<"devices" | "removed", { device_id: string; registered_at: string; removed_at?: string }[]>;
      return [...b.devices, ...b.removed].map((d) => ({ id: d.device_id, linkedAt: d.registered_at, ...(d.removed_at ? { removedAt: d.removed_at } : {}) }));
    },
    remove: async (id) => {
      const r = await call("DELETE", `${PATH}/${encodeURIComponent(id)}`);
      // 404: it was removed already
      if (r.status !== 204 && r.status !== 404) throw new Error(`The phone was not removed (HTTP ${r.status}). Try again.`);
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
