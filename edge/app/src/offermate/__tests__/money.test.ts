import { describe, expect, it } from "vitest";
import { bestOffer, discount, exchangeBounds, fee, offerLine, parseRupees, rupees, splitOf } from "../money";
import type { Offer } from "../model";

const o = (id: string, pct: number, cap: number, min: number): Offer => ({ id, store: "flipkart", bank: id, pct, capMinor: cap * 100, minOrderMinor: min * 100 });
const HDFC = o("HDFC", 10, 5000, 15000), ICICI = o("ICICI", 10, 4500, 10000);

describe("offer arithmetic (paise)", () => {
  it("gives nothing below the minimum and never more than the cap", () => {
    expect(discount(HDFC, 14_999_00)).toBe(0);
    expect(discount(HDFC, 20_000_00)).toBe(2_000_00);
    expect(discount(HDFC, 69_999_00)).toBe(5_000_00);
    expect(discount(HDFC, Number.NaN)).toBe(0);
  });

  it("bounds the exchange route: 10% fee (at least ₹49), partners' yield capped so the shopper keeps a quarter of the pool", () => {
    expect(exchangeBounds(HDFC, 69_999_00)).toEqual({
      discountMinor: 5_000_00, feeMinor: 500_00, maxYieldMinor: 3_375_00, payAtMostMinor: 68_874_00, saveAtLeastMinor: 1_125_00,
    });
    const small = exchangeBounds(o("x", 10, 250, 999), 1_899_00)!;
    expect(small.feeMinor).toBe(fee(189_90)); // the minimum fee, ₹49
    expect(fee(189_90)).toBe(49_00);
    expect(small.discountMinor - small.feeMinor - small.maxYieldMinor).toBe(small.saveAtLeastMinor);
    expect(small.saveAtLeastMinor).toBe(35_23); // ceil(25% of ₹140.90)
  });

  it("offers no exchange route when the fee would eat the discount", () => {
    expect(exchangeBounds(o("tiny", 1, 40, 100), 5_000_00)).toBeNull();
  });

  it("splits a deal by the pack's identity: A = P − d, B = A + Y + F, S = P − B", () => {
    const s = splitOf(69_999_00, 5_000_00, 2_000_00, 500_00);
    expect(s).toEqual({ listMinor: 69_999_00, discountMinor: 5_000_00, aMinor: 64_999_00, yieldMinor: 2_000_00, feeMinor: 500_00, bMinor: 67_499_00, buyerSavesMinor: 2_500_00 });
    expect(s.aMinor + s.yieldMinor + s.feeMinor).toBe(s.bMinor);
    expect(s.listMinor - s.bMinor).toBe(s.buyerSavesMinor);
  });

  it("suggests the offer that saves the most, ties to the lower minimum", () => {
    expect(bestOffer([ICICI, HDFC], 69_999_00)?.id).toBe("HDFC");
    expect(bestOffer([HDFC, ICICI], 12_000_00)?.id).toBe("ICICI"); // HDFC's minimum not met
    expect(bestOffer([o("a", 10, 100, 2000), o("b", 10, 100, 1000)], 5_000_00)?.id).toBe("b");
    expect(bestOffer([HDFC], 100_00)).toBeNull();
  });

  it("formats and parses rupees", () => {
    expect(rupees(69_999_00)).toBe("₹69,999");
    expect(rupees(1_234_56)).toBe("₹1,234.56");
    expect(offerLine(HDFC)).toBe("10% off up to ₹5,000 on ₹15,000+");
    expect(parseRupees("₹ 24,990")).toBe(24_990_00);
    expect(parseRupees("99.5")).toBe(99_50);
    for (const bad of ["", "0", "-5", "1e5", "12.345", "abc"]) expect(parseRupees(bad)).toBeNull();
  });
});
