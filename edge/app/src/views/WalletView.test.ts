import { describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import App from "./WalletView.vue";
import { standIn } from "../api";

describe("wallet screen (offline pay)", () => {
  it("shows balance and rights, pays offline and lists the pending payment", async () => {
    const w = mount(App, { props: { api: standIn() } });
    await flushPromises();
    expect(w.get("[data-test=balance]").text()).toContain("10,000.00");
    expect(w.get("[data-test=rights]").text()).toContain("2,000.00");
    await w.get("input[name=payee]").setValue("Chai stall");
    await w.get("input[name=amount]").setValue("150.50");
    await w.get("form").trigger("submit");
    await flushPromises();
    expect(w.get("[role=status]").text()).toContain("Chai stall");
    expect(w.get("[data-test=rights]").text()).toContain("1,849.50");
    expect(w.get("[data-test=pending]").text()).toContain("1 payment");
    expect(w.get("[aria-label=payments]").text()).toContain("waiting for the bank");
  });

  it("refuses a payment above the offline rights", async () => {
    const w = mount(App, { props: { api: standIn() } });
    await flushPromises();
    await w.get("input[name=payee]").setValue("Shop");
    await w.get("input[name=amount]").setValue("5000");
    await w.get("form").trigger("submit");
    await flushPromises();
    expect(w.get("[role=alert]").text()).toContain("not enough offline spending rights");
    expect(w.get("[data-test=rights]").text()).toContain("2,000.00");
  });

  it("offers to link the phone until the wallet belongs to an account", async () => {
    const s = await standIn().status();
    let linked = false;
    const api = { ...standIn(), status: async () => ({ ...s, walletId: linked ? "0b5e1f3a-9d2c-3c4d-8e5f-6a7b8c9d0e1f" : s.walletId }), link: async () => { linked = true; return { state: "LINKED" as const, status: s }; } };
    const w = mount(App, { props: { api } });
    await flushPromises();
    await w.get("[data-test=link]").trigger("click");
    await flushPromises();
    expect(w.get("[role=status]").text()).toContain("may now pay");
    expect(w.find("[data-test=link]").exists()).toBe(false);
  });

  it("says what a sync left waiting, and why", async () => {
    const s = { ...(await standIn().status()), hubConfigured: true, lastSync: { attempted: 2, accepted: 1, duplicate: 0, rejected: 0, retryLater: 1, lastError: "the bank does not know this phone", refusedLater: 0, catchUpError: null } };
    const w = mount(App, { props: { api: { ...standIn(), status: async () => s, sync: async () => s } } });
    await flushPromises();
    await w.findAll("button").find((b) => b.text().includes("Sync"))!.trigger("click");
    await flushPromises();
    expect(w.get("[role=alert]").text()).toBe("1 payment(s) still waiting: the bank does not know this phone");
  });

  it("says which earlier payments the bank refused since", async () => {
    const base = await standIn().status();
    const pay = (status: string) => ({ id: status, payee: "Shop", amountMinor: 100, currency: "INR", createdMs: 0, status });
    const s = { ...base, hubConfigured: true, payments: [pay("REFUSED"), pay("SETTLED")],
      lastSync: { attempted: 0, accepted: 0, duplicate: 0, rejected: 0, retryLater: 0, lastError: null, refusedLater: 1, catchUpError: "the hub's core is unavailable" } };
    const w = mount(App, { props: { api: { ...standIn(), status: async () => s, sync: async () => s } } });
    await flushPromises();
    await w.findAll("button").find((b) => b.text().includes("Sync"))!.trigger("click");
    await flushPromises();
    expect(w.get("[role=status]").text()).toBe("Synced: 0 accepted, 0 refused. 1 payment(s) from before were refused by the bank and not paid. What became of earlier payments is not known yet: the hub's core is unavailable.");
    expect(w.get("[aria-label=payments]").text()).toContain("refused by the bank, not paid");
    expect(w.get("[aria-label=payments]").text()).toContain("paid");
  });

  it("shows the attestation result", async () => {
    const w = mount(App, { props: { api: standIn() } });
    await flushPromises();
    await w.findAll("button").find((b) => b.text().includes("attestation"))!.trigger("click");
    await flushPromises();
    expect(w.get("[data-test=selfcheck]").text()).toContain("not passed");
  });

  it("opens the embedded ShopBot and Buying Partner apps through the wallet", async () => {
    const opened: string[] = [];
    const api = { ...standIn(), openApp: async (name: string) => { opened.push(name); } };
    const w = mount(App, { props: { api } });
    await flushPromises();
    await w.get("[data-test=open-shopbot]").trigger("click");
    await w.get("[data-test=open-investor]").trigger("click");
    expect(opened).toEqual(["shopbot", "investor"]);
    // outside the app (browser stand-in) it says where they open
    const b = mount(App, { props: { api: standIn() } });
    await flushPromises();
    await b.get("[data-test=open-shopbot]").trigger("click");
    await flushPromises();
    expect(b.get("[role=alert]").text()).toContain("inside the DIFME wallet app");
  });
});
