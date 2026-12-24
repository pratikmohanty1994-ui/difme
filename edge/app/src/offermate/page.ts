// A product page the shopper opened by its link, read on their phone. Stores publish what a page sells as schema.org
// data (JSON-LD) for search engines; only that is read: the name, the price in rupees, the rating and how many gave it.
// The page is fetched by the shell (src-tauri/src/page.rs), once per tap, without the shopper's cookies, and only where
// the store's robots.txt allows it. The page is data: none of it is run or shown as markup.
import { invoke, isTauri } from "@tauri-apps/api/core";

export interface PageProduct {
  name: string;
  listMinor: number;
  rating?: number;
  ratings?: number;
}

export const canReadPages = (): boolean => isTauri();

/** Null when the store does not allow it, or its page does not say. */
export async function readPage(url: string): Promise<PageProduct | null> {
  return productIn(await invoke<string>("read_page", { url }));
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
    .map((o) => Math.round(number(o.price ?? o.lowPrice) * 100)).filter((m) => Number.isSafeInteger(m) && m >= 100 && m <= 1_00_00_00_00);
  if (!name || !prices.length) return null;
  const out: PageProduct = { name, listMinor: Math.min(...prices) };
  const r = list(p.aggregateRating).find(isObject);
  if (r) {
    const value = (number(r.ratingValue) * 5) / (number(r.bestRating ?? 5) || 5), n = number(r.ratingCount ?? r.reviewCount);
    if (value >= 1 && value <= 5 && Number.isSafeInteger(n) && n > 0) Object.assign(out, { rating: Math.round(value * 10) / 10, ratings: n });
  }
  return out;
}

const unescape = (s: string) => s.replace(/&(amp|quot|#39|lt|gt);/g, (_, e: string) => ({ amp: "&", quot: '"', "#39": "'", lt: "<", gt: ">" })[e]!);
