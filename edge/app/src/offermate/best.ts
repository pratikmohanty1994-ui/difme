// The best way to buy, worked out on the phone: every listing of a product at every store, every coupon and bank offer
// that may be combined there, and what the shopper asked for besides price (rating, how many people rated it, a price
// limit). It tries each combination the store allows and keeps the cheapest; nothing leaves the phone.
import type { Booked, Catalog, Coupon, Offer, Product } from "./model";
import { discount, exchangeBounds, rupees } from "./money";
import { SELECTED } from "./offers";
import { noPartner, selfOnly } from "./bookings";

export interface Criteria {
  text?: string;
  /** The least trusted rating (see `trusted`), out of 5. */
  minRating?: number;
  minRatings?: number;
  /** The most the shopper would pay, all in. */
  maxPayMinor?: number;
  sort?: "price" | "rating";
}

/** Words a bank uses for what our catalogue calls a category; an unknown category matches nothing for sure. */
const inCategory = (category: string, names: string[]) => names.some((x) => {
  const a = x.toLowerCase(), b = category.toLowerCase();
  return a.includes(b) || b.includes(a) || (/kitchen|furniture|home/.test(a) && b === "home");
});

/** The bank offers that surely apply to this product: its store's, understood in full, and for this product's page if
 *  they were read on one. */
export function offersFor(p: Pick<Product, "store" | "category" | "url" | "example">, offers: Offer[], emi = false, now = Date.now()): Offer[] {
  const here = offers.filter((o) => o.store === p.store && !!o.example === !!p.example && (!o.page || o.page === p.url) && (o.untilMs ?? Infinity) >= now);
  const shown = new Set(here.filter((o) => o.page && !o.needs).map((o) => `${o.bank}|${!!o.emi}`));
  const known = p.category !== "Other";
  return here.filter((o) => {
    if (o.emi && !emi) return false;
    if (o.needs && !(o.needs === SELECTED && shown.has(`${o.bank}|${!!o.emi}`))) return false;
    // a category we don't know counts only the least of the bank's rows
    if (!known && (o.only || o.except)) return !here.some((x) => x !== o && x.bank === o.bank && x.source?.url === o.source?.url && (x.capMinor < o.capMinor || (x.capMinor === o.capMinor && x.id < o.id)));
    return !(o.only && !inCategory(p.category, o.only)) && !(o.except && inCategory(p.category, o.except));
  });
}

/** Offers at the product's store that were not counted, with the reason, the biggest first. */
export function toCheck(p: Product, offers: Offer[], emi = false, now = Date.now()): { offer: Offer; why: string }[] {
  const counted = new Set(offersFor(p, offers, emi, now));
  return offers.filter((o) => o.store === p.store && !!o.example === !!p.example && !counted.has(o) && (!o.page || o.page === p.url) && (o.untilMs ?? Infinity) >= now && o.minOrderMinor <= p.listMinor)
    .filter((o) => o.needs || o.emi).map((offer) => ({ offer, why: [offer.needs, offer.emi && "Only when you pay by card EMI"].filter(Boolean).join(". ") }))
    .sort((a, b) => discount(b.offer, p.listMinor) - discount(a.offer, p.listMinor));
}

/** One listing bought the cheapest way: what comes off, and what the shopper pays (at most, when partners bid). */
export interface Best {
  product: Product;
  /** For the product; what the store charges for delivery comes on top (`landed`). */
  payMinor: number;
  saveMinor: number;
  coupon?: Coupon;
  couponMinor: number;
  offer?: Offer;
  /** own: the shopper holds the offer's card; partner: a buying partner does; none: a coupon alone, or the plain price. */
  how: "own" | "partner" | "none";
}

/** What it comes to at the shopper's door, as far as the store says: listings are ranked by this. */
export const landed = (b: Best): number => b.payMinor + (b.product.deliveryMinor ?? 0);

/** One product: the best listing first, then the same thing at other stores. */
export interface Compared {
  key: string;
  best: Best;
  others: Best[];
}

const PRIOR = 3.8, PRIOR_WEIGHT = 50;

/** A rating pulled towards an ordinary 3.8 while few people gave one: 5.0 from three people is not better than 4.4 from 9,000. */
export function trusted(p: Pick<Product, "rating" | "ratings">): number {
  const n = p.rating === undefined ? 0 : p.ratings ?? 0;
  return (PRIOR * PRIOR_WEIGHT + (p.rating ?? 0) * n) / (PRIOR_WEIGHT + n);
}

