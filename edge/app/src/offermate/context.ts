// What every OfferMate screen shares: the API, the device, the signed-in person, the catalogue, navigation, the toast.
// Provided once by OfferMateApp and read with useApp(); screens never reach the transport any other way.
import type { Command } from "./commands";
import { inject, ref, type InjectionKey, type Ref } from "vue";
import type { BillSort } from "./model";
import type { OfferMateApi } from "./api";
import type { Device } from "./device";
import { ApiError, type Allowance, type Ask, type Catalog, type Profile, type StoreId } from "./model";
import type { PageSeen } from "./live";
import type { Wish } from "./bookings";
import { addDemoCard, type Ask as PromptPerson } from "./demo";

export type Tab = "agent" | "stores" | "orders" | "partner" | "account";

export interface AppContext {
  api: OfferMateApi;
  /** What only the shopper's phone can do: sign mandates, confirm on the trusted surface, present credentials. */
  device: Device;
  profile: Ref<Profile | null>;
  catalog: Ref<Catalog | null>;
  /** The shopper's allowance for their agent (undefined until loaded); sheets that change it set it here. */
  allowance: Ref<Allowance | null | undefined>;
  tab: Ref<Tab>;
  unread: Ref<number>;
  go(tab: Tab): void;
  /** Hands a request to the shopper's agent (the Agent tab) from anywhere, e.g. a catalogue product. */
  ask(a: Ask): void;
  /** Opens the shopper's budget for their agent: the mandates page when there is one, else the sheet to set it. With {@code edit} always the sheet; {@code done} once it is closed, {@code said} the limits in the person's own words, to check. */
  openAllowance(edit?: boolean, done?: () => void, said?: string): void;
  /** Whether this phone can hear the person (ADR-048), and the sheet that listens. */
  hears: Ref<boolean>;
  openVoice(): void;
  /** Does what the person typed or said; see commands.ts for all it can be. */
  follow(c: Command): void;
  /** Every mandate the person gave, for their own shopping and as a buying partner. */
  openMandates(): void;
  openOrder(id: string): void;
  /** Opens a product the shopper found at a store, as its page describes it. */
  look(p: PageSeen): Promise<void>;
  openProduct(id: string): void;
  openStore(id: StoreId): void;
  openBills(): void;
  /** The concierge, with whatever the person already said. */
  openBooking(wish: Wish): void;
  /** Recharges and bills. */
  openPay(sort: BillSort): void;
  /** What was spent, saved and earned over time. */
  openReports(book: "own" | "others"): void;
  /** The request open as a chat in the Agents tab. */
  runId: Ref<string | null>;
  /** The demo's fingerprint, card and wallet screens. */
  prompt: PromptPerson;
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

/**
 * Starts adding a card at the agent PSP: its consent page takes the card and makes the passkey (the app never sees
 * the number). Returns true when the card is already there (the sample), false when the person is finishing it on
 * the consent page and the caller should look again when they come back; undefined when they closed it.
 */
export async function startCardEnrolment(app: Pick<AppContext, "api" | "device" | "prompt">, bank?: string): Promise<boolean | undefined> {
  if (app.api.demo) return (await addDemoCard(app.api, app.prompt, bank)) || undefined;
  const e = await app.api.enrolCard();
  await app.device.open(e.consentUrl);
  return false;
}
