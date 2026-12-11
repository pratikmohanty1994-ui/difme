import { describe, expect, it } from "vitest";
import { fromWireOrder, gatewayInvest, riskLabel, simulatedInvest, units, unitsFor, type BankCall } from "./invest";

describe("mutual funds", () => {
  it("rounds units down to 4 places, as mf-sim does", () => {
    expect(unitsFor(500_000, 198_220_000)).toBe(252_244);
    expect(units(252_245)).toBe("25.2245");
    expect(riskLabel(6)).toBe("Very high");
    expect(riskLabel(9)).toBe("unknown");
  });

  it("buys, opens one folio per fund house, offers its credential once, and registers a SIP", async () => {
    const m = simulatedInvest();
    const low = await m.order("SIM-BAF-01", 10_000);
    expect(low.status).toBe("refused");
    const a = await m.order("SIM-IDX-01", 500_000);
    expect(a.status).toBe("allotted");
    expect(a.credentialOffer?.type).toBe("MutualFundFolioVC");
    const b = await m.order("SIM-LC-01", 100_000);
    expect(b.folioRef).toBe(a.folioRef);
    expect(b.credentialOffer).toBeUndefined();
    expect(Object.keys((await m.folio(a.folioRef)).unitsX4)).toEqual(["SIM-IDX-01", "SIM-LC-01"]);
    await expect(m.registerSip(a.folioRef, "SIM-CB-01", 100_000, 5)).rejects.toThrow(/amc-sim-b/);
    await expect(m.registerSip(a.folioRef, "SIM-IDX-01", 100_000, 31)).rejects.toThrow(/1-28/);
    const p = await m.registerSip(a.folioRef, "SIM-IDX-01", 100_000, 5);
    expect(p.status).toBe("active");
    expect(p.credentialOffer?.type).toBe("SIPMandateVC");
    expect((await m.order("SIM-SC-01", 99_000_000)).status).toBe("payment_failed");
  });

  it("talks mf-sim's wire format through the gateway and never names the investor itself", async () => {
    const sent: { method: string; path: string; body?: unknown; key?: string }[] = [];
    const call: BankCall = async (method, path, body, key) => {
      sent.push({ method, path, body, key });
      if (path === "/mf/v1/investor/orders") {
        return { status: 422, body: JSON.stringify({ order_id: "o1", scheme_code: "SIM-IDX-01", amount_minor: 1, folio_ref: "", units_x1e4: 0, nav_paise_x1e4: 1, status: "refused", reasons: ["KRA on hold"], simulated: true }) };
      }
      return { status: 401, body: "{}" };
    };
    const g = gatewayInvest(call);
    const o = await g.order("SIM-IDX-01", 500_000);
    expect(o.status).toBe("refused");
    expect(o.reasons).toEqual(["KRA on hold"]);
    expect(sent[0].body).not.toHaveProperty("investor_ref");
    expect(sent[0].body).not.toHaveProperty("investor_account");
    expect(sent[0].key).toBe((sent[0].body as { order_id: string }).order_id);
    await expect(g.schemes()).rejects.toThrow(/401/);
  });

  it("sends the SID hash the investor was shown with the catalogue", async () => {
    const sent: unknown[] = [];
    const call: BankCall = async (method, path, body) => {
      if (path === "/mf/v1/schemes") return { status: 200, body: JSON.stringify([{ code: "SIM-LC-01", name: "n", amc: "a", category: "c", riskometer: 6, expense_ratio_bps: 95, nav_paise_x1e4: 1, plan: "direct", min_order_minor: 1, simulated: true, isin: "INFSIMMLC01X", sid_sha256: "ab".repeat(32) }]) };
      sent.push(body);
      return { status: 201, body: JSON.stringify({ order_id: "o", scheme_code: "SIM-LC-01", amount_minor: 1, folio_ref: "F", units_x1e4: 1, nav_paise_x1e4: 1, status: "allotted", simulated: true }) };
    };
    const g = gatewayInvest(call);
    expect((await g.schemes())[0].isin).toBe("INFSIMMLC01X");
    await g.order("SIM-LC-01", 100);
    expect(sent[0]).toMatchObject({ sid_sha256: "ab".repeat(32) });
  });

  it("reads an accepted order whose transfer has not completed as pending", async () => {
    const call: BankCall = async () => ({ status: 202, body: JSON.stringify({ order_id: "o2", scheme_code: "SIM-LC-01", amount_minor: 500_000, folio_ref: "", units_x1e4: 0, nav_paise_x1e4: 1, status: "pending_settlement", reasons: ["units are allotted when the transfer completes"], simulated: true }) });
    const o = await gatewayInvest(call).order("SIM-LC-01", 500_000);
    expect(o.status).toBe("pending_settlement");
    expect(o.unitsX4).toBe(0);
  });

  it("maps the credential offer an order carries", () => {
    const o = fromWireOrder({ order_id: "o", scheme_code: "S", amount_minor: 1, folio_ref: "F", units_x1e4: 1, nav_paise_x1e4: 1, status: "allotted", credential_offer: { type: "MutualFundFolioVC", offer_link: "openid-credential-offer://?x", tx_code: "1" }, simulated: true });
    expect(o.credentialOffer).toEqual({ type: "MutualFundFolioVC", link: "openid-credential-offer://?x", txCode: "1" });
  });
});
