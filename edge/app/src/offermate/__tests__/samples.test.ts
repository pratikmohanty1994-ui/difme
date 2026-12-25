// The simulated banks and stores (services/scheme-sim/internal/samplemarket) as the offer feed reads them: their pages are
// kept in testdata by that package's own test, so a change on either side shows here.
import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { inCluster, SAMPLE_BANKS, SAMPLE_FEEDS, SAMPLE_STORES } from "../../../scripts/sample-sources";
import { collectStores, paise, rows } from "../../../scripts/store-feeds";
import { collect } from "../offers";
import { politeReader } from "../robots";

const NOW = Date.UTC(2026, 11, 10, 6);
const asked: string[] = [];
const site = (async (u: URL) => {
  asked.push(u.toString());
  try {
    return new Response(readFileSync(`../../services/scheme-sim/internal/samplemarket/testdata/${u.hostname.split(".")[0]}${u.pathname.replaceAll("/", "_")}`, "utf8"));
  } catch {
    return new Response("", { status: 404 });
  }
}) as unknown as typeof fetch;
const reader = () => politeReader([...SAMPLE_BANKS, ...SAMPLE_FEEDS].map((s) => new URL(s.url).hostname), "test", inCluster("http://{host}.sample-market.svc:8080", site));

describe("the simulated banks", () => {
  it("are read in each shape, without the offers that ended and without the bank that refuses", async () => {
    const feed = await collect(reader(), SAMPLE_STORES, null, NOW, SAMPLE_BANKS);
    expect(feed.offers.map((o) => [o.bank, o.store, o.pct, o.capMinor, o.minOrderMinor]).sort()).toEqual([
      ["Sample Bank North", "harbour", 15, 25_000, 80_000], ["Sample Bank North", "maple", expect.any(Number), 30_000, 100_000],
      ["Sample Bank South", "maple", 5, 50_000, 50_000], ["Sample Bank South", "quartz", 8, 40_000, 150_000]]);
    expect(feed.offers.every((o) => o.source!.url.startsWith("https://") && o.untilMs! >= NOW && !o.needs)).toBe(true);
    expect(feed.sources.find((s) => s.bank === "Sample Bank West")).toMatchObject({ offers: 0, error: expect.stringContaining("robots.txt") });
    expect(asked.filter((u) => u.includes("west-bank"))).toEqual(["http://west-bank-sim.sample-market.svc:8080/robots.txt"]);
    expect(() => inCluster("http://{host}.x", site)("https://bank.example/")).toThrow("Not a sample site");
  });
});

describe("the simulated stores' feeds", () => {
  it("give prices, delivery and the codes that still run, from JSON and from spreadsheets", async () => {
    const [maple, harbour, cedar, quartz] = await collectStores(reader(), SAMPLE_FEEDS, undefined, NOW);
    expect(maple.products.map((p) => p.id)).toEqual(["maple-kettle", "maple-headset", "maple-shoe"]);
    expect(maple.products[0]).toMatchObject({ category: "Home", kind: "home", model: "kettle-15", deliveryMinor: 4_900, rating: 4.2, ratings: 318, url: "https://maple-sim.difme.local/p/maple-kettle" });
    expect(maple.coupons).toEqual([{ code: "MAPLE100", capMinor: 10_000, minOrderMinor: 99_900, withBankOffer: true, untilMs: Date.UTC(2026, 11, 12, 18, 30) - 1 }]);
    expect(harbour.products.map((p) => [p.id, p.deliveryMinor])).toEqual([["harbour-kettle", 9_900], ["harbour-watch", 0]]);
    expect(harbour.coupons[0]).toMatchObject({ code: "DOCK10", pct: 10, capMinor: 30_000, minOrderMinor: 150_000, withBankOffer: true });
    expect([cedar.products, cedar.error]).toEqual([[], expect.stringContaining("robots.txt")]);
    expect(quartz.products).toHaveLength(2);
  });

  it("keep what they gave last time, with its time, when they can't be read", async () => {
    const last = await collectStores(reader(), SAMPLE_FEEDS, undefined, NOW);
    const down = await collectStores(async () => { throw new Error("down"); }, SAMPLE_FEEDS, last, NOW + 30 * 86_400_000);
    expect(down[0]).toMatchObject({ store: "maple", seenAtMs: NOW, error: "down", coupons: [] });
    expect(down[0].products).toEqual(last[0].products);
  });

  it("read amounts and rows exactly or not at all", () => {
    expect(["₹1,24,999", "Rs. 99.5", "1499.00", "INR 5"].map(paise)).toEqual([12_499_900, 9_950, 149_900, 500]);
    for (const t of ["", undefined, "₹10 ₹20", "about 500", "1.234.5", "-5"]) expect(paise(t)).toBeNaN();
    expect(rows('\uFEFFA,B\r\n"x, ""y""",2\r\nshort\r\n')).toEqual([{ A: 'x, "y"', B: "2" }]);
    expect(() => rows('A\n"open')).toThrow("inside a quote");
  });
});
