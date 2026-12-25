import { describe, expect, it } from "vitest";
import { simulatedBank } from "./bank";
import { fromBankTxn, gatewayBank, type Held, type MandateRegistry } from "./gateway";
import { kycStanding, type Credential } from "./credentials";
import type { BankCall } from "./invest";

const BANK = "/bank/v1";
const empty: MandateRegistry = { held: async () => ({ status: 200, body: '{"mandates":[],"more":false}' }), stop: async () => ({ status: 404, body: "" }) };

function facade(): { call: BankCall; posts: { path: string; body: unknown; key?: string }[] } {
  const posts: { path: string; body: unknown; key?: string }[] = [];
  const balance = { account_ref: "000000011", currency: "INR", ledger_minor: 160_050, available_spendable_minor: 150_050, held_minor: 10_000, overdraft_headroom_minor: 0, as_of: "2026-12-11T00:00:00Z" };
  const routes: Record<string, unknown> = {
    [`${BANK}/me`]: { client_id: 7, display_name: "Priya S", account: "cust-priya" },
    [`${BANK}/accounts`]: { savings: [{ id: 11, account_no: "000000011", product: "DIFME Savings (KYC)", currency: "INR", active: true, balance }], loans: [],
      deposits: [{ id: 12, account_no: "000000012", product: "DIFME term deposit", currency: "INR", active: true, amount_minor: 50_000, matures_on: "2027-12-25" }] },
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
    expect(await b.deposits()).toEqual([{ id: 12, accountNo: "000000012", productName: "DIFME term deposit", amount: 50_000, currency: "INR", maturesOn: "2027-12-25" }]);
    expect((await b.beneficiaries())[0]).toMatchObject({ id: 3, name: "Ravi", transferLimit: 1_000_000 });
    const t = await b.transfer(11, 3, 50_000, "lunch");
    expect(t).toMatchObject({ id: 99, amount: 50_000, description: "To Ravi: lunch" });
    expect(f.posts[0]).toMatchObject({ path: `${BANK}/transfers`, body: { from_account_id: 11, payee_id: 3, amount_minor: 50_000, note: "lunch" } });
    expect(f.posts[0].key).toMatch(/^tpt-11-3-50000-/);
    await expect(b.transfer(11, 8, 1, "")).rejects.toThrow(/no such payee/);
  });

  it("asks again about a transfer that got no answer, and never pays it twice", async () => {
    const keys: (string | undefined)[] = [];
    let down = true, short = false;
    const b = gatewayBank(async (m, _p, _b, k) => {
      if (m !== "POST") return { status: 200, body: '{"payees":[]}' };
      keys.push(k);
      if (down) throw new Error("connection lost");
      if (short) return { status: 409, body: '{"message":"not enough available balance"}' };
      return { status: 200, body: '{"transfer_id":1}' };
    }, simulatedBank());
    await expect(b.transfer(11, 3, 500, "rent")).rejects.toThrow("connection lost");
    down = false;
    short = true;
    await expect(b.transfer(11, 3, 500, "rent")).rejects.toThrow("can't tell yet");
    short = false;
    await b.transfer(11, 3, 500, "rent");
    expect(new Set(keys).size).toBe(1);
    await new Promise((r) => setTimeout(r, 2));
    await b.transfer(11, 3, 500, "rent");
    expect(keys[3]).not.toBe(keys[0]);   // answered: the next one is a new transfer
  });

  it("shows the customer's real limit as their mandate, and stops it", async () => {
    let limit: object | null = { mandate_id: "m-1", currency: "INR", per_task_minor: 100, total_minor: 500, used_minor: 20, left_minor: 480, expires_at: 4_000_000_000 };
    const posts: unknown[] = [];
    const b = gatewayBank(async (m, p, body, k) => {
      if (m === "POST") { posts.push([p, body, k]); limit = null; }
      return { status: 200, body: JSON.stringify({ limit }) };
    }, simulatedBank(), undefined, empty);
    const [m] = await b.mandates();
    expect(m).toMatchObject({ id: "m-1", state: "signed", spent: 20, bounds: { maxOrder: 100, cap: 500 }, simulated: false });
    const ev = { action: "revoke-mandate" as const, subject: "m-1", at: 1, signature: "j", eventJws: "e", deviceEat: "d", simulated: false };
    expect((await b.revokeMandate("m-1", ev)).state).toBe("revoked");
    expect(posts).toEqual([[`${BANK}/delegation/limits/m-1/revoke`, { event_jws: "e", device_eat: "d" }, "stop-m-1"]]);
    expect(await b.mandates()).toEqual([]);
    await expect(b.revokeMandate("m-1", ev)).rejects.toThrow("already ended");
  });

  it("lists what this phone gave outside the app, and stops it at the registry", async () => {
    const h: Held = { mandate_id: "m-2", state: "registered", agent: "spiffe://partner.example/ns/agents/sa/shop-agent", vertical: "retail-buy", action_schema: "a", currency: "INR",
      max_order_minor: 100, cap_minor: 500, spent_minor: 40, counterparties: ["example-store"], step_ups: ["esign"], iat: 1, exp: 4_000_000_000 };
    const stopped: unknown[] = [];
    const given: MandateRegistry = {
      held: async () => ({ status: 200, body: JSON.stringify({ mandates: [h, { ...h, mandate_id: "m-3", state: "expired" }], more: false }) }),
      stop: async (...a) => { stopped.push(a); h.state = "revoked"; return { status: 200, body: "{}" }; },
    };
    const b = gatewayBank(async () => ({ status: 503, body: "{}" }), simulatedBank(), undefined, given);   // no limit service here
    const [m] = await b.outsideMandates();
    expect(m).toMatchObject({ id: "m-2", title: "Retail buy", state: "signed", spent: 40, agent: { name: "shop-agent (partner.example)" }, bounds: { extra: { only_with: "example-store" } }, simulated: false });
    const ev = { action: "revoke-mandate" as const, subject: "m-2", at: 1, signature: "j", eventJws: "e", deviceEat: "d", simulated: false };
    expect((await b.revokeMandate("m-2", ev)).state).toBe("revoked");
    expect(stopped).toEqual([["m-2", "e", "d"]]);
    await expect(b.revokeMandate("m-2", ev)).rejects.toThrow("already ended");
    await expect(b.revokeMandate("m-3", ev)).rejects.toThrow("already ended");
    expect(stopped).toHaveLength(1);
    const down = gatewayBank(async () => ({ status: 200, body: '{"limit":null}' }), simulatedBank(), undefined, { ...given, held: async () => ({ status: 502, body: "" }) });
    await expect(down.outsideMandates()).rejects.toThrow("HTTP 502");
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
