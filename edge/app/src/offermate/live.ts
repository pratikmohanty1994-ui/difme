// What the phone knows by itself about real prices: the banks' live offers (offers.ts), and the products the shopper
// opened at stores, with every price seen and the offers printed on their pages (ADR-045). Kept on this phone only.
import { reactive } from "vue";
import { invoke, isTauri } from "@tauri-apps/api/core";
import type { Offer, Product, ProductKind, StoreId } from "./model";
import { collect, pageOffers, type Feed } from "./offers";
import { STORES } from "./stores";

export interface Tracked {
  id: string;
  store: StoreId;
  url: string;
  name: string;
  /** Prices seen, oldest first; one is added when it changes. */
  prices: { atMs: number; minor: number }[];
  seenAtMs: number;
  /** The maker's code from the page (GTIN, or brand and model number): the same product at another store has the same. */
  code?: string;
  /** Joined by the shopper to a product at another store. */
  group?: string;
  rating?: number;
  ratings?: number;
  deliveryMinor?: number;
  offers: Offer[];
}
export interface PageSeen {
  url: string;
  title: string;
  listMinor: number;
  offers?: unknown;
  code?: string;
  rating?: number;
  ratings?: number;
  deliveryMinor?: number;
}

const FEED = "offermate.offers", SEEN = "offermate.products", EMI = "offermate.emi";
const DAY = 86_400_000, MAX_TRACKED = 60, MAX_PRICES = 60;
/** Offers read on a store's page are trusted this long: stores change them by the day. */
const PAGE_OFFERS_LAST = DAY;

export const live = reactive({ feed: null as Feed | null, tracked: [] as Tracked[], emi: false, reading: false });

const load = <T>(key: string): T | null => {
  try {
    return JSON.parse(localStorage.getItem(key) ?? "null") as T | null;
  } catch {
    return null;
  }
};
const save = (key: string, v: unknown) => {
  try {
    localStorage.setItem(key, JSON.stringify(v));
  } catch { /* storage full or off: it is read again next time */ }
};

/** The offers read when the app was built (scripts/bank-offers.mjs), until the phone reads them itself. */
const built = import.meta.glob<Feed>("./generated/bank-offers.json", { import: "default" });

export async function startLive(): Promise<void> {
  const shipped = await Object.values(built)[0]?.().catch(() => null) ?? null, own = load<Feed>(FEED);
  live.feed = !own || (shipped && shipped.atMs > own.atMs) ? shipped : own;
  live.tracked = load<Tracked[]>(SEEN) ?? [];
  live.emi = load<boolean>(EMI) ?? false;
  if (canRefresh() && Date.now() - (live.feed?.atMs ?? 0) > DAY) void refreshOffers().catch(() => undefined);
}

export const canRefresh = (): boolean => isTauri();

/** Reads the banks' pages again. Banks that can't be read keep what they had. */
export async function refreshOffers(): Promise<void> {
  if (live.reading || !canRefresh()) return;
  live.reading = true;
  try {
    const feed = await collect((url) => invoke<string>("read_offers", { url }), STORES, live.feed);
    if (feed.sources.every((s) => s.error)) throw new Error("The banks' pages couldn't be read. Check your connection.");
    live.feed = feed;
    save(FEED, feed);
  } finally {
    live.reading = false;
  }
}

export function payByEmi(on: boolean): void {
  live.emi = on;
  save(EMI, on);
}

/** The page's address without what only tracks the visit, so one product has one entry. */
export function pageKey(url: string): string {
  const u = new URL(url), pid = u.searchParams.get("pid");
  const asin = /\/(?:dp|gp\/product)\/([A-Z0-9]{10})/.exec(u.pathname);
  return asin ? `${u.origin}/dp/${asin[1]}` : `${u.origin}${u.pathname.replace(/\/$/, "")}${pid ? `?pid=${encodeURIComponent(pid)}` : ""}`;
}

/** Notes a product the shopper looked at: its price now, and the offers the store shows for it. */
export function track(p: PageSeen, store: StoreId, now = Date.now()): Tracked {
  const url = pageKey(p.url), old = live.tracked.find((t) => t.url === url);
  const prices = old?.prices ?? [], last = prices[prices.length - 1];
  const read = pageOffers(p.offers, store, url, now);
  const t: Tracked = {
    ...old, id: old?.id ?? `seen-${now.toString(36)}-${live.tracked.length}`, store, url, name: p.title, seenAtMs: now, deliveryMinor: p.deliveryMinor,
    prices: last?.minor === p.listMinor ? prices : [...prices, { atMs: now, minor: p.listMinor }].slice(-MAX_PRICES),
    offers: read.length || p.offers !== undefined ? read : old?.offers ?? [],
    ...(p.code && { code: p.code }), ...(p.rating && p.ratings && { rating: p.rating, ratings: p.ratings }),
  };
  live.tracked = [t, ...live.tracked.filter((x) => x.url !== url)].slice(0, MAX_TRACKED);
  save(SEEN, live.tracked);
  return t;
}

export function forget(id: string): void {
  live.tracked = live.tracked.filter((t) => t.id !== id);
  save(SEEN, live.tracked);
}

/** The shopper says two pages sell the same thing, so their prices are compared. */
export function join(a: string, b: string): void {
  const find = (id: string) => live.tracked.find((t) => t.id === id);
  const x = find(a), y = find(b);
  if (!x || !y) return;
  const group = x.group ?? y.group ?? x.id, from = [x.group, y.group].filter(Boolean);
  for (const t of live.tracked) if (t === x || t === y || (t.group && from.includes(t.group))) t.group = group;
  save(SEEN, live.tracked);
}

