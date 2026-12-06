import { describe, expect, it } from "vitest";
import { fineractDate, fromFineractSavings, parseAmount, simulatedBank, surfaceEvent, toMinor, tptTransferBody } from "./bank";

describe("Fineract self-service mapping", () => {
  it("keeps money in integer minor units", () => {
    expect(toMinor(84250.5)).toBe(8_425_050);
    expect(toMinor("0.07")).toBe(7);
    expect(toMinor("-12.3")).toBe(-1230);
    expect(parseAmount("1,500.50")).toBe(150_050);
    expect(parseAmount("1.234")).toBeNaN();
  });
  it("maps savings accounts and dates", () => {
    expect(fineractDate([2026, 3, 9])).toBe("2026-03-09");
    expect(fromFineractSavings({ id: 7, accountNo: "000000007", productName: "S", status: { active: true }, accountBalance: 12.5, currency: { code: "INR" } }))
      .toEqual({ id: 7, accountNo: "000000007", productName: "S", balance: 1250, currency: "INR", active: true });
  });
  it("builds the third-party transfer body", () => {
    const b = tptTransferBody({ officeId: 1, clientId: 1, accountId: 101 }, { officeId: 1, clientId: 9, accountId: 377 }, 150_050, "rent", "2026-12-06");
    expect(b).toMatchObject({ fromAccountType: 2, toAccountType: 2, transferAmount: "1500.50", transferDate: "06 December 2026", dateFormat: "dd MMMM yyyy", locale: "en" });
  });
});

describe("simulated bank", () => {
  it("transfers within balance and beneficiary limit", async () => {
    const b = simulatedBank();
    const t = await b.transfer(101, 2, 100_000, "lunch");
    expect(t.runningBalance).toBe(8_325_050);
    await expect(b.transfer(101, 2, 2_000_000, "")).rejects.toThrow(/limit/);
    await expect(b.transfer(102, 1, 5_000_000, "")).rejects.toThrow(/balance/);
    expect((await b.transactions(101))[0].description).toBe("To Ravi: lunch");
  });

  it("routes a request in-house, to the market, or says what is missing (ADR-038)", async () => {
    const b = simulatedBank();
    expect((await b.ask("start a monthly SIP")).route).toBe("in-house");
    const m = await b.ask("build an app for my shop");
    expect(m.route === "market" && m.draft.tier).toBe(2);
    const p = await b.ask("prove this lemma");
    expect(p.route === "market" && p.draft.tier).toBe(1);
    expect((await b.ask("make me happy")).route).toBe("none");
    const f = await b.ask("Make a steel bracket to this drawing");
    expect(f.route === "market" && f.draft.tier).toBe(4);
  });

  it("signs only with a fresh trusted-surface confirmation and the required disclosures", async () => {
    const b = simulatedBank();
    const o = await b.ask("start a monthly SIP in an index fund");
    if (o.route !== "in-house") throw new Error("expected in-house");
    const id = o.mandate.id;
    await expect(b.signMandate(id, o.mandate.disclosures, surfaceEvent("revoke-mandate", id))).rejects.toThrow(/something else/);
    const noUid = o.mandate.disclosures.map((d) => (d.claim === "MaskedUID" ? { ...d, shared: false } : d));
    await expect(b.signMandate(id, noUid, surfaceEvent("sign-mandate", id, 1))).rejects.toThrow(/Masked Aadhaar/);
    const ev = surfaceEvent("sign-mandate", id, 2);
    const signed = await b.signMandate(id, o.mandate.disclosures, ev);
    expect(signed.state).toBe("signed");
    expect(signed.esign?.esp).toBe("mock");
    const r = await b.revokeMandate(id, surfaceEvent("revoke-mandate", id, 3));
    expect(r.state).toBe("revoked");
  });

  it("never reuses a confirmation", async () => {
    const b = simulatedBank();
    const o = await b.ask("build an app");
    if (o.route !== "market") throw new Error("expected market");
    const ev = surfaceEvent("fund-task", o.draft.id, 5);
    expect((await b.fundTask(o.draft.id, ev)).state).toBe("FUNDED");
    await expect(b.fundTask(o.draft.id, ev)).rejects.toThrow(/already used/);
  });

  it("holds no 12-digit Aadhaar-like number anywhere it returns (ADR-034 §8)", async () => {
    const b = simulatedBank();
    const all = JSON.stringify([await b.profile(), await b.savings(), await b.mandates(), await b.ask("start a SIP")]);
    expect(all).not.toMatch(/(^|[^0-9])[2-9][0-9]{3}[ -]?[0-9]{4}[ -]?[0-9]{4}([^0-9]|$)/);
  });
});
