// The app on the sample service: sign in, first run, shop with the best offer, pay into escrow, then earn.
import { afterEach, describe, expect, it } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import OfferMateApp from "../OfferMateApp.vue";
import { sampleApi } from "../fake";

let w: VueWrapper | undefined;
afterEach(() => {
  w?.unmount();
  document.body.innerHTML = "";
});

const body = () => document.body;
function button(text: string, root: ParentNode = body()): HTMLButtonElement {
  const b = [...root.querySelectorAll("button")].find((x) => x.textContent?.replace(/\s+/g, " ").includes(text));
  if (!b) throw new Error(`no button "${text}" in: ${root.textContent?.slice(0, 400)}`);
  return b as HTMLButtonElement;
}
async function click(text: string) {
  button(text).click();
  await flushPromises();
}
async function type(selector: string, value: string) {
  const el = body().querySelector(selector) as HTMLInputElement;
  if (!el) throw new Error(`no ${selector}`);
  el.value = value;
  el.dispatchEvent(new Event("input"));
  await flushPromises();
}
async function start(api = sampleApi()) {
  const host = document.createElement("div");
  document.body.appendChild(host);
  w = mount(OfferMateApp, { props: { api }, attachTo: host });
  await flushPromises();
  return api;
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
    expect(body().textContent).toContain("Priya");
    expect(body().textContent).toContain("Top bank offers");
    expect(body().querySelector("nav.om-tabs [aria-current=page]")?.textContent).toContain("Shop");
  });

  it("buys with the best offer and pays into escrow", async () => {
    const api = sampleApi({ signedIn: { name: "Priya Sharma" } });
    await start(api);
    await click("Smartphone, 256 GB");
    const sheet = body().querySelector("[role=dialog]")!;
    expect(sheet.querySelector("[aria-checked=true]")?.textContent).toContain("HDFC Bank");
    expect(sheet.textContent).toContain("₹66,999");
    await click("Continue · pay ₹66,999");
    expect(body().textContent).toContain("Checkout");
    await type("#om-aline", "12 Park Street");
    await type("#om-acity", "Kolkata");
    await type("#om-apin", "700016");
    await type("#om-aphone", "9876543210");
    await click("Save address");
    await type("#om-upi", "priya@okbank");
    await click("Pay ₹66,999");
    expect(body().textContent).toContain("Approve ₹66,999");
    await click("I approved the payment");
    expect(body().textContent).toContain("safe in escrow");
    await click("Track my order");
    expect(body().textContent).toContain("Cancel and get a refund");
    const [order] = await api.orders();
    expect(order.state).toBe("IN_ESCROW");
  });

  it("filters by search and recognises a pasted link", async () => {
    await start(sampleApi({ signedIn: { name: "Priya" } }));
    await type("input[type=search]", "shoes");
    expect(body().textContent).toContain("Running shoes");
    expect(body().textContent).not.toContain("Smartphone, 256 GB");
    await type("input[type=search]", "https://www.myntra.com/running-shoes/brand/123");
    expect(body().textContent).toContain("From Myntra");
    await type("input[type=search]", "https://myntra.example.com/x");
    expect(body().textContent).toContain("Check the link and try again");
  });

  it("adds a card to earn with and shows requests by city only", async () => {
    await start(sampleApi({ signedIn: { name: "Ravi" } }));
    button("Earn", body().querySelector("nav")!).click();
    await flushPromises();
    await click("Add a card");
    expect(body().querySelector("[role=dialog]")?.textContent).toContain("Secure card form");
    expect(body().querySelector("input[autocomplete=cc-number]")).toBeNull(); // the app never takes a card number
    (body().querySelector("#om-cbank") as HTMLSelectElement).value = "HDFC Bank";
    body().querySelector("#om-cbank")!.dispatchEvent(new Event("change"));
    await type("#om-c4", "4021");
    await click("Add card");
    expect(body().textContent).toContain("Earned so far");
    await click("Requests");
    expect(body().textContent).toContain("Hyderabad");
    expect(body().textContent).not.toContain("Banjara Hills");
    const tv = [...body().querySelectorAll(".om-card")].find((c) => c.textContent?.includes("Hyderabad"))!;
    button("Place it", tv).click();
    await flushPromises();
    expect(body().querySelector("[role=dialog]")?.textContent).toMatch(/Deliver to this address.*Road No\. 12, Banjara Hills/s);
  });

  it("goes back to the welcome screen on log out", async () => {
    await start(sampleApi({ signedIn: { name: "Priya" } }));
    button("Account", body().querySelector("nav")!).click();
    await flushPromises();
    await click("Log out");
    expect(body().textContent).toContain("Bank offers for everyone.");
  });
});
