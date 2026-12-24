// The comparison finds the cheapest combination each store allows, among the products that meet the conditions; the
// page reader takes only a page's own product data.
import { describe, expect, it } from "vitest";
import { bestWay, compare, landed, trusted } from "../best";
import { productIn } from "../page";
import type { Catalog, Coupon, Offer, Product } from "../model";

const product = (id: string, store: string, rupees: number, more: Partial<Product> = {}): Product => ({ id, name: "Kettle", category: "Home", store, listMinor: rupees * 100, kind: "home", ...more });
const offer = (id: string, store: string, bank: string, pct: number, cap: number): Offer => ({ id, store, bank, pct, capMinor: cap * 100, minOrderMinor: 0 });
const coupon = (id: string, store: string, cap: number, withBankOffer: boolean, more: Partial<Coupon> = {}): Coupon => ({ id, store, code: id.toUpperCase(), capMinor: cap * 100, minOrderMinor: 0, withBankOffer, ...more });
const catalog = (c: Partial<Catalog>): Catalog => ({ stores: [], offers: [], products: [], sample: true, ...c });

/** Every combination tried one by one, as a check on bestWay. */
function brute(p: Product, c: Catalog, banks: string[]): number {
  let least = p.listMinor;
  for (const k of [null, ...(c.coupons ?? [])]) for (const o of [null, ...c.offers]) {
    if ((k && k.store !== p.store) || (o && o.store !== p.store) || (k && o && !k.withBankOffer)) continue;
    const off = !k || p.listMinor < k.minOrderMinor ? 0 : Math.min(k.capMinor, k.pct ? Math.floor((p.listMinor * k.pct) / 100) : k.capMinor, p.listMinor);
    const price = p.listMinor - off;
    const d = !o || price < o.minOrderMinor ? 0 : Math.min(o.capMinor, Math.floor((price * o.pct) / 100));
    const keep = !o || banks.includes(o.bank) ? d : d - Math.max(4_900, Math.round(d / 10)) - Math.ceil(d / 2) > 0 ? Math.ceil(d / 2) : 0;
    least = Math.min(least, price - keep);
  }
  return least;
}

describe("the best way to buy", () => {
  it("is the cheapest of every allowed combination", () => {
    let seed = 7;
    const rnd = (n: number) => (seed = (seed * 48271) % 2147483647) % n;
    for (let i = 0; i < 400; i++) {
      const c = catalog({
        offers: Array.from({ length: rnd(4) }, (_, k) => ({ ...offer(`o${k}`, rnd(2) ? "a" : "b", ["X", "Y", "Z"][rnd(3)], 1 + rnd(30), 50 + rnd(3000)), minOrderMinor: rnd(9000) * 100 })),
        coupons: Array.from({ length: rnd(4) }, (_, k) => coupon(`c${k}`, rnd(2) ? "a" : "b", 50 + rnd(1500), !!rnd(2), { minOrderMinor: rnd(9000) * 100, ...(rnd(2) ? { pct: 1 + rnd(40) } : {}) })),
      });
      const p = product("p", "a", 500 + rnd(20_000)), banks = rnd(2) ? ["X"] : [];
      const w = bestWay(p, c, banks);
      expect(w.payMinor).toBe(brute(p, c, banks));
      expect(w.saveMinor).toBe(p.listMinor - w.payMinor);
    }
  });

  it("combines a coupon with a bank offer only where the store does", () => {
    const p = product("p", "a", 10_000), offers = [offer("o", "a", "X", 10, 5_000)];
    expect(bestWay(p, catalog({ offers, coupons: [coupon("k", "a", 800, true)] }), ["X"])).toMatchObject({ payMinor: 8_280_00, how: "own", couponMinor: 800_00 });
    expect(bestWay(p, catalog({ offers, coupons: [coupon("k", "a", 800, false)] }), ["X"])).toMatchObject({ payMinor: 9_000_00, how: "own", couponMinor: 0 });
    expect(bestWay(p, catalog({ offers, coupons: [coupon("k", "a", 800, false)] }), [])).toMatchObject({ payMinor: 9_200_00, how: "none", couponMinor: 800_00 });
  });

  it("puts one product's stores together and keeps to the conditions", () => {
    const products = [
      product("dear", "a", 3_000, { model: "k1", rating: 4.5, ratings: 9_000 }), product("cheap", "b", 2_800, { model: "k1", rating: 4.4, ratings: 700 }),
      product("hyped", "b", 900, { rating: 5, ratings: 3 }), product("unrated", "a", 500),
    ];
    const c = catalog({ products });
    expect(compare(c, [])).toHaveLength(3);
    const [k1] = compare(c, [], { minRating: 4 });
    expect(compare(c, [], { minRating: 4 })).toHaveLength(1);
    expect([k1.best.product.id, ...k1.others.map((o) => o.product.id)]).toEqual(["cheap", "dear"]);
    expect(compare(c, [], { minRatings: 1_000 }).map((g) => g.best.product.id)).toEqual(["dear"]);
    expect(compare(c, [], { maxPayMinor: 1_000_00 }).map((g) => g.best.product.id)).toEqual(["unrated", "hyped"]);
    expect(compare(c, [], { sort: "rating" })[0].key).toBe("k1");
    expect(compare(c, [], { text: "zebra" })).toEqual([]);
    expect(trusted({ rating: 5, ratings: 3 })).toBeLessThan(trusted({ rating: 4.4, ratings: 700 }));
  });
});

