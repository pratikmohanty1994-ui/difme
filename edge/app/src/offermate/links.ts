// Product links pasted into search. Only https links to a store we support are taken; the store comes from the host
// (exact match, or a subdomain of it), never from text in the path or query, so a crafted link cannot pose as a store.
import type { Store, StoreId } from "./model";

export interface ParsedLink {
  store: StoreId;
  url: string;
  /** A readable guess at the product from the path, for the shopper to correct. */
  title: string;
}

export function looksLikeLink(text: string): boolean {
  return /^\s*(https?:\/\/|www\.)/i.test(text);
}

export function parseLink(text: string, stores: Store[]): ParsedLink | null {
  let u: URL;
  try {
    u = new URL(text.trim().replace(/^www\./i, "https://www."));
  } catch {
    return null;
  }
  if (u.protocol !== "https:" || u.username || u.password || u.port) return null;
  const host = u.hostname.toLowerCase();
  const store = stores.find((s) => s.hosts.some((h) => host === h || host.endsWith("." + h)));
  if (!store) return null;
  u.hash = "";
  return { store: store.id, url: u.toString(), title: titleFrom(u.pathname) };
}

/** "/Samsung-Galaxy-S25-256GB/dp/B0X" → "Samsung Galaxy S25 256GB" */
function titleFrom(path: string): string {
  const parts = path.split("/").map((p) => safeDecode(p)).filter((p) => p.length > 3 && /[a-z]/i.test(p) && !/^(dp|p|s|search|buy|product)$/i.test(p));
  const best = parts.sort((a, b) => b.length - a.length)[0] ?? "";
  return best.replace(/[-_+]+/g, " ").replace(/\s+/g, " ").trim().slice(0, 80);
}

function safeDecode(s: string): string {
  try {
    return decodeURIComponent(s);
  } catch {
    return s;
  }
}
