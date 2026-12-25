// The app on the sample service: sign in, give the agent a budget once and let it find and buy through the
// auction, approve what the budget does not cover, follow the order; and as a partner, verify, add a card and start a mandate.
import { afterEach, describe, expect, it } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import OfferMateApp from "../OfferMateApp.vue";
import { AUCTION_MS, SAMPLE_PERSON, sampleApi as sample } from "../fake";
import { checked } from "./contract";
import { noDevice, simulatedDevice, type Device } from "../device";
import { LIMITS } from "../limits";
import { ApiError } from "../model";

/** The sample service, with every request and answer held to the contract. */
const sampleApi: typeof sample = (o) => checked(sample(o));

let w: VueWrapper | undefined;
afterEach(() => {
  w?.unmount();
  document.body.innerHTML = "";
});

const body = () => document.body;
function button(text: string, root: ParentNode = body()): HTMLButtonElement {
  const b = [...root.querySelectorAll("button")].find((x) => x.textContent?.replace(/\s+/g, " ").includes(text));
  if (!b) throw new Error(`no button "${text}" in: ${root.textContent?.slice(0, 600)}`);
  return b as HTMLButtonElement;
}
async function click(text: string, root?: ParentNode) {
  button(text, root).click();
  await flushPromises();
}
async function type(selector: string, value: string) {
  const el = body().querySelector(selector) as HTMLInputElement;
  if (!el) throw new Error(`no ${selector}`);
  el.value = value;
  el.dispatchEvent(new Event("input"));
  await flushPromises();
}
const tab = (name: string) => click(name, body().querySelector("nav")!);
const sheet = () => body().querySelector("[role=dialog]")!;
/** Says yes on the demo's fingerprint, card company or wallet screen. */
const say = (yes: string) => click(yes, [...body().querySelectorAll("[role=dialog]")].pop()!);
const wait = (ms: number) => new Promise((r) => setTimeout(r, ms));

async function start(api = sampleApi(), device: Device = simulatedDevice()) {
  const host = document.createElement("div");
  document.body.appendChild(host);
  w = mount(OfferMateApp, { props: { api, device }, attachTo: host });
  await flushPromises();
  return api;
}

async function closeSheet() {
  document.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape", bubbles: true }));
  await flushPromises();
}

async function ask(text: string) {
  const input = body().querySelector<HTMLInputElement>("#om-ask")!;
  input.value = text;
  input.dispatchEvent(new Event("input"));
  await flushPromises();
  body().querySelector<HTMLButtonElement>('button[aria-label="Ask your agent"]')!.click();
  await flushPromises();
}

async function setBudget(perOrder: string, perMonth: string, minSave = "100") {
  await click("Set your budget");
  await click("Edit all limits", sheet());
  await type("#om-al-order", perOrder);
  await type("#om-al-month", perMonth);
  await type("#om-al-save", minSave);
  expect(button("Confirm my budget", sheet()).disabled).toBe(true); // no card or address yet
  await click("Add an address", sheet());
  await type("#om-aline", "12 Park Street");
  await type("#om-acity", "Kolkata");
  await type("#om-apin", "700016");
  await type("#om-aphone", "9876543210");
  await click("Save address", sheet());
  await click("Add a card", sheet());
  await say("Add this card");
  expect(sheet().textContent).toContain("Axis Bank · Visa •• 4417");
  await click("Confirm my budget", sheet());
  await say("Use fingerprint");
}

