// The app on the sample service: sign in, give the agent a budget once and let it find and buy through the
// auction, approve what the budget does not cover, follow the order; and as a partner, verify, add a card and start a mandate.
import { afterEach, describe, expect, it } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import OfferMateApp from "../OfferMateApp.vue";
import { AUCTION_MS, sampleApi } from "../fake";
import { noDevice, simulatedDevice, type Device } from "../device";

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
  await click("Give your agent a budget");
  await type("#om-al-order", perOrder);
  await type("#om-al-month", perMonth);
  await type("#om-al-save", minSave);
  expect(button("Sign on this phone", sheet()).disabled).toBe(true); // no card or address yet
  await click("Add an address", sheet());
  await type("#om-aline", "12 Park Street");
  await type("#om-acity", "Kolkata");
  await type("#om-apin", "700016");
  await type("#om-aphone", "9876543210");
  await click("Save address", sheet());
  await click("Add a card", sheet());
  expect(sheet().textContent).toContain("Axis Bank · Visa •• 4417");
  await click("Sign on this phone", sheet());
}

describe("OfferMate", () => {
  it("signs in with a mobile number and a code, then asks for a name", async () => {
    await start();
    expect(body().textContent).toContain("Bank offers for everyone.");
    await click("Continue with mobile number");
    await type("#om-phone", "98765abc43210");
    expect((body().querySelector("#om-phone") as HTMLInputElement).value).toBe("9876543210");
    await click("Send code");
    await type("#om-code", "123456");
    await click("Verify and continue");
    expect(body().textContent).toContain("Welcome to OfferMate");
    await type("#om-name", "Priya Sharma");
    await click("Get started");
    expect(body().textContent).toContain("Your agent");
    expect(body().textContent).toContain("How your agent buys");
    expect(body().querySelector("nav.om-tabs [aria-current=page]")?.textContent).toContain("Agent");
  });

  it("approves a budget once; then the agent runs the auction and buys by itself", async () => {
    let t = Date.now();
    const api = sampleApi({ now: () => t, signedIn: { name: "Priya Sharma" } });
    await start(api);
    await setBudget("70,000", "2,00,000");
    expect(sheet().textContent).toContain("Until your card approves this budget");
    await click("Approve with my card", sheet());
    expect(sheet().textContent).not.toContain("Until your card approves this budget");
    await closeSheet();
    await flushPromises();
    expect(body().textContent).toContain("Budget ₹70,000");

    await ask("Smartwatch with GPS");
    const thread = body().querySelector("article")!;
    expect(thread.textContent).toContain("Inside your budget");
    expect(body().textContent).toContain("Partners are bidding");
    t += AUCTION_MS;
    await wait(450); // the view looks again every 400 ms while the auction runs
    await flushPromises();
    expect(body().textContent).toContain("Your agent is on it.");
    expect(body().textContent).not.toContain("Review and approve");
    const [order] = await api.orders();
    expect(order).toMatchObject({ state: "HELD", route: "exchange" });
    await click("Track the order");
    expect(body().textContent).toContain("Payment held on your card");
    expect(body().textContent).toContain("Proof chain");
  });

  it("asks the shopper when the budget doesn't cover a purchase", async () => {
    let t = Date.now();
    const api = sampleApi({ now: () => t, signedIn: { name: "Priya Sharma" } });
    await start(api);
    await setBudget("70,000", "2,00,000", "10,000");
    await click("Approve with my card", sheet());
    await closeSheet();
    await flushPromises();
    await ask("Smartwatch with GPS");
    expect(body().textContent).toContain("saves less than ₹10,000");
    await click("Go with this");
    t += AUCTION_MS;
    await wait(450);
    await flushPromises();
    await click("Review and approve");
    expect(sheet().textContent).toContain("The shop's bill will be in the partner's name");
    await click("Approve ₹", sheet());
    expect((await api.orders())[0]).toMatchObject({ state: "HELD" });
  });

  it("sends the shopper to a store to buy there, says who pays for it, and shows what the store reports", async () => {
    let t = Date.now();
    const api = sampleApi({ now: () => t, signedIn: { name: "Priya Sharma" } });
    await start(api);
    await click("Compare prices");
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
    expect(body().textContent).toContain("Order reported");
  });

  it("says when a request is for something not served yet", async () => {
    await start(sampleApi({ signedIn: { name: "Priya" } }));
    await setBudget("25,000", "75,000");
    await closeSheet();
    await type("#om-ask", "Book a flight to Goa");
    (body().querySelector("button[aria-label='Ask your agent']") as HTMLButtonElement).click();
    await flushPromises();
    expect(body().textContent).toContain("Coming soon");
    expect(body().textContent).toContain("Travel bookings are coming to OfferMate");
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
    expect(body().textContent).toContain("Paste a link from Amazon, Flipkart, Myntra or Meesho.");
  });

  it("verifies a partner with the wallet, adds a card and starts a mandate", async () => {
    await start(sampleApi({ signedIn: { name: "Ravi" } }));
    await tab("Partner");
    expect(body().textContent).toContain("Never your Aadhaar number");
    await click("Verify");
    expect(body().textContent).toContain("Verified");
    await click("Add a card");
    expect(body().textContent).toContain("Axis Bank · Visa •• 4417");
    await click("Create mandate");
    expect(sheet().textContent).toContain("Deposit held in escrow (5%)");
    expect(sheet().textContent).toContain("₹5,000");
    await click("Add a rule", sheet());
    expect(sheet().textContent).toContain("Skip when the order amount is above ₹20000");
    await click("Check my rules", sheet());
    expect(sheet().textContent).toContain("Skipped by rule 1");
    // nothing starts until the partner accepts what can go wrong with their card
    expect(button("Start the mandate", sheet()).disabled).toBe(true);
    expect(sheet().textContent).toContain("Your bank may block the card");
    await click("I've read this", sheet());
    await click("Start the mandate", sheet());
    expect(body().textContent).toContain("Yield won");
    expect(body().textContent).toContain("Mandate #901");
    // The agent asked for the card mandate; the partner approves it on the card's page, never the agent.
    expect(body().textContent).toContain("Approve on your card");
    expect(body().textContent).not.toContain("Pause");
    await click("Approve on card");
    expect(body().textContent).toContain("the card's page would ask for your passkey");
    await click("Revoke");
    expect(body().textContent).toContain("Ended");
  });

  it("can't approve or sign in a browser without the app", async () => {
    await start(sampleApi({ signedIn: { name: "Priya" } }), noDevice());
    await click("Give your agent a budget");
    expect(sheet().textContent).toContain("Set your budget in the OfferMate app on your phone");
    expect(button("Sign on this phone", sheet()).disabled).toBe(true);
  });

  it("goes back to the welcome screen on log out", async () => {
    await start(sampleApi({ signedIn: { name: "Priya" } }));
    await tab("Account");
    await click("Terms, privacy and help");
    expect(sheet().textContent).toContain("The shop's bill is in the partner's name");
    expect(sheet().textContent).toContain("the grievance contact are not set yet");
    await click("Log out");
    expect(body().textContent).toContain("Bank offers for everyone.");
  });
});
