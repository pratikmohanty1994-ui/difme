import { describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import ConsentsView from "./views/ConsentsView.vue";
import App from "./App.vue";
import { standIn } from "./api";
import { gatewayConsents, plainConsent, simulatedConsents, span, type ConsentsApi } from "./consents";

async function view(api: ConsentsApi = simulatedConsents()) {
  const w = mount(ConsentsView, { props: { api } });
  await flushPromises();
  return w;
}
const click = async (w: Awaited<ReturnType<typeof view>>, test: string) => { await w.get(`[data-test=${test}]`).trigger("click"); await flushPromises(); };

describe("shared data", () => {
  it("is a part of who may act for you", async () => {
    const w = mount(App, { props: { wallet: standIn(), approvals: { initial: async () => null, watch: async () => () => {} } } });
    await flushPromises();
    await w.get("[data-test=tab-mandates]").trigger("click");
    await w.get("[data-test=part-data]").trigger("click");
    await flushPromises();
    expect(w.text()).toContain("Hearth Home Loans");
  });

  it("says all of what is asked before a yes, and gives nothing on a no", async () => {
    const w = await view();
    await click(w, "consent-c-1");
    const said = w.text();
    for (const s of ["your balance and your transactions from", "At most once in a month", "deleted after 7 days", "Only loan analyst may work on it", "a summary of your income and an estimate of what you can afford",
      "can't do anything with the result by themselves", "keep an estimate of what you can afford for up to 1 day", "train an AI model on it"]) expect(said).toContain(s);
    await click(w, "consent-no");
    expect(w.text()).toContain("Hearth Home Loans got nothing.");
    const y = await view();
    await click(y, "consent-c-1");
    await click(y, "consent-yes");
    await click(y, "consent-c-1");
    expect(y.get("[data-test=consent-receipt]").text()).toContain("sent your data, locked");
  });

  it("shows what was done and stops it", async () => {
    const w = await view();
    await click(w, "consent-c-2");
    expect(w.get("[data-test=consent-receipt]").text()).toContain("worked out a summary of your income");
    await click(w, "consent-end");
    await click(w, "consent-end-confirm");
    expect(w.text()).toContain("Any agent at work was stopped");
    expect(w.get("[data-test=consent-receipt]").text()).toContain("Your data was deleted.");
    expect(w.find("[data-test=consent-end]").exists()).toBe(false);
  });

  it("signs a yes over the whole consent and sends a no without a signature", async () => {
    const [c] = await simulatedConsents().list();
    const sent: unknown[][] = [], cmds: unknown[][] = [];
    const api = gatewayConsents(async (m, p, b) => { sent.push([m, p, b]); return { status: 200, body: JSON.stringify({ consents: [c] }) }; },
      (async (n: string, a?: unknown) => { cmds.push([n, a]); return n === "holder_identity" ? { jwk: { kty: "EC" } } : { eventJws: "e", deviceEat: "d" }; }) as never);
    expect(await api.list()).toEqual([c]);
    await api.decide(c, true);
    expect(cmds).toEqual([["holder_identity", undefined], ["permission_confirm", { statement: c.statement }]]);
    expect(sent[1]).toEqual(["POST", "/aa/v1/customer/consents/c-1/decision", { approve: true, holder_jwk: { kty: "EC" }, surface_event: { event_jws: "e", device_eat: "d" } }]);
    await api.decide(c, false);
    expect(sent[2][2]).toEqual({ approve: false });
    expect(cmds.length).toBe(2);
    const no = gatewayConsents(async () => ({ status: 502, body: JSON.stringify({ title: "the record of what was done doesn't add up, so it isn't shown" }) }));
    await expect(no.receipt("c-1")).rejects.toThrow("The record of what was done doesn't add up");
  });

  it("puts a consent without processing, and times, in words", async () => {
    const [c] = await simulatedConsents().list();
    const { processing: _, ...plain } = c.statement;
    expect(plainConsent(plain).agents).toEqual(["No AI agent may use this data"]);
    expect([span(3_600), span(5_400), span(172_800), span(90)]).toEqual(["1 hour", "90 minutes", "2 days", "90 seconds"]);
  });
});
