// The best way to buy, worked out on the phone: every listing of a product at every store, every coupon and bank offer
// that may be combined there, and what the shopper asked for besides price (rating, how many people rated it, a price
// limit). It tries each combination the store allows and keeps the cheapest; nothing leaves the phone.
import type { Catalog, Coupon, Offer, Product } from "./model";
import { discount, exchangeBounds } from "./money";

export interface Criteria {
  text?: string;
  /** The least trusted rating (see `trusted`), out of 5. */
  minRating?: number;
  minRatings?: number;
  /** The most the shopper would pay, all in. */
  maxPayMinor?: number;
  sort?: "price" | "rating";
}

/** One listing bought the cheapest way: what comes off, and what the shopper pays (at most, when partners bid). */
export interface Best {
  product: Product;
  payMinor: number;
  saveMinor: number;
  coupon?: Coupon;
  couponMinor: number;
  offer?: Offer;
  /** own: the shopper holds the offer's card; partner: a buying partner does; none: a coupon alone, or the plain price. */
  how: "own" | "partner" | "none";
}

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

export function bestWay(p: Product, catalog: Catalog, banks: string[]): Best {
  const offers = catalog.offers.filter((o) => o.store === p.store);
  let best: Best = { product: p, payMinor: p.listMinor, saveMinor: 0, couponMinor: 0, how: "none" };
  const consider = (b: Omit<Best, "product" | "saveMinor">) => {
    if (b.payMinor < best.payMinor) best = { ...b, product: p, saveMinor: p.listMinor - b.payMinor };
  };
  for (const coupon of [undefined, ...(catalog.coupons ?? []).filter((c) => c.store === p.store)]) {
    const couponMinor = coupon ? couponOff(coupon, p.listMinor, p.category) : 0;
    if (coupon && !couponMinor) continue;
    const price = p.listMinor - couponMinor;
    if (coupon) consider({ payMinor: price, coupon, couponMinor, how: "none" });
    if (coupon && !coupon.withBankOffer) continue;
    for (const offer of offers) {
      const own = banks.includes(offer.bank);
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
  const most = text ? Math.max(0, ...catalog.products.map((p) => matches(p, text))) : 0;
  if (text && !most) return [];
  for (const p of catalog.products) {
    if (text && matches(p, text) < most) continue;
    if (c.minRating && trusted(p) < c.minRating) continue;
    if (c.minRatings && (p.ratings ?? 0) < c.minRatings) continue;
    const b = bestWay(p, catalog, banks);
    if (c.maxPayMinor && b.payMinor > c.maxPayMinor) continue;
    const key = p.model ?? p.id;
    groups.set(key, [...(groups.get(key) ?? []), b]);
  }
  const byPrice = (x: Best, y: Best) => x.payMinor - y.payMinor || trusted(y.product) - trusted(x.product);
  const byRating = (x: Best, y: Best) => trusted(y.product) - trusted(x.product) || x.payMinor - y.payMinor;
  return [...groups].map(([key, all]) => {
    const [best, ...others] = all.sort(byPrice);
    return { key, best, others };
  }).sort((x, y) => (c.sort === "rating" ? byRating : byPrice)(x.best, y.best));
}