describe("delivery", () => {
  it("decides which store is cheapest and counts towards the most the shopper would pay", () => {
    const c = catalog({ products: [product("near", "a", 1_000, { model: "k", deliveryMinor: 99_00 }), product("free", "b", 1_050, { model: "k", deliveryMinor: 0 })] });
    const [g] = compare(c, []);
    expect([g.best.product.id, g.best.payMinor, landed(g.best), landed(g.others[0])]).toEqual(["free", 1_050_00, 1_050_00, 1_099_00]);
    expect(compare(c, [], { maxPayMinor: 1_060_00 })[0].others).toEqual([]);
  });
});

describe("a store's page", () => {
  const page = (...data: unknown[]) => `<html>${data.map((d) => `<script type="application/ld+json">${typeof d === "string" ? d : JSON.stringify(d)}</script>`).join("")}</html>`;
  const item = { "@type": "Product", name: "Kettle &amp; lid", offers: { "@type": "Offer", price: "2,499.50", priceCurrency: "INR" }, aggregateRating: { ratingValue: "4.36", ratingCount: "1,204" } };

  it("gives the name, price and rating it publishes", () => {
    expect(productIn(page("{broken", { "@context": "https://schema.org", "@graph": [{ "@type": "WebPage" }, item] }))).toEqual({ name: "Kettle & lid", listMinor: 2_499_50, rating: 4.4, ratings: 1204 });
    expect(productIn(page([{ ...item, "@type": ["Product", "Thing"], aggregateRating: { ratingValue: 8, bestRating: 10, reviewCount: 5 }, offers: { "@type": "AggregateOffer", lowPrice: 100, priceCurrency: "INR" } }]))).toMatchObject({ listMinor: 100_00, rating: 4, ratings: 5 });
  });

  it("gives what delivery in India costs, at the most, or nothing when it isn't sure", () => {
    const ship = (value: unknown, country?: string, currency = "INR") => ({ "@type": "OfferShippingDetails", shippingRate: { "@type": "MonetaryAmount", value, currency },
      ...(country && { shippingDestination: { "@type": "DefinedRegion", addressCountry: country } }) });
    const of = (shippingDetails: unknown) => productIn(page({ ...item, offers: { ...item.offers, shippingDetails } }))?.deliveryMinor;
    expect(of(ship("0"))).toBe(0);
    expect(of([ship(40, "IN"), ship(99.5, "IN"), ship(2_000, "US")])).toBe(99_50);
    for (const unsure of [undefined, [], ship(5, "US"), ship(5, "IN", "USD"), ship("varies"), [ship(0), ship(-1)], "free"]) expect(of(unsure)).toBeUndefined();
    // two sellers: the one that is cheaper at the door
    expect(productIn(page({ ...item, offers: [{ price: 100, shippingDetails: ship(60) }, { price: 120, shippingDetails: ship(0) }] }))).toMatchObject({ listMinor: 120_00, deliveryMinor: 0 });
  });

  it("gives nothing it can't be sure of", () => {
    for (const offers of [undefined, { price: 10, priceCurrency: "USD" }, { price: "call us" }, { price: -5 }, { price: 20, availability: "https://schema.org/OutOfStock" }])
      expect(productIn(page({ ...item, offers }))).toBeNull();
    expect(productIn(page({ ...item, aggregateRating: { ratingValue: 9, ratingCount: 10 } }))).toEqual({ name: "Kettle & lid", listMinor: 2_499_50 });
    expect(productIn("<html>Price ₹10</html>")).toBeNull();
  });
});
