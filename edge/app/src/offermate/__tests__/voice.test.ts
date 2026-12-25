// Voice (ADR-048): spoken words become one of a fixed list of steps, and never an approval.
import { afterEach, describe, expect, it } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import OfferMateApp from "../OfferMateApp.vue";
import { readCommand, type Command } from "../commands";
import { simulatedDevice } from "../device";
import { sampleApi } from "../fake";
import { endpoint, LONGEST_MS, pcm16, useEar, type Ear } from "../voice";

const STORES = [{ id: "blinkit", name: "Blinkit" }, { id: "bigbasket", name: "BigBasket" }, { id: "amazon", name: "Amazon" }] as Parameters<typeof readCommand>[1];
const read = (t: string) => readCommand(t, STORES, Date.UTC(2026, 11, 25));

describe("what was said", () => {
  it.each<[string, Partial<Command>]>([
    ["Open Blinkit.", { do: "store", name: "Blinkit" }],
    ["Hey OfferMate, open Big Basket", { do: "store", name: "BigBasket" }],
    ["Order groceries from Blinkit", { do: "store", name: "Blinkit" }],
    ["Please recharge my mobile for a full year.", { do: "pay", sort: "mobile" }],
    ["Pay the electricity bill", { do: "pay", sort: "electricity" }],
    ["Where is my order?", { do: "tab", tab: "orders" }],
    ["What did I earn this month?", { do: "reports", book: "others" }],
    ["How much did I save this year?", { do: "reports", book: "own" }],
    ["Pause my mandate", { do: "mandates" }],
    ["Stop my agents.", { do: "mandates" }],
    ["Change my budget", { do: "budget" }],
    ["Up to 25,000 an order and 75,000 a month.", { do: "budget", said: "Up to 25,000 an order and 75,000 a month" }],
    ["Earn with my card", { do: "tab", tab: "partner" }],
    ["Show my cards", { do: "tab", tab: "account" }],
    ["Medicines", { do: "minutes", aisle: "medicine" }],
    ["Go back", { do: "back" }],
    ["What can I say?", { do: "help" }],
    ["Find me noise cancelling headphones under 20,000.", { do: "ask", text: "Noise cancelling headphones under 20,000" }],
    ["I want to buy running shoes", { do: "ask", text: "Running shoes" }],
  ])("%s", (said, want) => expect(read(said)).toMatchObject(want));

  it("reads a booking with its city, day and people", () => {
    expect(read("Can you book a flight to Goa on Saturday for two people?")).toMatchObject({ do: "book", wish: { sort: "flight", to: "Goa", people: 2, date: "2026-12-26" } });
  });

  it("never approves, pays, signs or shares, however it is put", () => {
    for (const t of ["Approve", "Yes, approve it", "Confirm the payment", "Pay now", "Pay it", "Sign the mandate", "My OTP is 4 5 6 1", "Enter the OTP", "Place the order", "Buy it", "Go ahead and pay now", "Raise my limit to 5 lakh", "Share my Aadhaar", "OfferMate, please approve it"]) {
      const c = read(t);
      expect([t, c?.do]).toEqual([t, "yours"]);
    }
  });

  it("makes nothing of a mumble", () => {
    for (const t of ["", ".", "a", "  "]) expect(read(t)).toBeNull();
  });
});

describe("when the person has finished", () => {
  const quiet = new Float32Array(1600).fill(0.002), loud = new Float32Array(1600).fill(0.2);
  const hundredths = (parts: Float32Array[]) => { const e = endpoint(); return parts.findIndex((p) => e(p).done); };
  it("waits for words, then for quiet, and never for ever", () => {
    const said = [...Array(5).fill(quiet), ...Array(10).fill(loud), ...Array(20).fill(quiet)];
    expect(hundredths(said)).toBe(25); // eleven tenths of a second after the last word
    expect(hundredths(Array(100).fill(quiet))).toBe(69);
    expect(hundredths(Array(300).fill(loud))).toBe(LONGEST_MS / 100 - 1);
  });
  it("hands over 16-bit samples, low byte first", () => {
    expect([...atob(pcm16([new Float32Array([0, 1, -2])]))].map((c) => c.charCodeAt(0))).toEqual([0, 0, 0xff, 0x7f, 0x01, 0x80]);
  });
});

