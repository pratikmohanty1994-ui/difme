import { describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import App from "./App.vue";
import { standIn } from "./api";
import { gatewayPermissions, outcome, parseLink, plain, simulatedPermissions, type PermissionsApi } from "./permissions";

const LINK = "dev.difme.bank:/permissions/approve?client_id=trip&request_uri=urn%3Aietf%3Aparams%3Aoauth%3Arequest_uri%3Ax.y";
const app = (permissions: PermissionsApi, link: string | null = null, more = {}) =>
  mount(App, { props: { wallet: standIn(), permissions, approvals: { initial: async () => link, watch: async () => () => {} }, ...more } });

async function apps(permissions = simulatedPermissions()) {
  const w = app(permissions);
  await flushPromises();
  await w.get("[data-test=tab-mandates]").trigger("click");
  await w.get("[data-test=part-apps]").trigger("click");
  await flushPromises();
  return w;
}
const click = async (w: ReturnType<typeof app>, test: string) => { await w.get(`[data-test=${test}]`).trigger("click"); await flushPromises(); };

describe("connected apps", () => {
  it("opens on an agent's request, says what it asks, and gives access only on a yes", async () => {
    const w = app(simulatedPermissions(), LINK);
    await flushPromises();
    expect(w.text()).toContain("Trip Planner asks for access");
    expect(w.text()).toContain("₹8,000.00 is set aside");
    expect(w.text()).toContain("It may raise a dispute without asking you. Everything else waits for your yes.");
    await click(w, "request-no");
    expect(w.text()).toContain("Trip Planner got nothing.");
    expect(w.find("[data-test=permission-g-3]").exists()).toBe(false);
    const y = app(simulatedPermissions(), LINK);
    await flushPromises();
    await click(y, "request-yes");
    expect(y.find("[data-test=permission-g-3]").exists()).toBe(true);
  });

  it("shows the request only after sign-in", async () => {
    let opened = 0;
    const api = simulatedPermissions();
    const w = app({ ...api, open: (l) => { opened++; return api.open(l); } }, LINK, { signIn: async () => {} });
    await flushPromises();
    expect(opened).toBe(0);
    await click(w, "sign-in");
    expect(opened).toBe(1);
    expect(w.find("[data-test=permission-request]").exists()).toBe(true);
  });

  it("answers a payment that waits, and ends a permission with what waits under it", async () => {
    const w = await apps();
    expect(w.get("[data-test=hold-h-1]").text()).toContain("₹1,499.00");
    await click(w, "hold-yes");
    expect(w.find("[data-test=hold-h-1]").exists()).toBe(false);
    await click(w, "permission-g-1");
    expect(w.get("[data-test=headroom]").text()).toContain("₹2,650.00");
    await click(w, "end");
    await click(w, "end-confirm");
    expect(w.text()).toContain("Pantry Helper can't use your account any more");
    expect(w.find("[data-test=end]").exists()).toBe(false);
  });

  it("signs a yes over the statement shown, sends a no without a signature, and returns to the agent", async () => {
    const sent: [string, string, unknown][] = [];
    const cmds: [string, unknown][] = [];
    const statement = { approval_id: "a/1", client_name: "X", authorization_details: [] };
    const api = gatewayPermissions(async (m, p, b) => {
      sent.push([m, p, b]);
      return { status: 200, body: JSON.stringify(p.endsWith("/approvals") ? { statement } : { redirect: "https://agent.example/cb?code=c" }) };
    }, (async (c: string, a?: unknown) => { cmds.push([c, a]); return c === "holder_identity" ? { jwk: { kty: "EC" } } : { eventJws: "e", deviceEat: "d" }; }) as never);
    const s = await api.open(LINK);
    expect(sent[0]).toEqual(["POST", "/of/v1/customer/approvals", { client_id: "trip", request_uri: "urn:ietf:params:oauth:request_uri:x.y" }]);
    await api.decide(s, true);
    expect(cmds).toEqual([["holder_identity", undefined], ["permission_confirm", { statement }], ["agent_return", { url: "https://agent.example/cb?code=c" }]]);
    expect(sent[1]).toEqual(["POST", "/of/v1/customer/approvals/a%2F1/decision", { approve: true, holder_jwk: { kty: "EC" }, surface_event: { event_jws: "e", device_eat: "d" } }]);
    await api.decide(s, false);
    expect(sent[2][2]).toEqual({ approve: false });
    expect(cmds.slice(3).map((c) => c[0])).toEqual(["agent_return"]);
  });

  it("says why the bank refused, and reads only its own links", async () => {
    const api = gatewayPermissions(async () => ({ status: 409, body: JSON.stringify({ title: "the request was answered or has expired" }) }));
    await expect(api.open(LINK)).rejects.toThrow("The request was answered or has expired");
    expect(() => parseLink("https://evil.example/?client_id=a&request_uri=b")).toThrow(/isn't a request/);
    const w = app({ ...simulatedPermissions(), open: api.open }, LINK);
    await flushPromises();
    expect(w.get("[role=alert]").text()).toContain("has expired");
  });

  it("says what came of a yes to a service request, not only that it was sent", () => {
    const h = { kind: "service", hold_id: "h", grant_id: "g", client_id: "c", client_name: "C", expires_at: 1, verb: "open_deposit", request: {} } as const;
    expect(outcome(h, true, { state: "DONE", simulated: false })).toBe("Confirmed. The bank has done it.");
    expect(outcome(h, true, { state: "REFUSED", reason: "not enough money" })).toContain("didn't do it: not enough money");
    expect(outcome(h, true, { state: "ACCEPTED" })).toContain("hasn't answered yet");
    expect(outcome({ ...h, verb: "stop_cheque" }, true, { state: "DONE", simulated: true })).toContain("nothing acts on it");
    expect(outcome(h, false, { state: "REFUSED" })).toBe("Declined. Nothing was done.");
  });

  it("never promises fewer prompts than the gateway gives", () => {
    const pay = { type: "payment_initiation", rail: "recurring", payee: "p", category: "c_d", currency: "INR", not_after: 1, per_payment_minor: 100, per_period_minor: 200, period: "week", period_count: 1, total_minor: 200 } as const;
    expect(plain({ ...pay, mode: "authorised" }).asks).toBe("Every payment waits for your yes.");
    expect(plain({ ...pay, mode: "autonomous" }).lines).toContain("Up to ₹2.00 a week, for 1 week");
    expect(plain({ type: "service_initiation", mode: "user_consented", verbs: ["stop_cheque"] }).asks).toBe("Each request waits for your yes.");
  });
});
