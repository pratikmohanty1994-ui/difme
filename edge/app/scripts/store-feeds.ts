// Stores' own product feeds for the offer feed (ADR-045): what a store publishes for partners, under its robots.txt. Each
// store writes its feed its own way, so each has its reader; they all come out as the catalogue's products and coupons.
// What can't be read exactly is left out: a price or a code that isn't sure is never shown.
import { dateIn } from "../src/offermate/offers";

type Read = (url: string) => Promise<string>;
export interface FeedProduct { id: string; name: string; category: string; kind: string; listMinor: number; deliveryMinor: number; url: string; model?: string; rating?: number; ratings?: number }
export interface FeedCoupon { code: string; pct?: number; capMinor: number; minOrderMinor: number; withBankOffer: boolean; untilMs: number }
interface Shelf { products: FeedProduct[]; coupons: FeedCoupon[] }
export interface StoreFeed extends Shelf { store: string; seenAtMs: number; error?: string }
export interface StoreSource { store: string; url: string; read(read: Read, url: string): Promise<Shelf> }

/** "₹1,24,999", "Rs. 99.50", "1499.00" to paise; NaN when it is anything else. */
export function paise(text: unknown): number {
  const m = /^(?:₹|INR|Rs\.?)?\s*(\d[\d,]*)(?:\.(\d{1,2}))?$/i.exec(String(text ?? "").trim());
  return m ? Number(m[1].replaceAll(",", "")) * 100 + Number((m[2] ?? "").padEnd(2, "0")) : NaN;
}

/** The rows of a CSV file with a heading, as objects (RFC 4180). */
export function rows(csv: string): Record<string, string>[] {
  const all = [[""]];
  let quoted = false;
  const text = csv.replace(/^\uFEFF/, "");
  for (let i = 0; i < text.length; i++) {
    const c = text[i], row = all.at(-1)!, end = row.length - 1;
    if (quoted) {
      if (c !== '"') row[end] += c;
      else if (text[i + 1] === '"') row[end] += text[++i];
      else quoted = false;
    } else if (c === '"') quoted = true;
    else if (c === ",") row.push("");
    else if (c === "\n") all.push([""]);
    else if (c !== "\r") row[end] += c;
  }
  if (quoted) throw new Error("The file ends inside a quote.");
  const [head, ...rest] = all;
  return rest.filter((r) => r.length === head.length).map((r) => Object.fromEntries(head.map((h, i) => [h.trim(), r[i].trim()])));
}

const product = (p: { id: string; name: string; category: string; kind: string; model?: string; price: number; delivery: number; url: string; rating?: number; ratings?: number }): FeedProduct => ({ id: p.id, name: p.name, category: p.category, kind: p.kind, listMinor: p.price, deliveryMinor: p.delivery, url: p.url,
  ...(p.model && { model: p.model }), ...(p.rating && p.ratings && p.rating >= 1 && p.rating <= 5 && p.ratings > 0 && { rating: p.rating, ratings: p.ratings }) });
const coupon = (c: { code: string; pct?: number; cap: number; min: number; with: boolean; until: number }): FeedCoupon => ({ code: c.code, ...(c.pct && { pct: c.pct }), capMinor: c.cap, minOrderMinor: c.min, withBankOffer: c.with, untilMs: c.until });

/** A store with an API: one JSON document, amounts as decimal strings. */
export async function jsonFeed(read: Read, url: string): Promise<Shelf> {
  const d = JSON.parse(await read(url)) as {
    items: { sku: string; title: string; category: string; type: string; group?: string; price?: { value: string; currency: string }; shipping: string; availability: string;
      link: string; rating?: { value: number; count: number } }[];
    codes?: { code: string; percent?: number; off: string; min_order: string; ends: string; with_card_offer: boolean }[];
  };
  return {
    products: d.items.filter((i) => i.availability === "in stock" && i.price?.currency === "INR").map((i) => product({ id: i.sku, name: i.title, category: i.category, kind: i.type,
      model: i.group, price: paise(i.price!.value), delivery: paise(i.shipping), url: i.link, rating: i.rating?.value, ratings: i.rating?.count })),
    coupons: (d.codes ?? []).map((c) => {
      const [, y, m, day] = /^(\d{4})-(\d\d)-(\d\d)$/.exec(c.ends) ?? [];
      return coupon({ code: c.code, pct: c.percent, cap: paise(c.off), min: paise(c.min_order), with: c.with_card_offer === true, until: y ? Date.UTC(+y, +m! - 1, +day! + 1) - 19_800_000 - 1 : 0 });
    }),
  };
}

/** A store that exports its spreadsheets: one file of products, one of codes, amounts as people write them. */
export async function csvFeed(read: Read, url: string): Promise<Shelf> {
  const products = rows(await read(url)), codes = rows(await read(new URL("coupons.csv", url).toString()));
  return {
    products: products.filter((p) => /^yes$/i.test(p["In stock"])).map((p) => product({ id: p.SKU, name: p.Product, category: p.Category, kind: p.Type, model: p.Group, price: paise(p.Price),
      delivery: /^free$/i.test(p.Delivery) ? 0 : paise(p.Delivery), url: p.Link, rating: Number(p.Rating), ratings: Number(p.Ratings) })),
    coupons: codes.map((c) => coupon({ code: c.Code, pct: Number(c.Percent) || undefined, cap: paise(c["Up to"]), min: paise(c["Least order"]), with: /^yes$/i.test(c["With card offers"]),
      until: dateIn(c["Valid till"]) ?? 0 })),
  };
}

const whole = (v: unknown, min: number) => Number.isSafeInteger(v) && (v as number) >= min;
const okProduct = (p: FeedProduct) => typeof p.id === "string" && typeof p.name === "string" && whole(p.listMinor, 100) && whole(p.deliveryMinor, 0);
const okCoupon = (c: FeedCoupon, now: number) => /^[A-Z0-9-]{2,24}$/.test(c.code) && (c.pct === undefined || whole(c.pct, 1)) && whole(c.capMinor, 100) && whole(c.minOrderMinor, 0) && whole(c.untilMs, now);

/** Reads every store's feed. One that can't be read keeps what it gave last time, with the time it was read. */
export async function collectStores(read: Read, sources: StoreSource[], last?: StoreFeed[], now = Date.now()): Promise<StoreFeed[]> {
  return Promise.all(sources.map(async (s) => {
    try {
      const { products, coupons } = await s.read(read, s.url);
      return { store: s.store, seenAtMs: now, products: products.filter(okProduct), coupons: coupons.filter((c) => okCoupon(c, now)) };
    } catch (e) {
      const before = last?.find((x) => x.store === s.store);
      return { store: s.store, seenAtMs: before?.seenAtMs ?? 0, products: before?.products ?? [], coupons: (before?.coupons ?? []).filter((c) => c.untilMs >= now), error: e instanceof Error ? e.message : "It couldn't be read." };
    }
  }));
}
