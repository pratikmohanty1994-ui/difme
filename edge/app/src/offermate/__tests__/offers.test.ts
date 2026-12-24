// Live offers: what counts, and above all what must not. The texts follow the shape of real offer pages.
import { beforeEach, describe, expect, it } from "vitest";
import { bestWay, offersFor, toCheck } from "../best";
import { alike, kindOf, live, liveOffers, pageKey, startLive, track, trackedProducts, join } from "../live";
import type { Catalog, Offer } from "../model";
import { discount, offerLine } from "../money";
import { codeOf } from "../page";
import { collect, dateIn, lines, pageOffers, SELECTED, sbiTerms, SOURCES, terms } from "../offers";
import { seenProduct } from "../shell";
import { STORES } from "../stores";

const r = (n: number) => n * 100;
const NOW = Date.UTC(2026, 11, 24);

describe("an offer's words", () => {
  it("gives terms only when discount, cap and least order are stated", () => {
    expect(terms("10% instant discount up to ₹1,500 on orders of ₹5,000 and above")).toEqual({ pct: 10, capMinor: r(1500), minOrderMinor: r(5000) });
    expect(terms("10% instant discount on a Minimum Transaction Value of ₹4000 with Credit Cards. Max discount ₹500")).toEqual({ pct: 10, capMinor: r(500), minOrderMinor: r(4000) });
    expect(terms("Enjoy 20% off, up to INR3,000, when you spend INR10,000 or more.")).toEqual({ pct: 20, capMinor: r(3000), minOrderMinor: r(10000) });
    expect(terms("Flat INR 150 Off on orders above INR 1,499")).toEqual({ pct: 0, capMinor: r(150), minOrderMinor: r(1500) }); // above, not from
    expect(terms("5% Instant Discount Up to Rs. 4000 on Min Order Value: Rs.3000")).toEqual({ pct: 5, capMinor: r(4000), minOrderMinor: r(3000) });
  });
  it("says why it can't be counted", () => {
    const needs = (t: string) => terms(t)?.needs;
    expect(needs("10% off up to INR 1,000 on beauty")).toMatch(/least order/);
    expect(needs("10% off on orders above ₹500")).toMatch(/most it can take off/);
    expect(needs("Get up to ₹150 off on minimum spends of ₹700")).toMatch(/depends on the product/);
    expect(needs("5% cashback up to ₹500 on orders of ₹1,000 and above")).toMatch(/cashback/);
    expect(needs("10% off up to ₹500 on orders of ₹1,000 and above on selected products")).toBe(SELECTED);
    expect(needs("10% off up to ₹500 on orders of ₹1,000 and above for new users")).toMatch(/new customers/);
    expect(needs("10% off up to ₹500 on orders of ₹1,000 and above, valid on cards on American Express network")).toMatch(/American Express/);
    expect(needs("10% off up to ₹500 on orders of ₹1,000 and above. Applicable only on Saturdays.")).toMatch(/days of the week/);
    expect(needs("10% off up to ₹500 on orders of ₹1,000 and above. Not valid on RuPay credit card transactions done via UPI.")).toBeUndefined();
    expect(terms("10% off up to ₹500 on orders of ₹1,000 and above on credit card EMI transactions")?.emi).toBe(true);
    expect(terms("Earn 5X reward points on ₹1,000")).toBeNull();
  });
  it("reads the dates banks write, to the end of the day in India", () => {
    const end = Date.UTC(2026, 11, 31, 18, 29, 59, 999);
    for (const t of ["Valid Till: 31st December 2026", "Expires on December 31, 2026", "15 Nov - 31 Dec'26".split("- ")[1], "31 December 2026."]) expect(dateIn(t)).toBe(end);
    expect(dateIn("soon")).toBeUndefined();
  });
  it("takes a table with categories, a cap for each and bonuses that add up", () => {
    const page = lines(`<p>Summary</p><p>10% Instant Discount on the store's app</p><table><tr><td>Base Offers</td><td>Applicable Categories</td><td>Minimum Transaction Value (Rs)</td>
      <td>Maximum Discount per card EMI Trxn (Rs)</td><td>Maximum Discount per card (Rs)</td></tr><tr><td>15 Nov - 31 Dec'26</td><td>Mobiles</td><td>4990</td><td>750</td><td>1000</td></tr>
      <tr><td>Other Categories</td><td>4990</td><td>1000</td></tr></table><p>Bonus Offers</p><p>Additional Instant Discount of Rs 250 on a single transaction worth Rs 14,990 and above</p>
      <p>Additional Instant Discount of Rs 500 on a single transaction worth Rs 24,990 and above</p><p>base and bonus offers are additive in nature</p><p>Offer is applicable only on EMI transactions.</p>
      <p>Offers are valid for select products</p><p>Steps to avail this offer</p><p>Validity, excluding 21-27 Nov'26</p>`);
    const [mobiles, other] = sbiTerms(page, NOW);
    expect(mobiles).toMatchObject({ pct: 10, capMinor: r(750), minOrderMinor: r(4990), only: ["Mobiles"], emi: true, needs: SELECTED, bonus: [{ offMinor: r(250), minOrderMinor: r(14990) }, { offMinor: r(500), minOrderMinor: r(24990) }] });
    expect(other).toMatchObject({ capMinor: r(1000), except: ["Mobiles"] });
    expect(sbiTerms(page, Date.UTC(2026, 10, 22))[0].needs).toBe("Not on 21–27 Nov'26");
    const o = { ...mobiles, id: "x", store: "flipkart", bank: "SBI Card" } as Offer;
    expect([r(4000), r(5000), r(14990), r(70000)].map((p) => discount(o, p))).toEqual([0, r(500), r(1000), r(1500)]);
    expect(offerLine(o)).toBe("10% off up to ₹750 on ₹4,990+, and up to ₹750 more on bigger orders");
  });
});

