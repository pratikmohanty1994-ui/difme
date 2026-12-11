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
    expect(w.get("[data-test=shared]").text()).toContain("simulated");
    await w.get("input[name=holderName]").setValue("Priya Sharma");
    await w.get("select[name=productCode]").setValue("difme-sb-basic");
    await w.get("input[name=path][value=CAPPED_OTP_EKYC]").setValue(true);
    for (const k of ["taxResidentIndiaOnly", "acceptCharges", "acceptTerms", "consentKyc"]) await w.get(`input[name=${k}]`).setValue(true);
    await w.get("[data-test=formio]").trigger("submit");
    await flushPromises();
    expect(w.get("[data-test=application]").text()).toContain("CAPPED");
  });

  it("says so when the wallet cannot answer", async () => {
    const { answer: _drop, ...noAnswer } = simulatedCredentials();
    const w = mount(ApplyView, { props: { apply: simulatedApply(), credentials: noAnswer } });
    await w.get("[data-test=share-identity]").trigger("click");
    await flushPromises();
    expect(w.get("[role=alert]").text()).toContain("cannot answer");
  });

  it("calls the bank's customer routes through the shell", async () => {
    const calls: [string, string, unknown, string | undefined][] = [];
    const call = async (m: string, p: string, b?: unknown, k?: string) => {
      calls.push([m, p, b, k]);
      if (p.endsWith("/presentations")) return { status: 201, body: JSON.stringify({ requestId: "r1", authorizationRequest: "openid4vp://?x", expiresAt: 1 }) };
      if (m === "POST") return { status: 202, body: JSON.stringify({ applicationId: "c-r1" }) };
      return { status: 404, body: JSON.stringify({ title: "no such application" }) };
    };
    const api = gatewayApply(call);
    expect((await api.presentation()).requestId).toBe("r1");
    expect((await api.submit("r1", "code-code-code-code", { holderName: "P" })).applicationId).toBe("c-r1");
    await expect(api.status("c-r1")).rejects.toThrow("no such application");
    expect(calls.map((c) => `${c[0]} ${c[1]}`)).toEqual(["POST /bank/v1/kyc/presentations", "POST /bank/v1/kyc/applications", "GET /bank/v1/kyc/applications/c-r1"]);
    expect(calls[0][3]).toMatch(/^kycp-/);
    expect(calls[1][2]).toEqual({ requestId: "r1", responseCode: "code-code-code-code", form: { holderName: "P" } });
  });
});