describe("OfferMate", () => {
  it("signs in with a mobile number and a code, then asks for a name", async () => {
    await start();
    expect(body().textContent).toContain("Save on what you buy. Earn on what others buy.");
    await click("Continue with mobile number");
    await type("#om-phone", "98765abc43210");
    expect((body().querySelector("#om-phone") as HTMLInputElement).value).toBe("9876543210");
    await click("Continue");
    await type("#om-code", "123456");
    await click("Continue");
    expect(body().textContent).toContain("Welcome to OfferMate");
    await type("#om-name", "Priya Sharma");
    await click("Get started");
    expect(sheet().textContent).toContain("Your budget"); // the budget comes first
    await closeSheet();
    expect(body().textContent).toContain("Four AI agents work for you");
    expect(body().querySelector("nav.om-tabs [aria-current=page]")?.textContent).toContain("Agents");
  });

  it("goes from the first screen to a purchase without a word typed", async () => {
    const api = await start(sampleApi({ me: SAMPLE_PERSON, choiceMs: 15_000 }));
    for (const next of ["Continue with mobile number", "Continue", "Continue", "Get started"]) await click(next);
    expect(sheet().textContent).toMatch(/₹25,000.*₹75,000.*SBI Card · Visa •• 7742.*Home, 12, Example Street, Mumbai/s);
    await click("Confirm my budget", sheet());
    await say("Use fingerprint");
    await say("Approve with passkey");
    await tab("Account");
    await click("Add", body().querySelector('[aria-label="Addresses"]')!);
    await click("Save address"); // a second address starts from the first
    expect((await api.addresses()).map((a) => [a.label, a.city])).toEqual([["Home", "Mumbai"], ["Work", "Mumbai"]]);
    await tab("Agents");
    await click("Recharges");
    expect((body().querySelector("#om-pay-account") as HTMLInputElement).value).toBe(SAMPLE_PERSON.phone);
    await tab("Agents");
    await click("Noise-cancelling headphones", body().querySelector(".om-composer")!);
    await click("Get offers"); // the best of the four ways, already picked out
    await wait(AUCTION_MS + 700);
    await flushPromises();
    expect(await api.orders()).toHaveLength(1);
  });

  it("approves a budget once; then the agent runs the auction and buys by itself", async () => {
    let t = Date.now();
    const api = sampleApi({ now: () => t, signedIn: { name: "Priya Sharma" }, interactive: true });
    await start(api);
    await setBudget("70,000", "2,00,000");
    expect(sheet().textContent).toContain("Until your card approves this budget");
    await say("Cancel");                                     // the card isn't asked twice by itself
    await click("Approve with my card", sheet());
    await say("Approve with passkey");
    expect(sheet()).toBeNull();
    expect(body().textContent).toContain("Budget ₹70,000");

    await ask("Smartwatch with GPS");
    const thread = body().querySelector("article")!;
    expect(thread.textContent).toContain("Inside your budget");
    expect(body().textContent).toContain("Partners are bidding");
    t += AUCTION_MS;
    await wait(450); // the view looks again every 400 ms while the auction runs
    await flushPromises();
    expect(body().textContent).toContain("Your agents are on it.");
    expect(body().textContent).not.toContain("Review and approve");
    const [order] = await api.orders();
    expect(order).toMatchObject({ state: "HELD", route: "exchange" });
    await click("Track the order");
    expect(body().textContent).toContain("held on your");
    expect(body().textContent).toContain("Proof of purchase");
    // Asking for a return refunds nothing: the screen waits for the store, and the shopper may still keep it.
    t += 60_000;
    await api.simulateDelivery((await api.orders())[0].id);
    await click("Orders");
    await click("Smartwatch");
    await click("Return it");
    await click("Ask to return it", sheet());
    expect(body().textContent).toContain("Waiting for the store.");
    expect((await api.orders())[0].refund).toBeUndefined();
    await click("Keep it instead");
    expect(body().textContent).toContain("Return cancelled.");
    await click("Return it");
    await click("Ask to return it", sheet());
    await click("Skip to the store's confirmation");
    expect(body().textContent).toContain("The store confirmed your return");
    expect((await api.orders())[0]).toMatchObject({ state: "RETURNED", refund: { fractionBps: 10_000 } });
  });

  it("asks the shopper when the budget doesn't cover a purchase", async () => {
    let t = Date.now();
    const api = sampleApi({ now: () => t, signedIn: { name: "Priya Sharma" } });
    await start(api);
    await setBudget("70,000", "2,00,000", "10,000");
    await say("Approve with passkey");
    await ask("Smartwatch with GPS");
    expect(body().textContent).toContain("saves less than ₹10,000");
    await click("Get offers");
    t += AUCTION_MS;
    await wait(450);
    await flushPromises();
    await click("Review and approve");
    expect(sheet().textContent).toContain("The shop's bill will be in the partner's name");
    await click("Approve ₹", sheet());
    await say("Use fingerprint");
    expect((await api.orders())[0]).toMatchObject({ state: "HELD" });
  });

  it("sends the shopper to a store to buy there, says who pays for it, and shows what the store reports", async () => {
    let t = Date.now();
    const api = sampleApi({ now: () => t, signedIn: { name: "Priya Sharma" } });
    await start(api);
    await click("Compare");
    expect(sheet().textContent).toContain("it never changes this order");
    const before = [...sheet().querySelectorAll("article b")].map((b) => b.textContent);
    await click("Buy it at Flipkart", sheet());
    expect([...sheet().querySelectorAll("article b")].map((b) => b.textContent)).toEqual(before);
    expect(sheet().textContent).toContain("Buy it at Flipkart, ₹23,990"); // the coupon only: no partner's card there
    expect(await api.referrals()).toMatchObject([{ store: "flipkart", state: "OPENED" }]);
    expect(await api.refer({ productId: "p2" })).toMatchObject({ tracked: false }); // a store without an agreement: nothing kept
    t += 10_000;
    expect(await api.referrals()).toMatchObject([{ store: "flipkart", state: "PENDING" }]);
    await closeSheet();
    await click("Orders");
    await flushPromises();
    expect(body().querySelector(".om-track")!.getAttribute("aria-label")).toBe("Order reported");
  });

  it("shows cashback only once the store has confirmed the order", async () => {
    let t = Date.now();
    const api = sampleApi({ now: () => t, signedIn: { name: "Priya Sharma" } });
    const c = await api.catalog(), pays = c.stores.find((s) => s.cashback)!, p = c.products.find((x) => x.store === pays.id)!;
    await api.refer({ productId: p.id });
    t += 10_000;
    expect(await api.referrals()).toMatchObject([{ state: "PENDING" }]);
    expect(await api.cashback()).toMatchObject({ balanceMinor: 0, entries: [], canWithdraw: false });
    t += 15_000;
    expect(await api.cashback()).toMatchObject({ balanceMinor: Math.floor(p.listMinor * 0.03), entries: [{ kind: "EARNED" }] });
    await start(api);
    await click("Orders");
    await flushPromises();
    expect(body().textContent).toContain("Your share of what stores pay us");
    const all = Math.floor(p.listMinor * 0.03);
    await expect(api.withdraw("1234-5678-9012@bank", all)).rejects.toMatchObject({ status: 422 });
    await expect(api.withdraw("priya@okbank", all + 1)).rejects.toMatchObject({ status: 409 });
    await click("Withdraw");
    await type("#om-upi", "priya@okbank");
    await click("Send to my UPI ID");
    await flushPromises();
    expect(body().textContent).toContain("to pr••••@okbank");
    expect(await api.cashback()).toMatchObject({ balanceMinor: 0, canWithdraw: false, withdrawals: [{ amountMinor: all, state: "PAID" }] });
  });

  it("says when a request is for something not served yet", async () => {
    await start(sampleApi({ signedIn: { name: "Priya" } }));
    await setBudget("25,000", "75,000");
    await say("Approve with passkey");
    await type("#om-ask", "Get me a personal loan");
    (body().querySelector("button[aria-label='Ask your agent']") as HTMLButtonElement).click();
    await flushPromises();
    expect(body().textContent).toContain("Coming soon");
    expect(body().textContent).toMatch(/loans are coming/i);
  });

  it("takes a booking and a recharge from plain words, each with only the ways to pay that fit it", async () => {
    const api = sampleApi({ signedIn: { name: "Priya" } });
    await start(api);
    await setBudget("25,000", "75,000");
    await say("Approve with passkey");
    await ask("Fly from Mumbai to Goa for 2");
    expect(body().textContent).toContain("Flights");
    body().querySelector<HTMLButtonElement>(".om-trip")!.click();
    await flushPromises();
    expect(sheet().textContent).toContain("Four ways to pay");
    await closeSheet();
    await tab("Agents");
    body().querySelector<HTMLButtonElement>(".om-back")?.click();
    await flushPromises();
    await ask("Recharge my mobile");
    await type("#om-pay-account", "123456789012");
    body().querySelector<HTMLButtonElement>(".om-trip")!.click();
    await flushPromises();
    expect(body().textContent).toContain("identity number");
    await type("#om-pay-account", "9876543210");
    [...body().querySelectorAll<HTMLButtonElement>(".om-trip")].find((b) => b.textContent!.includes("full year"))!.click();
    await flushPromises();
    expect(sheet().textContent).toContain("Three ways to pay");
    expect(sheet().textContent).toContain("ending 3210");
    await click("Pay it for me", sheet());
    expect(body().textContent).toContain("ending 3210");
    expect(body().textContent).not.toContain("Watch the price");
    expect(body().textContent).not.toContain("9876543210");
  });

  it("shows both sides, saving and earning, and every area on the first screen", async () => {
    await start(sampleApi({ signedIn: { name: "Priya" } }));
    const page = body().textContent!;
    for (const t of ["Save on what you buy", "Earn on what others buy", "Medicines", "Flights", "Trains", "Hotels", "Movies", "Dining", "Cabs", "Recharges", "Bills", "Plan a trip"]) expect(page).toContain(t);
    await click("Earn on what others buy");
    expect(body().textContent).toContain("Earn from what people already pay for");
  });

  it("reads a pasted store link and wants the price shown there", async () => {
    await start(sampleApi({ signedIn: { name: "Priya" } }));
    await type("#om-ask", "https://www.myntra.com/running-shoes/brand/123");
    expect(body().textContent).toContain("A product on");
    expect((body().querySelector("#om-ask-title") as HTMLInputElement).value).toBe("running shoes");
    expect((body().querySelector("button[aria-label='Ask your agent']") as HTMLButtonElement).disabled).toBe(true);
    await type("#om-ask-price", "8,999");
    expect((body().querySelector("button[aria-label='Ask your agent']") as HTMLButtonElement).disabled).toBe(false);
    await type("#om-ask", "https://myntra.example.com/x");
    expect(body().textContent).toContain("We don't know that store yet");
  });

  it("verifies a partner with the wallet, adds a card and starts a mandate", async () => {
    await start(sampleApi({ signedIn: { name: "Ravi" } }));
    await tab("Earn");
    expect(body().textContent).toContain("Never your Aadhaar number");
    await click("Verify");
    await say("Share these two");
    expect(body().textContent).toContain("Verified");
    await click("Add a card");
    await say("Add this card");
    expect(body().textContent).toContain("Axis Bank · Visa •• 4417");
    await click("Set limits");
    expect(sheet().textContent).toContain("Deposit held (5%)");
    expect(sheet().textContent).toContain("₹5,000");
    await click("Add a rule", sheet());
    expect(sheet().textContent).toContain("Skip when the order amount is above ₹20000");
    await click("Check my rules", sheet());
    expect(sheet().textContent).toContain("Skipped by rule 1");
    // nothing starts until the partner accepts what can go wrong with their card
    expect(button("Start earning", sheet()).disabled).toBe(true);
    expect(sheet().textContent).toContain("Your bank may block the card");
    await click("I've read this", sheet());
    await click("Start earning", sheet());
    expect(body().textContent).toContain("Earned so far");
    // The agent asked for the card mandate; the partner approves it on the card's page, never the agent.
    expect(body().textContent).toContain("Confirm your card");
    expect(body().textContent).not.toContain("Pause");
    await click("Confirm the card");
    await say("Approve with passkey");
    expect(body().textContent).toContain("Pause");
    await click("End");
    expect(body().textContent).toContain("Ended");
  });

  it("takes a budget in plain words, shows each limit with what was said, and signs the limits", async () => {
    await start(sampleApi({ signedIn: { name: "Priya" } }));
    await click("Set your budget");
    await click("Say it in your own words", sheet());
    const words = body().querySelector<HTMLTextAreaElement>("#om-al-words")!;
    words.value = "Spend up to twenty thousand an order, 60k a month. Only from Amazon, rated 4 or more, once a month";
    words.dispatchEvent(new Event("input"));
    await flushPromises();
    await click("Show me my limits", sheet());
    const row = (id: string) => sheet().querySelector(`[data-test=${id}]`)!.textContent!;
    expect(row("om-al-order")).toMatch(/₹20,000.*You said “Spend up to 20000 an order”/s);
    expect(row("om-al-month")).toMatch(/₹60,000.*You said “60k a month”/s);
    expect(row("om-al-save")).toMatch(/₹100.*our suggestion/s);
    expect(row("om-al-stores")).toMatch(/Amazon.*You said “Only from Amazon”/s);
    expect(row("om-al-rating")).toMatch(/4\.0 out of 5.*You said/s);
    expect(row("om-al-often")).toMatch(/Once a month.*You said “once a month”/s);
    expect(row("om-al-goods")).toMatch(/Any product.*You set no limit here/s);
    const net = (name: string) => sheet().querySelector(`[data-net="${name}"]`)!.textContent!;
    expect(net("Stores")).toMatch(/Amazon.*Visa preferredMerchantName.*Mastercard checkout\.allowed_merchants/s);
    expect(net("All orders until it ends, at most")).toMatch(/₹1,80,000.*declineThreshold/s);
    expect(sheet().textContent).toContain("Know Your Agent");
    expect(button("Confirm my budget", sheet()).disabled).toBe(true); // no card or address yet
    await click("Add an address", sheet());
    await type("#om-aline", "12 Park Street");
    await type("#om-acity", "Kolkata");
    await type("#om-apin", "700016");
    await type("#om-aphone", "9876543210");
    await click("Save address", sheet());
    await click("Add a card", sheet());
    await say("Add this card");
    await click("Confirm my budget", sheet());
    await say("Use fingerprint");
    expect(body().textContent).toContain("Budget ₹20,000");
  });

  it("shows where the agent checks out by itself, and where it stops for the person", async () => {
    let t = Date.now();
    const api = sampleApi({ now: () => t, signedIn: { name: "Priya" } });
    await start(api);
    await setBudget("70,000", "2,00,000");
    await say("Approve with passkey");
    const mine = (await api.cards())[0]!.bank;
    for (const [what, left] of [["Smartwatch with GPS", null], ["Air purifier with HEPA filter", "ONE_TIME_CODE"]] as const) {
      const run = await api.ask({ text: what });
      const rt = run.routes.find((r) => r.kind === "own-card");
      if (!rt) { expect(mine).not.toBe("SBI Card"); continue; }
      t += 60_000;
      await api.runs();
      t += 60_000;
      const o = (await api.orders()).find((x) => x.product.name === what)!;
      expect(o).toMatchObject({ browserCheckout: true, state: left ? "FAILED" : "PLACED" });
      expect(o.needsYou ?? null).toBe(left);
    }
  });

  it("follows a mandate through its life, apart from the one for other shoppers", async () => {
    let t = Date.now();
    const api = sampleApi({ now: () => t, signedIn: { name: "Priya" } });
    await start(api);
    await setBudget("70,000", "2,00,000");
    await say("Approve with passkey");
    await click("Limits");
    await flushPromises();
    const own = () => body().querySelector("[data-test=own-mandate]")?.textContent ?? body().textContent!;
    expect(own()).toMatch(/Active.*₹2,00,000/s);
    t += 1000;
    await click("Pause");
    await say("Use fingerprint");
    expect(own()).toContain("Paused");
    expect(await api.ask({ text: "Smartwatch with GPS" })).toMatchObject({ state: "NEEDS_ALLOWANCE", note: expect.stringContaining("paused") });
    t += 1000;
    await click("Resume");
    await say("Use fingerprint");
    expect(own()).toContain("Active");
    await click("Details");
    expect([...sheet().querySelectorAll("[aria-label=History] li b")].map((x) => x.textContent)).toEqual(["Signed", "Approved with your card", "Paused", "Resumed"]);
    expect(sheet().textContent).toContain("Card network details");
    sheet().querySelector<HTMLButtonElement>("[aria-label=Close]")!.click();
    await flushPromises();
    await click("For other shoppers");
    expect(body().textContent).toContain("You aren't buying for others");
    await click("For myself");
    await click("End", body().querySelector(".om-acts")!);
    expect((await api.allowance())!.status).toBe("ACTIVE");      // asked first, then confirmed on the phone
    await click("End it now", sheet());
    await say("Use fingerprint");
    expect(body().textContent).toContain("No mandate for your own shopping");
    expect(body().querySelector("[aria-label='Earlier mandates']")!.textContent).toContain("Ended");
    expect((await api.allowances())[0]!.events.map((e) => e.kind)).toEqual(["SIGNED", "CARD_APPROVED", "PAUSED", "RESUMED", "REVOKED"]);
  });

  it("can't approve or sign in a browser without the app", async () => {
    await start(sampleApi({ signedIn: { name: "Priya" } }), noDevice());
    await click("Set your budget");
    await click("Edit all limits", sheet());
    expect(sheet().textContent).toContain("Set your budget in the OfferMate app on your phone");
    expect(button("Confirm my budget", sheet()).disabled).toBe(true);
  });

  it("counts down before it buys in the budget, and Stop stops it", async () => {
    let t = Date.now();
    const api = sampleApi({ now: () => t, signedIn: { name: "Priya" }, choiceMs: 15_000 });
    await start(api);
    await setBudget("70,000", "2,00,000");
    await say("Approve with passkey");
    await ask("Smartwatch with GPS");
    expect(body().querySelector(".om-count")?.textContent).toMatch(/Buying with .+ in 1[45]s/);
    await click("Stop", body().querySelector(".om-count")!);
    t += 20_000;
    await wait(450);
    await flushPromises();
    expect(await api.orders()).toEqual([]);
  });

  it("shows what makes up the best price, and what other stores ask", async () => {
    await start(sampleApi({ signedIn: { name: "Priya" } }));
    await tab("Stores");
    await click("Flipkart");
    await click("Noise-cancelling headphones");
    const text = body().textContent!;
    expect(text).toContain("Coupon AUDIO1500");
    expect(text).toMatch(/(HDFC|ICICI|Axis) Bank offer/);
    expect(text).toContain("All 2 stores");
    expect(text).toContain("Buy it myself at Flipkart, ₹23,990");
    expect(text).toContain("it never changes what we show first");
  });

  it("goes back to the welcome screen on log out", async () => {
    await start(sampleApi({ signedIn: { name: "Priya" } }));
    await tab("Account");
    await click("Terms, privacy and help");
    expect(sheet().textContent).toContain("The shop's bill is in the partner's name");
    expect(sheet().textContent).toContain("the grievance contact are not set yet");
    await click("Log out");
    expect(body().textContent).toContain("Save on what you buy. Earn on what others buy.");
  });
});

