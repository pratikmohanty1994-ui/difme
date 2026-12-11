import { describe, expect, it } from "vitest";
import { simulatedBank } from "./bank";
import { fromFineractTxn, gatewayBank } from "./gateway";
import { kycStanding, type Credential } from "./credentials";
import type { BankCall } from "./invest";

const SELF = "/fineract-provider/api/v1/self";

function fineract(): { call: BankCall; posts: { path: string; body: unknown }[] } {
  const posts: { path: string; body: unknown }[] = [];
  const routes: Record<string, unknown> = {
    [`${SELF}/clients`]: { pageItems: [{ id: 7, displayName: "Priya S", officeId: 1 }] },
    [`${SELF}/clients/7/accounts`]: { savingsAccounts: [{ id: 11, accountNo: "000000011", productName: "DIFME Savings (KYC)", status: { active: true }, accountBalance: 1500.5, currency: { code: "INR" } }] },
    [`${SELF}/beneficiaries/tpt`]: [{ id: 3, name: "Ravi", accountNumber: "000000040", officeName: "Head Office", transferLimit: 10000 }],
    [`${SELF}/accounttransfers/template?type=tpt`]: { fromAccountOptions: [{ accountId: 11, accountNo: "000000011", clientId: 7, officeId: 1 }], toAccountOptions: [{ accountId: 40, accountNo: "000000040", clientId: 9, officeId: 1 }] },
  };
  return {
    posts,
    call: async (method, path, body) => {
      if (method === "POST") {
        posts.push({ path, body });
        return { status: 200, body: JSON.stringify({ resourceId: 99 }) };
      }
      return path in routes ? { status: 200, body: JSON.stringify(routes[path]) } : { status: 404, body: "{}" };
    },
  };
}

describe("bank through the gateway (Fineract self-service)", () => {
  it("reads the signed-in customer's accounts and transfers to a registered beneficiary", async () => {
    const f = fineract();
    const b = gatewayBank(f.call, simulatedBank(), () => "2026-12-11");
    expect((await b.profile()).simulated).toBe(false);
    expect((await b.savings())[0].balance).toBe(150_050);
    const t = await b.transfer(11, 3, 50_000, "lunch");
    expect(t.id).toBe(99);
    expect(f.posts[0].path).toBe(`${SELF}/accounttransfers?type=tpt`);
    expect(f.posts[0].body).toMatchObject({ fromAccountId: 11, fromClientId: 7, toAccountId: 40, toClientId: 9, transferAmount: "500.00", transferDate: "11 December 2026" });
    await expect(b.transfer(11, 8, 1, "")).rejects.toThrow(/beneficiary/);
  });

  it("maps transactions", () => {
    expect(fromFineractTxn({ id: 1, date: [2026, 12, 1], transactionType: { withdrawal: true, value: "Withdrawal" }, amount: 12.5, runningBalance: 100 }))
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
