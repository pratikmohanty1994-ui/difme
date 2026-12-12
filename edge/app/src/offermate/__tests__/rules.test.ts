import { describe, expect, it } from "vitest";
import { decide, sentence, toTable, toTest } from "../rules";

describe("the partner's rules", () => {
  it("writes FEEL unary tests the exchange reads, and refuses what it can't", () => {
    expect(toTest({ key: "amount", op: ">", value: "50000", action: "REJECT" })).toEqual({ test: "> 50000" });
    expect(toTest({ key: "yieldPct", op: "=", value: "1.5", action: "FLAG" })).toEqual({ test: "1.5" });
    expect(toTest({ key: "merchant", op: "=", value: "Flipkart", action: "REJECT" })).toEqual({ test: '"flipkart"' });
    expect(toTest({ key: "amount", op: ">", value: "lots", action: "REJECT" })).toHaveProperty("error");
    expect(toTest({ key: "city", op: ">", value: "Pune", action: "REJECT" })).toHaveProperty("error");
    expect(toTest({ key: "city", op: "=", value: 'x" or true or "', action: "REJECT" })).toHaveProperty("error"); // no FEEL injection
  });

  it("builds a table with no computed fields, or lists every problem", () => {
    expect(toTable([{ key: "amount", op: "<=", value: "20000", action: "APPROVE" }], "REJECT")).toEqual({
      table: { fields: [], rules: [{ tests: { amount: "<= 20000" }, action: "APPROVE", message: "Bid when the order amount is at most ₹20000" }], defaultAction: "REJECT" },
    });
    const bad = toTable([{ key: "amount", op: ">", value: "", action: "REJECT" }, { key: "city", op: "<", value: "x", action: "FLAG" }], "APPROVE");
    expect("problems" in bad && bad.problems).toHaveLength(2);
  });

  it("reads a rule back in words", () => {
    expect(sentence({ key: "yieldPct", op: ">=", value: "2", action: "FLAG" })).toBe("Flag when the yield is at least 2%");
    expect(sentence({ key: "merchant", op: "=", value: "meesho", action: "REJECT" })).toBe("Skip when the store is meesho");
  });

  it("decides first match, else the default", () => {
    const t = { fields: [], rules: [{ tests: { amount: "> 100", city: '"pune"' }, action: "REJECT" as const, message: "a" }], defaultAction: "APPROVE" as const };
    const o = { amount: 200, yieldPct: 1, merchant: "amazon", category: "audio", city: "pune" };
    expect(decide(t, o).outcome).toEqual({ action: "REJECT", message: "a", rule: 1 });
    expect(decide(t, { ...o, city: "goa" }).outcome).toMatchObject({ action: "APPROVE", rule: 0 });
    expect(decide({ ...t, rules: [{ tests: { amount: "between 1 and 2" }, action: "FLAG", message: "" }] }, o)).toMatchObject({ ok: false });
  });
});