describe("bills", () => {
  const AT = Date.UTC(2026, 11, 5, 6);
  async function openBills(api = sampleApi({ signedIn: { name: "Asha Rao" }, now: () => clock })) {
    await start(api);
    await tab("Account");
    await click("Bills");
    return api;
  }
  let clock = AT;

  it("are paid every month inside a limit agreed once", async () => {
    clock = AT;
    const api = await openBills();
    expect(body().textContent).toContain("Simulated: these billers");
    await click("Add a bill");
    await type("#om-account", "1234-5678-9012");
    await click("See the bill", sheet());
    expect(sheet().textContent).toContain("looks like an identity number");
    await type("#om-account", "EL12345678");
    await click("See the bill", sheet());
    expect(sheet().textContent).toContain("Your monthly limit");
    await type("#om-limit", "600");
    await click("Continue in your bank's app");
    await say("Allow this limit");
    const [b] = (await api.bills()).bills;
    expect(b).toMatchObject({ permission: "ACTIVE", limitMinor: 60000, account: "•••• 5678", due: { period: "2026-12", state: "PAID" } });
    expect(body().querySelector("article")!.textContent).toContain("Your agents pay up to ₹600 a month");
    clock = Date.UTC(2027, 0, 5, 6);
    expect((await api.bills()).bills[0].due).toMatchObject({ period: "2027-01", state: "PAID" });
    expect((await api.notices()).filter((n) => n.text.includes("Sample Electricity (simulated)"))).toHaveLength(2);
    button("", body().querySelector("article")!).click();
    await flushPromises();
    await click("Remove", sheet());
    expect((await api.bills()).bills).toEqual([]);
  });

  it("above the limit are left to the shopper", async () => {
    clock = AT;
    const api = await openBills();
    const b = await api.addBill("sim-water", "W1234567");
    await api.limitBill(b.id, LIMITS.bill.min);
    await api.demo!.approve(`sample:bill:${b.id}`);
    expect((await api.payBill(b.id)).due).toMatchObject({ state: "DUE", reason: "Above your monthly limit" });
  });

  it("on the web, hand the bank's answer over once and take it out of the address", async () => {
    window.history.replaceState(null, "", "/bills?code=one-time-code&state=st&iss=https%3A%2F%2Fopenfinance.difme.local");
    const api = sample({ signedIn: { name: "Asha Rao" } }), sent: unknown[] = [];
    const web = { ...api, auth: { ...api.auth, kind: "web" as const }, finishBill: async (a: unknown) => { sent.push(a); throw new ApiError(404, "That approval isn't yours or has ended. Set the limit again."); } };
    await start(web as typeof api);
    expect(sent).toEqual([{ state: "st", iss: "https://openfinance.difme.local", code: "one-time-code" }]);
    expect(window.location.pathname + window.location.search).toBe("/");
    expect(body().textContent).toContain("isn't yours or has ended");
    expect(body().querySelector("h1")!.textContent).toBe("Bills");
  });
});
