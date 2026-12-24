import { describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { gatewayDelegation, uuid7, type Decision, type DeviceSigner, type Limit, type LimitDraft, type TaskView } from "./delegation";
import { simulatedBank } from "./bank";
import type { BankCall } from "./invest";
import TaskDelegation from "./views/TaskDelegation.vue";

const D = "/bank/v1/delegation";
const TASK = "01938f2a-7c00-7abc-8def-0123456789ab";
const KID = "k".repeat(43);
const UUID7 = /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

const view = (over: Partial<TaskView> = {}): TaskView => ({
  task_id: TASK, state: "OPEN", spec_digest: "dg", provider: null, max_fee_minor: 500_000, collateral_bond_minor: 10_000,
  fee_minor: null, paid_minor: 0, refunded_minor: 0, slashed_minor: 0, expires_at: 2_000_000_000, receipt_id: null, ...over,
});

const decision: Decision = {
  intent_id: TASK, round: 1, route: "market", status: "draft", reason: "drafted from a pack template", missing: [],
  spec: { task_id: TASK, max_fee_minor: 500_000, collateral_bond_minor: 10_000, currency: "INR", expires_at: 2_000_000_000, objective: "x", verification: { tier: 2 } },
  spec_jcs: "eyJ9", spec_digest: "dg", audit: { findings: [], counterexamples: [], caveat: "formal checks", headroom_minor: 0 },
};

const MANDATE = "01938f2a-7c00-7abc-9def-0123456789ab";
const limit = (over: Partial<Limit> = {}): Limit => ({
  mandate_id: MANDATE, currency: "INR", per_task_minor: 500_000, total_minor: 1_000_000, used_minor: 0, left_minor: 1_000_000, expires_at: 2_000_000_000, ...over,
});
const limitDraft: LimitDraft = {
  mandate_id: MANDATE, terms: "Within this limit…", mandate: { exp: 2_000_000_000, policy_constraints: { currency: "INR", max_order_minor: 500_000, cap_minor: 1_000_000 } },
};

function facade(replies: Record<string, unknown>) {
  const calls: { method: string; path: string; body: unknown; key?: string }[] = [];
  const call: BankCall = async (method, path, body, key) => {
    calls.push({ method, path, body, key });
    const r = replies[`${method} ${path}`];
    if (r === undefined) return { status: 404, body: JSON.stringify({ error: "not_found", message: "no such task" }) };
    return { status: 200, body: JSON.stringify(r) };
  };
  return { call, calls };
}

function device(kid = KID): DeviceSigner & { signed: string[] } {
  const signed: string[] = [];
  return {
    signed,
    holder: async () => ({ jwk: { kty: "EC", crv: "P-256", x: "x", y: "y" } }),
    signTask: async (jcs, digest) => {
      signed.push(`${jcs} ${digest}`);
      return { jws: `h.${jcs}.s`, kid };
    },
    signMandate: async (m) => {
      signed.push(JSON.stringify(m));
      return { jws: "h.limit.s", digest: "ld" };
    },
    confirm: async (action, id, digest) => {
      signed.push(`${action} ${id} ${digest ?? ""}`);
      return { eventJws: "event", deviceEat: "eat" };
    },
  };
}

describe("delegation through the bank's facade", () => {
  it("makes RFC 9562 version 7 ids in time order", () => {
    const a = uuid7(1_700_000_000_000), b = uuid7(1_700_000_000_001);
    expect(a).toMatch(UUID7);
    expect(a.slice(0, 13) < b.slice(0, 13)).toBe(true);
  });

  it("registers the device key, signs the audited bytes on the device and opens", async () => {
    const f = facade({ [`POST ${D}/keys`]: { kid: KID, principal: "p" }, [`POST ${D}/tasks`]: view() });
    const dev = device();
    const t = await gatewayDelegation(f.call, dev).open(decision);
    expect(t.state).toBe("OPEN");
    expect(f.calls[0]).toMatchObject({ path: `${D}/keys`, body: { jwk: { kty: "EC" } } });
    expect(dev.signed).toEqual(["eyJ9 dg"]);
    expect(f.calls[1]).toMatchObject({ path: `${D}/tasks`, body: { jws: "h.eyJ9.s" } });
    expect(f.calls.every((c) => c.key && UUID7.test(c.key))).toBe(true);
  });

  it("refuses to sign what is not a clean draft, or with a key the bank does not hold for this customer", async () => {
    const f = facade({ [`POST ${D}/keys`]: { kid: KID, principal: "p" } });
    await expect(gatewayDelegation(f.call, device()).open({ ...decision, status: "needs_changes" })).rejects.toThrow("clean draft");
    await expect(gatewayDelegation(f.call, device("o".repeat(43))).open(decision)).rejects.toThrow("not the one registered");
    expect(f.calls.some((c) => c.path === `${D}/tasks`)).toBe(false);
  });

  it("funds the awarded task with the exact ceiling, digest and provider it shows", async () => {
    const f = facade({ [`POST ${D}/tasks/${TASK}/fund`]: view({ state: "FUNDED", provider: "spiffe://p" }) });
    const d = gatewayDelegation(f.call, device());
    expect(() => d.fund(view(), 11)).toThrow("award the task");
    await d.fund(view({ provider: "spiffe://p" }), 11);
    expect(f.calls[0].body).toEqual({ from_account_id: 11, expected_max_fee_minor: 500_000, expected_spec_digest: "dg", provider: "spiffe://p" });
  });

  it("signs the limit as drafted, confirms its digest on the device and registers it", async () => {
    const f = facade({ [`POST ${D}/limits`]: limitDraft, [`POST ${D}/limits/${MANDATE}/register`]: { limit: limit() }, [`POST ${D}/limits/${MANDATE}/revoke`]: { limit: null } });
    const dev = device();
    const d = gatewayDelegation(f.call, dev);
    const draft = await d.draftLimit(500_000, 1_000_000, 30);
    expect(f.calls[0].body).toEqual({ jwk: { kty: "EC", crv: "P-256", x: "x", y: "y" }, per_task_minor: 500_000, total_minor: 1_000_000, valid_days: 30 });
    expect(dev.signed).toEqual([]);                                          // nothing is signed before the review
    expect(await d.approveLimit(draft)).toMatchObject({ left_minor: 1_000_000 });
    expect(dev.signed).toEqual([JSON.stringify(limitDraft.mandate), `register ${MANDATE} ld`]);
    expect(f.calls[1].body).toEqual({ jws: "h.limit.s", event_jws: "event", device_eat: "eat" });
    expect(await d.revokeLimit(MANDATE)).toBeNull();
    expect(dev.signed[2]).toBe(`revoke ${MANDATE} `);
  });

  it("shows the facade's refusal", async () => {
    const d = gatewayDelegation(facade({}).call, device());
    await expect(d.task(TASK)).rejects.toThrow("no such task");
  });
});

describe("the exchange request screen", () => {
  it("drafts, signs on the device, awards and funds, each on a tap", async () => {
    const opened = view(), awarded = view({ provider: "spiffe://difme.local/ns/p/sa/a" }), funded = { ...awarded, state: "FUNDED" as const };
    const f = facade({
      [`GET ${D}/limits`]: { limit: null }, [`POST ${D}/limits`]: limitDraft, [`POST ${D}/limits/${MANDATE}/register`]: { limit: limit() },
      [`GET ${D}/templates`]: { market: [{ pack: "software", template: "app", version: "1", title: "Software change", tier: 2, params: { max_fee_minor: { min: 1000, max: 900_000, description: "Fee ceiling (paise)" } } }] },
      [`POST ${D}/intents`]: decision, [`POST ${D}/keys`]: { kid: KID, principal: "p" }, [`POST ${D}/tasks`]: opened,
      [`POST ${D}/tasks/${TASK}/award`]: awarded, [`POST ${D}/tasks/${TASK}/fund`]: funded,
    });
    const bank = simulatedBank();
    const w = mount(TaskDelegation, { props: { delegation: gatewayDelegation(f.call, device()), bank, now: () => 1_900_000_000_000 } });
    await flushPromises();
    // no limit yet: nothing can be asked for before the customer sets one
    expect(w.find("#objective").exists()).toBe(false);
    await w.get("#per-task").setValue("5,000");
    await w.get("#total").setValue("10,000");
    await w.get("form").trigger("submit");
    await flushPromises();
    expect(w.get("[data-test=limit-review]").text()).toContain("₹10,000.00");
    await w.get("[data-test=approve-limit]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=limit]").text()).toContain("₹10,000.00 of ₹10,000.00");

    await w.get("#objective").setValue("Track my shop's stock");
    await w.get("#template").setValue("software/app");
    await w.get("#template").trigger("change");
    await w.get("#p-max_fee_minor").setValue("500000");
    await w.get("form").trigger("submit");
    await flushPromises();
    const intent = f.calls.find((c) => c.path === `${D}/intents`)!.body as Record<string, unknown>;
    expect(intent).toMatchObject({ open_mandate_id: MANDATE, pack: "software", template: "app", params: { max_fee_minor: 500_000 }, collateral_bond_minor: 0 });
    expect(intent).not.toHaveProperty("buyer");
    expect(f.calls.some((c) => c.path === `${D}/tasks`)).toBe(false);          // nothing is opened before the tap

    await w.get("[data-test=sign]").trigger("click");
    await flushPromises();
    await w.get("[data-test=award]").trigger("click");
    await flushPromises();
    await w.get("[data-test=fund]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=task]").text()).toContain("FUNDED");
    const fund = f.calls.find((c) => c.path.endsWith("/fund"))!.body as Record<string, unknown>;
    expect(fund).toMatchObject({ expected_max_fee_minor: 500_000, provider: awarded.provider });
    expect(w.find("[data-test=refund]").exists()).toBe(false);               // not before expiry
  });
});