export function couponOff(c: Coupon, listMinor: number, category: string): number {
  if (listMinor < c.minOrderMinor || (c.category && c.category !== category)) return 0;
  return Math.min(c.capMinor, c.pct ? Math.floor((listMinor * c.pct) / 100) : c.capMinor, listMinor);
}

/** Why a coupon isn't the one used, in a few words. */
export function whyNotCoupon(c: Coupon, listMinor: number, category: string): string {
  if (c.category && c.category !== category) return `only for ${c.category}`;
  if (listMinor < c.minOrderMinor) return `from ${rupees(c.minOrderMinor)}`;
  return c.withBankOffer ? "saves less" : "not with a bank offer";
}

export function bestWay(p: Product, catalog: Catalog, banks: string[], now = Date.now()): Best {
  const b = p.booking as Partial<Booked> | undefined, alone = !!b && (selfOnly(p.booking!) || (!!b.date && !!noPartner(b as Booked, now)));
  const offers = offersFor(p, catalog.offers, catalog.emi);
  let best: Best = { product: p, payMinor: p.listMinor, saveMinor: 0, couponMinor: 0, how: "none" };
  const consider = (b: Omit<Best, "product" | "saveMinor">) => {
    if (b.payMinor < best.payMinor) best = { ...b, product: p, saveMinor: p.listMinor - b.payMinor };
  };
  for (const coupon of [undefined, ...(catalog.coupons ?? []).filter((c) => c.store === p.store && !!c.example === !!p.example)]) {
    const couponMinor = coupon ? couponOff(coupon, p.listMinor, p.category) : 0;
    if (coupon && !couponMinor) continue;
    const price = p.listMinor - couponMinor;
    if (coupon) consider({ payMinor: price, coupon, couponMinor, how: "none" });
    if (coupon && !coupon.withBankOffer) continue;
    for (const offer of offers) {
      const own = banks.includes(offer.bank);
      if (!own && (offer.emi || alone)) continue;            // a partner won't take instalments for someone else
      const pay = own ? price - discount(offer, price) : exchangeBounds(offer, price)?.payAtMostMinor;
      if (pay !== undefined && pay < price) consider({ payMinor: pay, coupon, couponMinor, offer, how: own ? "own" : "partner" });
    }
  }
  return best;
}

/** How many of the words a person typed are in the product's name, category or kind. */
export function matches(p: Product, text: string): number {
  const hay = `${p.name} ${p.category} ${p.kind}`.toLowerCase();
  return text.toLowerCase().split(/[^\p{L}\p{N}]+/u).filter((w) => w.length >= 3 && (hay.includes(w) || hay.includes(w.replace(/s$/, "")))).length;
}

export function compare(catalog: Catalog, banks: string[], c: Criteria = {}): Compared[] {
  const groups = new Map<string, Best[]>();
  const text = c.text?.trim() ?? "";
  const most = text ? Math.max(0, ...catalog.products.map((p) => (p.booking || p.bill ? 0 : matches(p, text)))) : 0;
  if (text && !most) return [];
  for (const p of catalog.products) {
    if (p.booking || p.bill) continue;                                 // its price needs a day: the concierge compares those
    if (text && matches(p, text) < most) continue;
    if (c.minRating && trusted(p) < c.minRating) continue;
    if (c.minRatings && (p.ratings ?? 0) < c.minRatings) continue;
    const b = bestWay(p, catalog, banks);
    if (c.maxPayMinor && landed(b) > c.maxPayMinor) continue;
    const key = p.model ?? p.id;
    groups.set(key, [...(groups.get(key) ?? []), b]);
  }
  const byPrice = (x: Best, y: Best) => landed(x) - landed(y) || trusted(y.product) - trusted(x.product);
  const byRating = (x: Best, y: Best) => trusted(y.product) - trusted(x.product) || landed(x) - landed(y);
  return [...groups].map(([key, all]) => {
    const [best, ...others] = all.sort(byPrice);
    return { key, best, others };
  }).sort((x, y) => (c.sort === "rating" ? byRating : byPrice)(x.best, y.best));
}
