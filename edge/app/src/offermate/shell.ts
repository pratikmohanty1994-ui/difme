// The phone's shell around the app (Android: edge/app/android/offermate/MainActivity.kt; iPhone: edge/app/ios/offermate). It adds what a web view cannot do by
// itself: Back, the size of the system bars, stores opened inside the app, and links shared from other apps.
// Everything that comes back from a store's page is data the shopper confirms, never an instruction.
import { goBack } from "./layers";
import { codeOf, deliveryOf } from "./page";

export interface SeenProduct {
  url: string;
  title: string;
  listMinor: number;
  /** The offers the page shows, as text (offers.ts reads them), and the maker's code. */
  offers?: string[];
  code?: string;
  rating?: number;
  ratings?: number;
  deliveryMinor?: number;
}

interface NativeShell {
  /** Opens a store's site inside the app; the shell reads product pages of these hosts only. */
  openStore(url: string, name: string, hosts: string): void;
  /** Opens a store for a partner to buy one order there; the shell compares each bank page with its amount. */
  buyAt(url: string, name: string, hosts: string, order: string): void;
  /** The page is dark at the top. Not on iPhone yet. */
  darkPage?(dark: boolean): void;
  /** Says it in the phone's own voice, or stops with "". Not on iPhone yet. */
  speak?(words: string): void;
  /** Text another app shared with this one, once. */
  takeShared(): string;
  /** "top,bottom" in CSS pixels; empty where the page's own env(safe-area-inset-*) say it (iPhone). */
  insets(): string;
}

interface ShellWindow {
  OfferMateShell?: NativeShell;
  offermateBack?: () => boolean;
  offermateInsets?: (top: number, bottom: number) => void;
  offermateShared?: () => void;
  offermateSeen?: (page: unknown) => { title: string; detail: string } | null;
  offermateBuy?: (page: unknown) => void;
}
const w = window as unknown as ShellWindow;

/** What the shell read on a store page, or null when it is not a product with a believable price. */
export function seenProduct(page: unknown): SeenProduct | null {
  if (typeof page !== "object" || page === null) return null;
  const { step, title, price, url, offers, ids, rating, ratings, delivery } = page as Record<string, unknown>;
  if (step !== "product" || typeof title !== "string" || typeof price !== "number" || typeof url !== "string") return null;
  const listMinor = Math.round(price * 100);
  const deliveryMinor = deliveryOf(delivery);
  const name = title.replace(/\s+/g, " ").trim().slice(0, 80);
  return name && /^https:\/\//.test(url) && Number.isSafeInteger(listMinor) && listMinor >= 100 && listMinor <= 10_00_000_00 ? {
    url, title: name, listMinor, offers: Array.isArray(offers) ? offers.filter((o): o is string => typeof o === "string").slice(0, 30) : [],
    ...(typeof ids === "object" && ids !== null && { code: codeOf(ids as Record<string, unknown>) }),
    ...(deliveryMinor !== undefined && { deliveryMinor }),
    ...(typeof rating === "number" && rating >= 1 && rating <= 5 && Number.isSafeInteger(ratings) && (ratings as number) > 0 && { rating: Math.round(rating * 10) / 10, ratings: ratings as number }),
  } : null;
}

export const canOpenInside = (): boolean => !!w.OfferMateShell;

export function openInside(url: string, name: string, hosts: string[]): void {
  w.OfferMateShell?.openStore(url, name, hosts.join(","));
}

export const canSpeak = (): boolean => !!w.OfferMateShell?.speak;
/** The phone decides whether it may: not on silent, and not over a screen reader. */
export const speak = (words: string): void => w.OfferMateShell?.speak?.(words);

export const darkPage = (dark: boolean): void => w.OfferMateShell?.darkPage?.(dark);

/** What the partner has to pay, and where the store ships it: shown under the store's page, never typed into it. */
export function buyInside(url: string, name: string, hosts: string[], order: { amountMinor: number; hint: string }): void {
  w.OfferMateShell?.buyAt(url, name, hosts.join(","), JSON.stringify(order));
}

export interface ShellEvents {
  shared(text: string): void;
  /** The line under a store page while the shopper looks at a product. */
  seen(p: SeenProduct): { title: string; detail: string };
  buy(p: SeenProduct): void;
}

export function connectShell(on: ShellEvents): void {
  w.offermateBack = goBack;
  const inset = (top: number, bottom: number) => {
    const s = document.documentElement.style;
    s.setProperty("--om-safe-top", `${Math.max(0, Number(top) || 0)}px`);
    s.setProperty("--om-safe-bottom", `${Math.max(0, Number(bottom) || 0)}px`);
  };
  w.offermateInsets = inset;
  w.offermateSeen = (page) => {
    const p = seenProduct(page);
    return p && on.seen(p);
  };
  w.offermateBuy = (page) => {
    const p = seenProduct(page);
    if (p) on.buy(p);
  };
  const shared = () => {
    const text = w.OfferMateShell?.takeShared();
    if (text) on.shared(text);
  };
  w.offermateShared = shared;
  if (!w.OfferMateShell) return;
  const said = w.OfferMateShell.insets();
  if (said) {
    const [top, bottom] = said.split(",").map(Number);
    inset(top, bottom);
  }
  shared();
}
