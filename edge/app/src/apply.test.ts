import { describe, expect, it } from "vitest";
import { mount, flushPromises } from "@vue/test-utils";
import ApplyView from "./views/ApplyView.vue";
import { gatewayApply, simulatedApply } from "./apply";
import { simulatedCredentials } from "./credentials";

describe("open an account (ADR-035 §1)", () => {
  it("shares the identity first, then takes the Form.io application", async () => {
    const w = mount(ApplyView, { props: { apply: simulatedApply(), credentials: simulatedCredentials() } });
    expect(w.find("[data-test=formio]").exists()).toBe(false);
    await w.get("[data-test=share-identity]").trigger("click");
    await flushPromises();
    const consent = w.get("[data-test=consent]");
    expect(consent.get("[data-test=verifier]").text()).toBe("vc.difme.local");
    expect(consent.text()).toContain("Masked UID");
    expect(consent.text()).not.toMatch(/\d{12}/);
    expect(w.find("[data-test=formio]").exists()).toBe(false);
    await w.get("[data-test=consent-approve]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=shared]").text()).toContain("simulated");
    // the demo fills in its made-up person, and gives no consent for them
    expect((w.get("input[name=pan]").element as HTMLInputElement).value).toBe("ABCPS1201K");
    expect(w.findAll("input[type=checkbox]").every((b) => !(b.element as HTMLInputElement).checked)).toBe(true);
    await w.get("input[name=holderName]").setValue("Priya Sharma");
    await w.get("select[name=productCode]").setValue("difme-sb-basic");
    await w.get("input[name=path][value=CAPPED_OTP_EKYC]").setValue(true);
    await w.get("input[name=pan]").setValue("ABCPS1201K");
    await w.get("input[name=dateOfBirth]").setValue("1990-01-31");
    await w.get("input[name=mobile]").setValue("9876543210");
    for (const k of ["taxResidentIndiaOnly", "acceptCharges", "acceptTerms", "consentKyc"]) await w.get(`input[name=${k}]`).setValue(true);
    await w.get("[data-test=formio]").trigger("submit");
    await flushPromises();
    expect(w.get("[data-test=message]").text()).toContain("simulated");
    expect(w.find("[data-test=read-documents]").exists()).toBe(false);
    await w.get("[data-test=send-message]").trigger("click");
    await flushPromises();
    expect(w.find("[data-test=message]").exists()).toBe(false);
    expect(w.get("[data-test=application]").text()).toContain("Your account is open");
    expect(w.get("[data-test=application]").attributes("data-status")).toBe("CAPPED");
    await w.get("[data-test=read-documents]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=documents]").text()).toContain("DOCUMENTS TO SIGN");
    await w.get("[data-test=sign]").trigger("click");
    await flushPromises();
    expect(w.find("[data-test=documents]").exists()).toBe(false);
    expect(w.find("[data-test=read-documents]").exists()).toBe(false);
  });

  it("shares nothing when the customer declines", async () => {
    const creds = simulatedCredentials();
    const w = mount(ApplyView, { props: { apply: simulatedApply(), credentials: creds } });
    await w.get("[data-test=share-identity]").trigger("click");
    await flushPromises();
    await w.get("[data-test=consent-decline]").trigger("click");
    await flushPromises();
    expect(w.find("[data-test=consent]").exists()).toBe(false);
    expect(w.find("[data-test=formio]").exists()).toBe(false);
    expect(w.get("[data-test=declined]").text()).toContain("Nothing was shared");
    await expect(creds.answerRequest()).rejects.toThrow("no presentation request open");
  });

  it("signs exactly the text it showed, on the phone", async () => {
    const calls: [string, string, unknown][] = [], confirmed: unknown[] = [];
    const text = "Interest: 3.00% a year\nBalance to keep: \u20b910,000";
    const api = gatewayApply(async (m, p, b) => {
      calls.push([m, p, b]);
      if (m === "GET") return { status: 200, body: JSON.stringify({ reference: "ref-1", text, digest: "what the bank says" }) };
      return (b as { txnId?: string }).txnId ? { status: 200, body: '{"state":"signed"}' } : { status: 202, body: '{"state":"sent","txnId":"t1"}' };
    }, { holder: async () => ({ jwk: { kty: "EC" } }), confirm: async (...a) => { confirmed.push(a); return { eventJws: "e", deviceEat: "d" }; } });
    expect(await api.sign("c-1", await api.documents("c-1"))).toEqual({ state: "sent", txnId: "t1" });
    const { createHash } = await import("node:crypto");
    expect(confirmed).toEqual([["esign", "ref-1", createHash("sha256").update(text, "utf8").digest("base64url")]]);
    expect(calls[1]).toEqual(["POST", "/bank/v1/kyc/applications/c-1/esign", { holderJwk: { kty: "EC" }, surfaceEvent: { event_jws: "e", device_eat: "d" } }]);
    expect((await api.signature("c-1", "t1")).state).toBe("signed");
  });

  it("calls the bank's customer routes through the shell", async () => {
    const calls: [string, string, unknown, string | undefined][] = [];
    const call = async (m: string, p: string, b?: unknown, k?: string) => {
      calls.push([m, p, b, k]);
      if (p.endsWith("/presentations")) return { status: 201, body: JSON.stringify({ requestId: "r1", authorizationRequest: "openid4vp://?x", expiresAt: 1 }) };
      if (m === "POST") return { status: 202, body: JSON.stringify({ applicationId: "c-r1" }) };
      return { status: 404, body: JSON.stringify({ title: "no such application" }) };
    };
    const api = gatewayApply(call, { holder: async () => ({ jwk: {} }), confirm: async () => ({ eventJws: "", deviceEat: "" }) });
    expect((await api.presentation()).requestId).toBe("r1");
    expect((await api.submit("r1", "code-code-code-code", { holderName: "P" })).applicationId).toBe("c-r1");
    await expect(api.status("c-r1")).rejects.toThrow("no such application");
    expect(calls.map((c) => `${c[0]} ${c[1]}`)).toEqual(["POST /bank/v1/kyc/presentations", "POST /bank/v1/kyc/applications", "GET /bank/v1/kyc/applications/c-r1"]);
    expect(calls[0][3]).toMatch(/^kycp-/);
    expect(calls[1][2]).toEqual({ requestId: "r1", responseCode: "code-code-code-code", form: { holderName: "P" } });
  });
});
