// A product page the shopper opened by its link, read on their phone. Stores publish what a page sells as schema.org
// data (JSON-LD) for search engines; only that is read: the name, the price in rupees, what delivery costs, the rating and
// how many gave it.
// The page is fetched by the shell (src-tauri/src/page.rs), once per tap, without the shopper's cookies, and only where
// the store's robots.txt allows it. The page is data: none of it is run or shown as markup.
import { invoke, isTauri } from "@tauri-apps/api/core";
import { lines } from "./offers";

export interface PageProduct {
  name: string;
  listMinor: number;
  rating?: number;
  ratings?: number;
  deliveryMinor?: number;
  /** The maker's code: GTIN, else brand and model number. */
  code?: string;
  /** Lines of the page that name a bank and a discount (offers.ts reads them). */
  offers?: string[];
}

export const canReadPages = (): boolean => isTauri();

/** Null when the store does not allow it, or its page does not say. */
export async function readPage(url: string): Promise<PageProduct | null> {
  const html = await invoke<string>("read_page", { url }), p = productIn(html);
  return p && { ...p, offers: lines(html).filter((l) => l.length < 300 && /₹|%|rs\.?\s?\d/i.test(l) && /\b(off|discount|cashback)\b/i.test(l)).slice(0, 30) };
}

type Json = Record<string, unknown>;
const list = (v: unknown): unknown[] => (Array.isArray(v) ? v : v === undefined || v === null ? [] : [v]);
const isObject = (v: unknown): v is Json => typeof v === "object" && v !== null && !Array.isArray(v);
const hasType = (o: Json, t: string) => list(o["@type"]).some((x) => typeof x === "string" && x.replace(/^https?:\/\/schema\.org\//, "") === t);
const number = (v: unknown): number => (typeof v === "number" ? v : typeof v === "string" && /^[\d,]+(\.\d+)?$/.test(v.trim()) ? Number(v.replace(/,/g, "")) : NaN);

export function productIn(html: string): PageProduct | null {
  for (const [, body] of html.matchAll(/<script\b[^>]*type\s*=\s*["']?application\/ld\+json["']?[^>]*>([\s\S]*?)<\/script>/gi)) {
    let data: unknown;
    try {
      data = JSON.parse(body);
    } catch {
      continue;
    }
    for (const node of list(data).flatMap((n) => (isObject(n) && n["@graph"] ? list(n["@graph"]) : [n]))) {
      if (!isObject(node)) continue;
      const found = hasType(node, "ProductGroup") ? list(node.hasVariant).filter(isObject).map(product).find(Boolean) : hasType(node, "Product") ? product(node) : null;
      if (found) return found;
    }
  }
  return null;
}

function product(p: Json): PageProduct | null {
  const name = typeof p.name === "string" ? unescape(p.name).replace(/\s+/g, " ").trim().slice(0, 80) : "";
  const prices = list(p.offers).filter(isObject).flatMap((o) => (o.offers ? list(o.offers).filter(isObject) : [o]).map((x) => ({ ...o, ...x })))
    .filter((o) => (o.priceCurrency ?? "INR") === "INR" && !/OutOfStock|SoldOut|Discontinued/.test(String(o.availability ?? "")))
    .map((o) => ({ minor: Math.round(number(o.price ?? o.lowPrice) * 100), delivery: deliveryOf(o.shippingDetails) }))
    .filter(({ minor: m }) => Number.isSafeInteger(m) && m >= 100 && m <= 1_00_00_00_00)
    .sort((a, b) => a.minor + (a.delivery ?? 0) - b.minor - (b.delivery ?? 0));
  if (!name || !prices.length) return null;
  const out: PageProduct = { name, listMinor: prices[0].minor, ...(prices[0].delivery !== undefined && { deliveryMinor: prices[0].delivery }) };
  const c = codeOf(p);
  if (c) out.code = c;
  const r = list(p.aggregateRating).find(isObject);
  if (r) {
    const value = (number(r.ratingValue) * 5) / (number(r.bestRating ?? 5) || 5), n = number(r.ratingCount ?? r.reviewCount);
    if (value >= 1 && value <= 5 && Number.isSafeInteger(n) && n > 0) Object.assign(out, { rating: Math.round(value * 10) / 10, ratings: n });
  }
  return out;
}

/** What delivery within India costs by the store's published shipping data: the most any of its rates asks, since we don't
 *  know the shopper's place. Undefined when it doesn't say, or says it in a way we can't be sure of. */
export function deliveryOf(shipping: unknown): number | undefined {
  const rates: number[] = [];
  for (const s of list(shipping).slice(0, 50)) {
    if (!isObject(s)) return undefined;
    const countries = list(s.shippingDestination).filter(isObject).flatMap((d) => list(d.addressCountry)).map((c) => String(isObject(c) ? c.name : c).toUpperCase());
    if (countries.length && !countries.some((c) => c === "IN" || c === "IND" || c === "INDIA")) continue;
    const rate = list(s.shippingRate).find(isObject);
    const minor = rate && (rate.currency ?? "INR") === "INR" ? Math.round(number(rate.maxValue ?? rate.value) * 100) : NaN;
    if (!Number.isSafeInteger(minor) || minor < 0 || minor > 1_00_000_00) return undefined;
    rates.push(minor);
  }
  return rates.length ? Math.max(...rates) : undefined;
}

/** The code a maker gives a product, the same at every store. A GTIN must have a right check digit. */
export function codeOf(p: Record<string, unknown>): string | undefined {
  for (const k of ["gtin13", "gtin", "gtin12", "gtin14", "gtin8"]) {
    const d = String(p[k] ?? "").replace(/\s/g, "").padStart(14, "0");
    if (/^\d{14}$/.test(d) && !/^0+$/.test(d) && [...d].reduce((sum, x, i) => sum + Number(x) * (i % 2 ? 1 : 3), 0) % 10 === 0) return d;
  }
  const brand = (typeof p.brand === "object" && p.brand ? (p.brand as Json).name : p.brand), mpn = p.mpn;
  return typeof brand === "string" && typeof mpn === "string" && mpn.trim().length >= 4 && brand.trim() ? `${brand} ${mpn}`.toLowerCase().replace(/\s+/g, " ").trim().slice(0, 80) : undefined;
}

const unescape = (s: string) => s.replace(/&(amp|quot|#39|lt|gt);/g, (_, e: string) => ({ amp: "&", quot: '"', "#39": "'", lt: "<", gt: ">" })[e]!);
