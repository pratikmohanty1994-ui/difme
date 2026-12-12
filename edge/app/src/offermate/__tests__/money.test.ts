import { describe, expect, it } from "vitest";
import { bestOffer, discount, offerLine, parseRupees, rupees, split } from "../money";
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

  it("splits the discount: 10% fee (at least ₹49), 30% to the cardholder, the rest saved", () => {
    expect(split(HDFC, 69_999_00)).toEqual({
      discountMinor: 5_000_00, feeMinor: 500_00, earnMinor: 1_500_00, saveMinor: 3_000_00, payMinor: 66_999_00, cardholderPaysMinor: 64_999_00,
    });
    const small = split(o("x", 10, 250, 999), 1_899_00)!;
    expect(small.feeMinor).toBe(49_00); // the minimum fee
    expect(small.discountMinor - small.feeMinor - small.earnMinor).toBe(small.saveMinor);
  });

  it("offers nothing that saves the shopper nothing", () => {
    expect(split(o("tiny", 1, 100, 100), 5_000_00)).toBeNull();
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
