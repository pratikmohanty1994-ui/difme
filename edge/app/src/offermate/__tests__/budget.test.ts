// The budget's other limits in the demo service: the same rules as Rules.java and PurchaseMatch.java.
import { describe, expect, it } from "vitest";
import { named, outside, periodStart, problems, total } from "../budgetRules";
import type { BudgetRules } from "../model";

const NOW = Date.parse("2027-01-13T06:00:00Z");
const shoes = { store: "myntra", category: "Fashion", name: "Men's Running Shoe, blue", rating: 4.3, payMinor: 1_000_00 };

describe("a budget's other limits", () => {
  it.each<[BudgetRules, string | null, number?]>([
    [{}, null], [{ stores: ["myntra"], categories: ["Fashion"], goods: ["socks", "running shoes"], minOrderMinor: 1_000_00, minRatingTenths: 43, often: { every: "WEEK", purchases: 2 }, startsAtMs: NOW }, null, 1],
    [{ stores: ["amazon"] }, "other stores"], [{ categories: ["Audio"] }, "is for Audio"], [{ goods: ["office shoes"] }, "is for office shoes"], [{ minOrderMinor: 1_000_01 }, "costs less than"],
    [{ minRatingTenths: 44 }, "rated below 4.4"], [{ often: { every: "WEEK", purchases: 2 } }, "twice a week", 2], [{ startsAtMs: NOW + 1 }, "hasn't started"],
  ])("%j", (rules, why, bought = 0) => {
    const got = outside(rules, shoes, bought, NOW);
    if (why) expect(got).toContain(why); else expect(got).toBeNull();
  });
  it("counts an unknown rating as not met", () => expect(outside({ minRatingTenths: 10 }, { ...shoes, rating: undefined }, 0, NOW)).toContain("don't know its rating"));
  it("begins its periods in India time", () => {
    const t = Date.parse("2027-01-31T20:00:00Z");             // Monday 1 February, 01:30 in India
    for (const e of ["DAY", "WEEK", "MONTH"] as const) expect(periodStart(e, t)).toBe(Date.parse("2027-01-31T18:30:00Z"));
    expect(periodStart("WEEK", t - 86_400_000)).toBe(Date.parse("2027-01-24T18:30:00Z"));
  });
  it("refuses limits that can't be met", () => {
    expect(problems({ minOrderMinor: 6_00_00, startsAtMs: NOW, goods: ["--"], often: { every: "DAY", purchases: 0 }, minRatingTenths: 51 }, 5_00_00, NOW)).toHaveLength(5);
    expect(problems({ stores: ["amazon"], goods: ["shoes"] }, 5_00_00, NOW)).toEqual([]);
    expect(named("Shoe", "--")).toBe(false);
    expect(total(100, 90)).toBe(300);
  });
});
