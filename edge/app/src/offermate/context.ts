// What every OfferMate screen shares: the API, the signed-in person, the catalogue, navigation and the toast.
// Provided once by OfferMateApp and read with useApp(); screens never reach the transport any other way.
import { inject, ref, type InjectionKey, type Ref } from "vue";
import type { OfferMateApi } from "./api";
import { ApiError, type Catalog, type Product, type Profile } from "./model";
import type { ParsedLink } from "./links";

export type Tab = "shop" | "orders" | "earn" | "account";

/** What the product sheet is showing: a catalogue product, or a product from a pasted link. */
export type Pick = { product: Product } | { link: ParsedLink };

export interface AppContext {
  api: OfferMateApi;
  profile: Ref<Profile | null>;
  catalog: Ref<Catalog | null>;
  tab: Ref<Tab>;
  unread: Ref<number>;
  go(tab: Tab): void;
  /** Opens the product sheet (Shop) for a product or a pasted link. */
  pick(p: Pick): void;
  openOrder(id: string): void;
  openNotices(): void;
  toast(text: string): void;
  refreshProfile(): Promise<void>;
  signOut(): Promise<void>;
}

export const APP: InjectionKey<AppContext> = Symbol("offermate");

export function useApp(): AppContext {
  const c = inject(APP);
  if (!c) throw new Error("OfferMate context missing");
  return c;
}

/** One user action at a time: `busy` while it runs, `error` with a sentence a person can act on when it fails. */
export function useAction() {
  const busy = ref(false);
  const error = ref("");
  async function run<T>(fn: () => Promise<T>): Promise<T | undefined> {
    if (busy.value) return undefined;
    busy.value = true;
    error.value = "";
    try {
      return await fn();
    } catch (e) {
      error.value = e instanceof ApiError ? e.message : "Something went wrong. Please try again.";
      return undefined;
    } finally {
      busy.value = false;
    }
  }
  return { busy, error, run };
}

/** "2 min ago", "3 h ago", "12 Dec" */
export function ago(atMs: number, now = Date.now()): string {
  const s = Math.max(0, Math.round((now - atMs) / 1000));
  if (s < 60) return "just now";
  if (s < 3600) return `${Math.floor(s / 60)} min ago`;
  if (s < 86_400) return `${Math.floor(s / 3600)} h ago`;
  return new Date(atMs).toLocaleDateString("en-IN", { day: "numeric", month: "short" });
}

export function greeting(hour = new Date().getHours()): string {
  return hour < 12 ? "Good morning" : hour < 17 ? "Good afternoon" : "Good evening";
}
