// A budget in plain words: every limit read with its words, nothing guessed, nothing left out in silence.
import { describe, expect, it } from "vitest";
import { digits, readIntent } from "../intent";
import type { Address, CardRef } from "../model";
import { STORES } from "../stores";

const cards: CardRef[] = [{ ref: "c1", bank: "SBI Card", network: "Visa", last4: "7742" }, { ref: "c2", bank: "HDFC Bank", network: "Mastercard", last4: "0921" }];
const home: Address = { id: "a1", label: "Home", name: "Asha", line: "12 Lake View Road", city: "Pune", pincode: "411001", phone: "9876543210", isDefault: true };
const KINDS = ["Appliances", "Audio", "Fashion", "Home", "Laptops", "Mobiles", "Wearables"];
const NOW = new Date(2027, 0, 13, 11).getTime();             // a Wednesday
const read = (t: string, a = [home]) => readIntent(t, cards, a, STORES, KINDS, NOW);
const plain = (t: string) => {
  const { notes, ...r } = read(t);
  return { ...Object.fromEntries(Object.entries(r).map(([k, v]) => [k, v!.value])), ...(notes.length ? { notes: notes.length } : {}) };
};

describe("a budget in plain words", () => {
  it.each([
    ["Up to 25,000 an order and 75,000 a month, for the next 3 months. Only buy if I save at least 500.", { perOrderMinor: 25_000_00, perMonthMinor: 75_000_00, days: 90, minSaveMinor: 500_00 }],
    ["not more than ₹15k per order, rs. 1 lakh every month", { perOrderMinor: 15_000_00, perMonthMinor: 1_00_000_00 }],
    ["Spend at most twenty five thousand rupees on one order, one lakh monthly, for six weeks", { perOrderMinor: 25_000_00, perMonthMinor: 1_00_000_00, days: 42 }],
    ["5000 per order 20000 per month", { perOrderMinor: 5_000_00, perMonthMinor: 20_000_00 }],
    ["save me at least 499.50 and use my HDFC card, send it home", { minSaveMinor: 499_50, cardRef: "c2", addressId: "a1" }],
    ["pay with the card ending 7742", { cardRef: "c1" }],
    ["saving of 0 is fine", { minSaveMinor: 0 }],
    ["Only from Amazon, Flipkart and Croma, 5,000 an order", { stores: ["amazon", "flipkart", "croma"], perOrderMinor: 5_000_00 }],
    ["only buy running shoes, headphones and laptops", { goods: ["running shoes", "headphones"], categories: ["Laptops"] }],
    ["Just fashion from Myntra please", { categories: ["Fashion"], stores: ["myntra"] }],
    ["at least 500 an order, at most 9,000 an order", { minOrderMinor: 500_00, perOrderMinor: 9_000_00 }],
    ["not more than 9,000 an order", { perOrderMinor: 9_000_00 }],
    ["rated 4 or more, at most twice a week", { minRatingTenths: 40, often: { every: "WEEK", purchases: 2 } }],
    ["4.5 stars and above. three orders a month, 60,000 a month", { minRatingTenths: 45, often: { every: "MONTH", purchases: 3 }, perMonthMinor: 60_000_00 }],
    ["starting 1 February until 31 March", { startsAtMs: new Date(2027, 1, 1).getTime(), days: 77 }],
    ["till March 31 2027", { days: 77 }],
    ["from tomorrow", { startsAtMs: new Date(2027, 0, 14).getTime() }],
    ["one item per order", {}],
  ])("reads %s", (text, want) => expect(plain(text)).toEqual(want));

  it("keeps the words each limit came from", () => {
    expect(read("Up to 25,000 an order and 75,000 a month").perMonthMinor).toEqual({ value: 75_000_00, said: "75,000 a month" });
  });

  it.each([
    ["spend 20,000", "for one order, or for a month"],
    ["5,000 an order. 9,000 an order", "two different amounts for one order"],
    ["not from Amazon", "names the stores your agents may use"],
    ["3 items per order", "one item in each order"],
    ["rated under 3", "choose the rating"],
    ["until 31 February", "from a day to a year"],
    ["only buy on weekdays", "won't be bound by it"],
    ["never buy alcohol", "won't be bound by it"],
    ["save at least 10%", "won't be bound by it"],
    ["for 3 years", "at most a year"],
    ["use my Axis card", "choose the card"],
    ["send it to my office", "choose the address"],
  ])("says so instead of guessing: %s", (text, note) => {
    const { notes, ...got } = read(text);
    expect(got).toEqual({});
    expect(notes.join(" ")).toContain(note);
  });

  it("reads number words as dictation leaves them", () => {
    expect(digits("twenty-five thousand and one lakh fifty thousand, or two hundred")).toBe("25000 and 150000, or 200");
    expect(digits("buy shoes for me")).toBe("buy shoes for me");
  });
});
