// Rupee formatting and the offer arithmetic, in integer paise. The exchange is the authority on a deal; the app uses
// the same identity only to explain one.
import type { Offer, Split } from "./model";

const INR = new Intl.NumberFormat("en-IN", { style: "currency", currency: "INR", maximumFractionDigits: 0 });
const INR2 = new Intl.NumberFormat("en-IN", { style: "currency", currency: "INR", minimumFractionDigits: 2, maximumFractionDigits: 2 });

/** ₹69,999 — whole rupees when the amount is whole, else with paise. */
export function rupees(minor: number): string {
  return minor % 100 === 0 ? INR.format(minor / 100) : INR2.format(minor / 100);
}

/** The discount an offer gives on an order of `listMinor`: 0 below the minimum, never above the cap. */
export function discount(offer: Offer, listMinor: number): number {
  if (!Number.isSafeInteger(listMinor) || listMinor < offer.minOrderMinor) return 0;
  return Math.min(offer.capMinor, Math.floor((listMinor * offer.pct) / 100));
}

/** OfferMate's fee F on an exchange order: 10 % of the discount, at least ₹49 (offermate-svc sets it on the intent). */
export const FEE_PCT = 10, FEE_MIN_MINOR = 4_900;
/** The share of the pool (discount less fee) the shopper keeps at least: the agent caps the partners' yield there. */
export const MIN_SAVE_SHARE_PCT = 25;

export function fee(discountMinor: number): number {
  return Math.max(FEE_MIN_MINOR, Math.round((discountMinor * FEE_PCT) / 100));
}

/** The exchange route's bounds: the most yield partners may ask, so the shopper pays at most `payAtMostMinor`. */
export function exchangeBounds(offer: Offer, listMinor: number): { discountMinor: number; feeMinor: number; maxYieldMinor: number; payAtMostMinor: number; saveAtLeastMinor: number } | null {
  const d = discount(offer, listMinor);
  const f = fee(d);
  const pool = d - f;
  if (pool <= 0) return null;
  const keep = Math.ceil((pool * MIN_SAVE_SHARE_PCT) / 100);
  return { discountMinor: d, feeMinor: f, maxYieldMinor: pool - keep, payAtMostMinor: listMinor - keep, saveAtLeastMinor: keep };
}

/** A = P − d, B = A + Y + F, S = P − B (verticals/fr01-buy/vertical.yaml). */
export function splitOf(listMinor: number, discountMinor: number, yieldMinor: number, feeMinor: number): Split {
  const a = listMinor - discountMinor;
  const b = a + yieldMinor + feeMinor;
  return { listMinor, discountMinor, aMinor: a, yieldMinor, feeMinor, bMinor: b, buyerSavesMinor: listMinor - b };
}

/** The offer of `offers` that gives the largest discount at this price (ties: the lower minimum), or null. */
export function bestOffer(offers: Offer[], listMinor: number): Offer | null {
  let best: Offer | null = null;
  let bestD = 0;
  for (const o of offers) {
    const d = discount(o, listMinor);
    if (d <= 0) continue;
    if (!best || d > bestD || (d === bestD && o.minOrderMinor < best.minOrderMinor)) {
      best = o;
      bestD = d;
    }
  }
  return best;
}

/** "10% off up to ₹5,000 on ₹15,000+" */
export function offerLine(o: Offer): string {
  return `${o.pct}% off up to ${rupees(o.capMinor)} on ${rupees(o.minOrderMinor)}+`;
}

/** Rupees typed by a person ("69,999" or "69999.50") to paise; null when it is not a sensible price. */
export function parseRupees(text: string): number | null {
  const t = text.replace(/[₹,\s]/g, "");
  if (!/^\d{1,9}(\.\d{1,2})?$/.test(t)) return null;
  const [whole, frac = ""] = t.split(".");
  const minor = Number(whole) * 100 + Number(frac.padEnd(2, "0"));
  return minor > 0 ? minor : null;
}
