// Rupee formatting and the offer arithmetic, in integer paise. The service is the authority on a quote; the app uses
// the same rule only to rank offers before asking for one.
import type { Offer } from "./model";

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

/** OfferMate's fee: 10 % of the discount, at least ₹49. */
export const FEE_PCT = 10, FEE_MIN_MINOR = 4_900;
/** The cardholder's earning: 30 % of the discount. */
export const EARN_PCT = 30;

export interface Split {
  discountMinor: number;
  feeMinor: number;
  earnMinor: number;
  /** What the shopper saves against the list price (never negative: an offer that saves nothing is not offered). */
  saveMinor: number;
  /** What the shopper pays into escrow. */
  payMinor: number;
  /** What the cardholder pays the store (list price less the bank's discount). */
  cardholderPaysMinor: number;
}

/** How one order's bank discount is shared: OfferMate's fee, the cardholder's earning, the shopper's saving. */
export function split(offer: Offer, listMinor: number): Split | null {
  const d = discount(offer, listMinor);
  if (d <= 0) return null;
  const fee = Math.max(FEE_MIN_MINOR, Math.round((d * FEE_PCT) / 100));
  const earn = Math.round((d * EARN_PCT) / 100);
  const save = d - fee - earn;
  if (save <= 0) return null;
  return { discountMinor: d, feeMinor: fee, earnMinor: earn, saveMinor: save, payMinor: listMinor - save, cardholderPaysMinor: listMinor - d };
}

/** The offer that saves the shopper the most (ties: the lower minimum order), or null when none saves anything. */
export function bestOffer(offers: Offer[], listMinor: number): Offer | null {
  let best: Offer | null = null;
  let bestSave = 0;
  for (const o of offers) {
    const s = split(o, listMinor)?.saveMinor ?? 0;
    if (s <= 0) continue;
    if (!best || s > bestSave || (s === bestSave && o.minOrderMinor < best.minOrderMinor)) {
      best = o;
      bestSave = s;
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