const words = (s: string) => new Set(s.toLowerCase().replace(/(\d)\s+(gb|tb|kg|inch|l|ml|w)\b/g, "$1$2").split(/[^\p{L}\p{N}.]+/u).filter((w) => w.length > 1));
/** Whether two names look like one product: every number in the shorter name is in the other, and most words are. */
export function alike(a: string, b: string): boolean {
  const [x, y] = [words(a), words(b)].sort((p, q) => p.size - q.size);
  if (x.size < 2 || [...x].some((w) => /\d/.test(w) && !y.has(w))) return false;
  return [...x].filter((w) => y.has(w)).length / x.size >= 0.6;
}

/** Products at other stores that may be the same as this one, for the shopper to say. */
export const maybeSame = (id: string): Tracked[] => {
  const me = live.tracked.find((t) => t.id === id);
  return me ? live.tracked.filter((t) => t.store !== me.store && modelOf(t) !== modelOf(me) && alike(t.name, me.name)) : [];
};

const KINDS: [RegExp, ProductKind, string][] = [
  [/\b(tablets?|ipad|galaxy tab)\b/i, "tablet", "Tablets"], [/\b(laptop|macbook|notebook|chromebook)\b/i, "laptop", "Laptops"], [/\b(headphones?|earbuds?|earphones?|airpods|headset|neckband)\b/i, "headphones", "Audio"],
  [/\b(smart ?watch|watch)\b/i, "watch", "Wearables"], [/\b(tv|television)\b/i, "tv", "Appliances"], [/\b(washing machine|washer|refrigerator|fridge|microwave|air conditioner|dishwasher)\b/i, "washer", "Appliances"],
  [/\b(shoes?|sneakers?|sandals?|boots?)\b/i, "shoe", "Fashion"], [/\b(kurta|saree|shirt|t-shirt|jeans|dress|jacket)\b/i, "kurta", "Fashion"], [/\b(bedsheets?|sofa|curtains?|mattress|pillow|cookware|furniture)\b/i, "home", "Home"],
  [/\b(iphone|smartphone|mobile phone|galaxy [asmz]\d+|redmi|oneplus \d|pixel \d)\b/i, "phone", "Mobiles"],
];
/** An accessory names the thing it is for ("case for iPhone"), so it gets no category: then the smallest cap counts. */
const ACCESSORY = /\b(case|cover|charger|cable|protector|strap|stand|mount|bag|sleeve|adapter|skin|tempered|holder|remote)\b/i;
export function kindOf(name: string): { kind: ProductKind; category: string } {
  const k = ACCESSORY.test(name) ? undefined : KINDS.find(([r]) => r.test(name));
  return k ? { kind: k[1], category: k[2] } : { kind: "other", category: "Other" };
}

const modelOf = (t: Tracked) => t.group ?? (t.code ? `code:${t.code}` : t.id);
export const priceOf = (t: Tracked) => t.prices[t.prices.length - 1].minor;
export const lowest = (t: Tracked) => t.prices.reduce((a, b) => (b.minor <= a.minor ? b : a));

/** Plain copies: the rest of the app clones and stores them. */
const plain = <T>(v: T): T => JSON.parse(JSON.stringify(v)) as T;

export function trackedProducts(): Product[] {
  // a group and a maker's code can name the same thing: joined pages take the group, and so do pages with their codes
  const byCode = new Map(live.tracked.filter((t) => t.group && t.code).map((t) => [t.code, t.group!]));
  return plain(live.tracked).map((t) => ({
    id: t.id, name: t.name, store: t.store, listMinor: priceOf(t), url: t.url, ...kindOf(t.name), model: t.group ?? byCode.get(t.code) ?? modelOf(t),
    ...(t.rating && { rating: t.rating, ratings: t.ratings }),
    ...(t.deliveryMinor !== undefined && { deliveryMinor: t.deliveryMinor }),
  }));
}

export function liveOffers(now = Date.now()): Offer[] {
  return plain([...(live.feed?.offers ?? []), ...live.tracked.filter((t) => now - t.seenAtMs < PAGE_OFFERS_LAST).flatMap((t) => t.offers.map((o) => ({ ...o, id: `${t.id}-${o.id}` })))]);
}

/** "Lowest seen: ₹64,999 on 3 Dec" is only worth saying when there was another price. */
export function history(id: string): { lowMinor: number; lowAtMs: number; since: number; changed: boolean } | null {
  const t = live.tracked.find((x) => x.id === id);
  if (!t) return null;
  const low = lowest(t);
  return { lowMinor: low.minor, lowAtMs: low.atMs, since: t.prices[0].atMs, changed: t.prices.length > 1 };
}

/** Where each store searches, to look for the same product there. */
const SEARCH: Record<string, string> = {
  amazon: "https://www.amazon.in/s?k=", flipkart: "https://www.flipkart.com/search?q=", myntra: "https://www.myntra.com/", meesho: "https://www.meesho.com/search?q=", nykaa: "https://www.nykaa.com/search/result/?q=",
  croma: "https://www.croma.com/searchB?q=", jiomart: "https://www.jiomart.com/search?q=", blinkit: "https://blinkit.com/s/?q=", zepto: "https://www.zepto.com/search?query=", instamart: "https://www.swiggy.com/instamart/search?query=", bigbasket: "https://www.bigbasket.com/ps/?q=",
};
export function searchUrl(store: StoreId, name: string): string {
  const q = name.replace(/[^\p{L}\p{N}. ]+/gu, " ").trim().split(/\s+/).slice(0, 8);
  return SEARCH[store] + (store === "myntra" ? encodeURIComponent(q.join("-").toLowerCase()) : encodeURIComponent(q.join(" ")));
}