describe("talking to the app", () => {
  let w: VueWrapper | undefined;
  afterEach(() => { w?.unmount(); useEar(null); document.body.innerHTML = ""; window.localStorage?.clear(); });
  const body = () => document.body;
  const button = (t: string, exact = false) => [...body().querySelectorAll("button")].find((b) => { const s = (b.getAttribute("aria-label") ?? b.textContent ?? "").replace(/\s+/g, " ").trim(); return exact ? s === t : s.includes(t); });
  const click = async (t: string, exact = false) => { const b = button(t, exact); if (!b) throw new Error(`no "${t}" in ${body().textContent?.slice(0, 400)}`); b.click(); await flushPromises(); };

  function hears(words: string, there = true): Ear & { fetched: string[]; langs: string[] } {
    const fetched: string[] = [], langs: string[] = [];
    let have = there;
    return {
      fetched, langs,
      status: async () => ({ can: true, english: have, hindi: false, fetching: false }),
      fetch: async (l) => { fetched.push(l); have = true; },
      forget: async () => { have = false; },
      listen: (l) => { langs.push(l); return { stop() {}, cancel() {}, words: Promise.resolve(words) }; },
    };
  }
  async function start(e: Ear | null) {
    useEar(e);
    const host = document.createElement("div");
    body().append(host);
    w = mount(OfferMateApp, { props: { api: sampleApi({ signedIn: { name: "Priya Sharma" } }), device: simulatedDevice() }, attachTo: host });
    await flushPromises();
  }

  it("shows no microphone where the app can't hear", async () => {
    await start(null);
    expect(button("Speak to OfferMate")).toBeUndefined();
  });

  it("asks again when the phone's side is still starting", async () => {
    const e = hears("");
    let asked = 0;
    await start({ ...e, status: () => (asked++ ? e.status() : Promise.reject("state not managed")) });
    expect(button("Speak to OfferMate")).toBeUndefined();
    await new Promise((r) => setTimeout(r, 650));
    expect(button("Speak to OfferMate")).toBeDefined();
  });

  it("asks before its one download, then listens", async () => {
    const e = hears("pay the electricity bill", false);
    await start(e);
    await click("Speak to OfferMate");
    expect(e.langs).toEqual([]);
    await click("Download 57 MB");
    expect(e.fetched).toEqual(["en"]);
    expect(e.langs).toEqual(["en"]);
    expect((body().querySelector("[aria-label='What you said']") as HTMLInputElement).value).toBe("pay the electricity bill");
    await click("Go", true);
    expect(body().textContent).toContain("Electricity");
    expect(body().querySelector("[role=dialog]")).toBeNull();
  });

  it("waits for a tap before the agents look for something to buy", async () => {
    await start(hears("find me running shoes"));
    await click("Speak to OfferMate");
    await new Promise((r) => setTimeout(r, 1_700));
    expect(body().textContent).toContain("Find “Running shoes”");
    await click("Find it");
    expect(body().querySelector("[aria-label='What you said']")).toBeNull();
    expect(body().textContent).toContain("Running shoes");
  });

  it("puts spoken limits before the person to check and sign", async () => {
    await start(hears("up to 25,000 an order and 75,000 a month"));
    await click("Speak to OfferMate");
    await click("Go", true);
    expect(body().textContent).toContain("₹25,000");
    expect(body().textContent).toContain("₹75,000");
  });

  it("answers aloud when the phone can, unless told not to, and never into its own microphone", async () => {
    const said: string[] = [], shell = window as unknown as { OfferMateShell?: unknown };
    shell.OfferMateShell = { insets: () => "", takeShared: () => "", speak: (s: string) => said.push(s) };
    try {
      await start(hears("approve it"));
      await click("Speak to OfferMate");
      expect(said).toEqual(["", expect.stringContaining("needs your finger")]);
      await click("Language and download");
      const aloud = body().querySelector<HTMLInputElement>("input[role=switch]")!;
      expect(aloud.checked).toBe(true);
      aloud.click();
      await flushPromises();
      said.length = 0;
      await click("Talk", true);
      expect(said).toEqual([""]);
    } finally { delete shell.OfferMateShell; }
  });

  it("says no to approving by voice", async () => {
    await start(hears("approve it"));
    await click("Speak to OfferMate");
    expect(body().textContent).toContain("That needs your finger");
    expect(button("Go", true)).toBeUndefined();
    expect(button("Find it")).toBeUndefined();
  });
});