describe("the banks' pages", () => {
  const axis = '<a href="/offers/zepto-offers/five">x</a><a href="/offers/hotel-offers/ten">y</a><a href="https://evil.example/offers/zepto-offers/z">z</a>';
  const detail = "<p>Valid Till: 31st December 2026</p><h2>About the Offer</h2><p>Share us on:</p><p>5% off up to ₹1,000 on orders of ₹2,500 and above on credit cards.</p><p>Terms &amp; Conditions</p>";
  it("follows only the store offers, keeps where each came from, and drops the ones that ended", async () => {
    const read = async (u: string) => (u === "https://www.axis.bank.in/offers" ? axis : u === "https://www.axis.bank.in/offers/zepto-offers/five" ? detail : Promise.reject(new Error("HTTP 503")));
    const feed = await collect(read, STORES, null, NOW);
    expect(feed.offers).toMatchObject([{ store: "zepto", bank: "Axis Bank", pct: 5, capMinor: r(1000), minOrderMinor: r(2500), source: { url: "https://www.axis.bank.in/offers/zepto-offers/five", seenAtMs: NOW } }]);
    expect(feed.sources.filter((s) => s.error)).toHaveLength(SOURCES.length - 1);
    // a bank that can't be read next time keeps what it had, until the offer's own end
    const down = async () => Promise.reject(new Error("offline"));
    expect((await collect(down, STORES, feed, NOW + 86_400_000)).offers).toHaveLength(1);
    expect((await collect(down, STORES, feed, Date.UTC(2027, 0, 1))).offers).toHaveLength(0);
  });
});

describe("a store's own page", () => {
  const url = "https://www.flipkart.com/x/p/itm1?pid=A1";
  it("reads its offer lines and leaves out other cards' rates", () => {
    const o = pageOffers([
      "Bank Offer 10% off on HDFC Bank Credit Card, up to ₹1,500 on orders of ₹5,000 and above T&C", "Bank Offer ₹1,250 off on ICICI Bank Credit Card", "5% off on Flipkart Axis Bank Credit Card up to ₹750",
      "10% off up to ₹1,000 on SBI Debit Cards", "Special price: get extra ₹3,000 off", { text: "x" }, "10% off with HDFC or ICICI cards up to ₹500",
    ], "flipkart", url, NOW);
    expect(o.map((x) => [x.bank, x.pct, x.capMinor, x.minOrderMinor, x.needs])).toEqual([
      ["HDFC Bank", 10, r(1500), r(5000), undefined], ["ICICI Bank", 0, r(1250), 0, undefined], ["Axis Bank", 5, r(750), 0, "Only for the Flipkart Axis card"], ["SBI Card", 10, r(1000), 0, "Only for debit cards"],
    ]);
  });
  it("takes a product from the shell only when it is believable", () => {
    expect(seenProduct({ step: "product", title: "A  phone", price: 19999, url, offers: ["x", 1], rating: 4.26, ratings: 1200 })).toMatchObject({ title: "A phone", listMinor: r(19999), offers: ["x"], rating: 4.3 });
    expect(seenProduct({ step: "product", title: "A phone", price: 19999, url, delivery: { shippingRate: { value: 49, currency: "INR" } } })).toMatchObject({ deliveryMinor: r(49) });
    for (const bad of [{ step: "cart" }, { step: "product", title: "A", price: 0, url }, { step: "product", title: "A", price: 5, url: "http://x" }, null]) expect(seenProduct(bad)).toBeNull();
  });
  it("trusts a GTIN with a right check digit, else brand and model number", () => {
    expect(codeOf({ gtin13: "4006381333931" })).toBe("04006381333931");
    expect(codeOf({ gtin13: "4006381333932", brand: { name: "Acme" }, mpn: "XB-900" })).toBe("acme xb-900");
    expect(codeOf({ mpn: "XB-900" })).toBeUndefined();
  });
});

