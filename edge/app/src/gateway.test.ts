import { describe, expect, it } from "vitest";
import { simulatedBank } from "./bank";
import { fromBankTxn, gatewayBank } from "./gateway";
import { kycStanding, type Credential } from "./credentials";
import type { BankCall } from "./invest";

const BANK = "/bank/v1";

function facade(): { call: BankCall; posts: { path: string; body: unknown; key?: string }[] } {
  const posts: { path: string; body: unknown; key?: string }[] = [];
  const balance = { account_ref: "000000011", currency: "INR", ledger_minor: 160_050, available_spendable_minor: 150_050, held_minor: 10_000, overdraft_headroom_minor: 0, as_of: "2026-12-11T00:00:00Z" };
  const routes: Record<string, unknown> = {
    [`${BANK}/me`]: { client_id: 7, display_name: "Priya S", account: "cust-priya" },
    [`${BANK}/accounts`]: { savings: [{ id: 11, account_no: "000000011", product: "DIFME Savings (KYC)", currency: "INR", active: true, balance }], loans: [] },
    [`${BANK}/payees`]: { payees: [{ id: 3, label: "Ravi", account: "cust-ravi", limit_minor: 1_000_000 }] },
  };
  return {
    posts,
    call: async (method, path, body, key) => {
      if (method === "POST") {
        posts.push({ path, body, key });
        const b = body as { payee_id: number };
        return b.payee_id === 3 ? { status: 200, body: JSON.stringify({ transfer_id: 99 }) } : { status: 404, body: JSON.stringify({ error: "not_found", message: "no such payee" }) };
      }
      return path in routes ? { status: 200, body: JSON.stringify(routes[path]) } : { status: 404, body: "{}" };
    },
  };
}

describe("bank through the gateway (accounts facade)", () => {
  it("reads the signed-in customer's accounts and transfers to a registered payee", async () => {
    const f = facade();
    const b = gatewayBank(f.call, simulatedBank(), () => "2026-12-11");
    expect(await b.profile()).toMatchObject({ name: "Priya S", clientId: 7, simulated: false });
    expect((await b.savings())[0].balance).toBe(150_050);                 // what can be spent, not the ledger
    expect((await b.beneficiaries())[0]).toMatchObject({ id: 3, name: "Ravi", transferLimit: 1_000_000 });
    const t = await b.transfer(11, 3, 50_000, "lunch");
    expect(t).toMatchObject({ id: 99, amount: 50_000, description: "To Ravi: lunch" });
    expect(f.posts[0]).toMatchObject({ path: `${BANK}/transfers`, body: { from_account_id: 11, payee_id: 3, amount_minor: 50_000, note: "lunch" } });
    expect(f.posts[0].key).toMatch(/^tpt-11-3-50000-/);
    await expect(b.transfer(11, 8, 1, "")).rejects.toThrow(/no such payee/);
  });

  it("maps transactions", () => {
    expect(fromBankTxn({ id: 1, date: "2026-12-01", type: "withdrawal", amount_minor: 1250, running_balance_minor: 10_000, description: "Withdrawal" }))
      .toEqual({ id: 1, date: "2026-12-01", type: "withdrawal", amount: 1250, runningBalance: 10_000, description: "Withdrawal" });
  });
});

describe("KYC standing from the BankAccountVC", () => {
  const vc = (claims: [string, unknown][], issuedAt = 1): Credential => ({
    id: String(issuedAt), kind: "BankAccountVC", vct: "", issuer: "", claims: claims.map(([name, value]) => ({ name, value })), issuedAt, expiresAt: null, status: null, simulated: false,
  });
  it("shows the cap and the upgrade date for the capped route, and the latest credential wins", () => {
    expect(kycStanding([])).toBeNull();
    const capped = vc([["kyc_path", "CAPPED_OTP_EKYC"], ["balance_cap_minor", 10_000_000], ["kyc_upgrade_due", "2027-12-11"]], 1);
    expect(kycStanding([capped])).toMatchObject({ capped: true, balanceCap: 10_000_000, upgradeDue: "2027-12-11", label: "OTP e-KYC, limits apply" });
    const full = vc([["kyc_path", "FULL_KYC_VCIP"]], 2);
    expect(kycStanding([capped, full])).toMatchObject({ capped: false, balanceCap: null, label: "Full KYC (video call)" });
  });
});