describe("the best price with live offers", () => {
  const offer = (o: Partial<Offer>): Offer => ({ id: "o", store: "flipkart", bank: "SBI Card", pct: 10, capMinor: r(1000), minOrderMinor: r(4990), untilMs: Infinity, ...o });
  const p = { id: "p", name: "Phone", category: "Mobiles", store: "flipkart", listMinor: r(20000), kind: "phone" as const, url: "https://www.flipkart.com/x" };
  const cat = (offers: Offer[], emi = false): Catalog => ({ stores: STORES, products: [p], offers, emi, sample: true });
  it("never counts what may not apply, and lists it instead", () => {
    const emi = offer({ emi: true }), some = offer({ needs: SELECTED }), over = offer({ untilMs: 1 }), other = offer({ except: ["Mobiles"] }), elsewhere = offer({ page: "https://www.flipkart.com/y" }), example = offer({ example: true });
    expect(offersFor(p, [emi, some, over, other, elsewhere, example])).toEqual([]);
    expect(toCheck(p, [emi, some, over, elsewhere, example]).map((x) => x.why)).toEqual(["Only when you pay by card EMI", SELECTED]);
    expect(bestWay(p, cat([emi]), ["SBI Card"]).payMinor).toBe(r(20000));
    expect(bestWay(p, cat([emi], true), ["SBI Card"]).payMinor).toBe(r(19000));
    expect(bestWay(p, cat([emi], true), []).how).toBe("none"); // no partner takes instalments for someone else
  });
  it("counts a bank's selected-products offer once the store's page of the product shows that bank", () => {
    const some = offer({ needs: SELECTED, bonus: [{ offMinor: r(500), minOrderMinor: r(15000) }] }), page = offer({ id: "g", page: p.url });
    expect(bestWay(p, cat([some, page]), ["SBI Card"]).payMinor).toBe(r(18500));
  });
  it("takes the smallest cap when the category is unknown", () => {
    const mobiles = offer({ id: "a", only: ["Mobiles"], capMinor: r(750) }), rest = offer({ id: "b", except: ["Mobiles"] });
    expect(offersFor({ ...p, category: "Other" }, [mobiles, rest])).toEqual([mobiles]);
    expect(kindOf("Tempered glass for iPhone 17").category).toBe("Other");
    expect(kindOf("Apple iPhone 17 (256 GB)").category).toBe("Mobiles");
  });
});

describe("products the shopper follows", () => {
  beforeEach(async () => { localStorage.clear(); await startLive(); live.feed = null; });
  const see = (store: string, url: string, title: string, price: number, at: number, code?: string) => track({ url, title, listMinor: r(price), offers: [], code }, store, at);
  it("keeps one entry for a page and each price it had", () => {
    see("amazon", "https://www.amazon.in/Acme-Phone/dp/B0ABCDEFGH/ref=sr_1?x=1", "Acme Phone 5 256 GB", 70000, NOW);
    see("amazon", "https://www.amazon.in/dp/B0ABCDEFGH?tag=z", "Acme Phone 5 256 GB", 70000, NOW + 1);
    const t = see("amazon", "https://www.amazon.in/gp/product/B0ABCDEFGH", "Acme Phone 5 256 GB", 68000, NOW + 2);
    expect(live.tracked).toHaveLength(1);
    expect(t.prices.map((x) => x.minor)).toEqual([r(70000), r(68000)]);
    expect(pageKey("https://www.flipkart.com/a/p/itm1?pid=M1&lid=2")).toBe("https://www.flipkart.com/a/p/itm1?pid=M1");
  });
  it("compares the same product across stores by its code, or when the shopper says so", () => {
    const a = see("amazon", "https://www.amazon.in/dp/B0ABCDEFGH", "Acme Phone 5 256GB", 70000, NOW, "04006381333931"), b = see("croma", "https://www.croma.com/p/1", "Acme Phone 5", 69000, NOW + 1, "04006381333931");
    const c = see("flipkart", "https://www.flipkart.com/p/2", "ACME Phone 5 (256 GB)", 68000, NOW + 2);
    const models = () => new Map(trackedProducts().map((x) => [x.id, x.model]));
    expect(models().get(a.id)).toBe(models().get(b.id));
    expect(models().get(c.id)).not.toBe(models().get(a.id));
    expect(alike(a.name, c.name)).toBe(true);
    expect(alike("Acme Phone 5 128 GB", c.name)).toBe(false); // another size is another product
    join(a.id, c.id);
    expect(new Set(models().values()).size).toBe(1);
  });
  it("lets a store page's offers go after a day", () => {
    track({ url: "https://www.flipkart.com/p/3", title: "Acme", listMinor: r(9000), offers: ["10% off on HDFC Bank Credit Card up to ₹500"] }, "flipkart", NOW);
    expect(liveOffers(NOW + 1)).toHaveLength(1);
    expect(liveOffers(NOW + 86_400_001)).toHaveLength(0);
  });
});
