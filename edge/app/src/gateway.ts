// The bank app against the real platform, through the shell (src-tauri `bank_call`, `bank_sign_in`): accounts, loans,
// transactions, payees and transfers come from the bank's accounts facade (rails-worker /bank/v1, api/openapi/
// bank.openapi.yaml) behind the edge gateway (route bank-app on bank.difme.local, which checks the customer's token and
// passes only the token's account on). The shell holds the token; the page never sees it. The exchange route of Ask
// runs through the facade's /bank/v1/delegation (delegation.ts) with this device signing the limit and every request; the
// Mandates screen shows that limit, the one mandate a customer gives in this app, and stops it. Mandates given outside
// the app come from the mandate registry itself, by a proof this device signs (registry below); the bank isn't asked.
import { invoke } from "@tauri-apps/api/core";
import type { BankApi, Beneficiary, LoanAccount, Mandate, SavingsAccount, Txn } from "./bank";
import type { BankCall } from "./invest";
import { uuid7, type DeviceSigner, type Limit } from "./delegation";

const BANK = "/bank/v1";

/** bank_call through the shell; the body goes as JSON text. */
export const shellCall: BankCall = (method, path, body, idempotencyKey) =>
  invoke("bank_call", { method, path, body: body === undefined ? null : JSON.stringify(body), idempotencyKey: idempotencyKey ?? null });

/** The device's holder key, held in the core's TEE: the public key, and what the core lets the customer sign with it. */
export const deviceSigner: DeviceSigner = {
  holder: () => invoke<{ jwk: Record<string, string> }>("holder_identity"),
  signTask: (specJcs, digest) => invoke<{ jws: string; kid: string }>("task_sign", { specJcs, digest }),
  signMandate: (mandate) => invoke<{ jws: string; digest: string }>("mandate_sign", { mandate }),
  confirm: (action, mandateId, digest) => invoke<{ eventJws: string; deviceEat: string }>("surface_confirm", { action, mandateId, digest: digest ?? null }),
};

/** The mandate registry (vc-mandate-svc) for this device's owner: every mandate their key signed, whoever registered it. */
export interface MandateRegistry {
  held(): Promise<{ status: number; body: string }>;
  stop(mandateId: string, eventJws: string, deviceEat: string): Promise<{ status: number; body: string }>;
}
export const registry: MandateRegistry = {
  held: () => invoke("mandates_held"),
  stop: (mandateId, eventJws, deviceEat) => invoke("mandate_stop", { mandateId, eventJws, deviceEat, idempotencyKey: uuid7() }),
};

/** Authorization code + PKCE in the system browser (src-tauri signin.rs); resolves once the shell holds a token. */
export const bankSignIn = () => invoke<{ signedIn: boolean; expiresIn: number }>("bank_sign_in");
/** Forgets the tokens in the shell, then ends the session at the identity provider. */
export const bankLogout = () => invoke<void>("bank_logout");

/** The same calls, telling `ended` when the bank no longer knows the sign-in (expired, or ended elsewhere). */
export function watchSession(call: BankCall): { call: BankCall; ended: (tell: () => void) => void } {
  let tell = () => {};
  return {
    call: async (...a) => {
      const r = await call(...a);
      if (r.status === 401) tell();
      return r;
    },
    ended: (t) => { tell = t; },
  };
}

async function get<T>(call: BankCall, path: string): Promise<T> {
  const r = await call("GET", path);
  if (r.status !== 200) throw new Error(r.status === 401 ? "signed out: sign in again" : r.status === 404 ? "no customer record for this sign-in" : `bank: HTTP ${r.status}`);
  return JSON.parse(r.body) as T;
}

/** difme.balance.v1 as the facade returns it. */
interface Balance { account_ref: string; currency: string; ledger_minor: number; available_spendable_minor: number; held_minor: number; overdraft_headroom_minor: number; as_of: string }
interface BSavings { id: number; account_no: string; product: string; currency: string; active: boolean; balance: Balance }
interface BLoan { id: number; account_no: string; product: string; currency: string; active: boolean; principal_minor: number; outstanding_minor: number }
interface BDeposit { id: number; account_no: string; product: string; currency: string; active: boolean; amount_minor: number; matures_on: string }
interface BTxn { id: number; date: string; type: Txn["type"]; amount_minor: number; running_balance_minor: number; description: string }
interface BPayee { id: number; label: string; account: string; limit_minor: number }

export function fromBankSavings(a: BSavings): SavingsAccount {
  // the app shows what the customer can spend; the ledger, holds and overdraft stay in the balance model
  return { id: a.id, accountNo: a.account_no, productName: a.product, balance: a.balance.available_spendable_minor, currency: a.currency, active: a.active };
}

export function fromBankLoan(l: BLoan): LoanAccount {
  // the account summary has no schedule; the next instalment shows once the loan detail is read
  return { id: l.id, accountNo: l.account_no, productName: l.product, principal: l.principal_minor, outstanding: l.outstanding_minor, nextDueDate: "", nextDue: 0, currency: l.currency };
}

export function fromBankTxn(t: BTxn): Txn {
  return { id: t.id, date: t.date, type: t.type, amount: t.amount_minor, runningBalance: t.running_balance_minor, description: t.description };
}

/** The customer's limit for tasks as a mandate; an ended one is not shown as active. */
export function fromLimit(l: Limit, state: Mandate["state"] = "signed"): Mandate {
  return {
    id: l.mandate_id, title: "Tasks on the exchange", vertical: "tasks", agent: { name: "DIFME, for requests you approve", workload: "" }, platform: "", state,
    bounds: { currency: l.currency, maxOrder: l.per_task_minor, cap: l.total_minor, counterparties: [], extra: {} }, spent: l.used_minor,
    documents: [], disclosures: [], stepUps: [], expires: new Date(l.expires_at * 1000).toISOString().slice(0, 10), statusIdx: 0, simulated: false,
  };
}

/** One mandate as the registry lists it (vc-mandate.openapi.yaml, HeldMandates). */
export interface Held {
  mandate_id: string; state: "registered" | "signed" | "revoked" | "expired"; agent: string; vertical: string; action_schema: string; currency: string;
  max_order_minor: number; cap_minor: number; monthly_cap_minor?: number | null; spent_minor: number; counterparties: string[]; step_ups: string[]; iat: number; exp: number;
}

/** "spiffe://partner.example/ns/agents/sa/shop-agent" as "shop-agent (partner.example)". */
function agentName(workload: string): string {
  const [domain, ...path] = workload.replace(/^spiffe:\/\//, "").split("/");
  return path.length ? `${path[path.length - 1]} (${domain})` : workload;
}

const words = (s: string) => { const t = s.replace(/[-_]/g, " "); return t.charAt(0).toUpperCase() + t.slice(1); };

export function fromHeld(h: Held): Mandate {
  return {
    id: h.mandate_id, title: h.vertical === "task-market" ? "Tasks on the exchange" : words(h.vertical), vertical: h.vertical,
    agent: { name: agentName(h.agent), workload: h.agent }, platform: "",
    // registered and signed are both in force; one still waiting for its e-signature says so among the step-ups
    state: h.state === "registered" ? "signed" : h.state,
    bounds: {
      currency: h.currency, maxOrder: h.max_order_minor, cap: h.cap_minor, ...(h.monthly_cap_minor ? { monthlyCap: h.monthly_cap_minor } : {}),
      counterparties: h.counterparties, extra: h.counterparties.length ? { only_with: h.counterparties.join(", ") } : {},
    },
    spent: h.spent_minor, documents: [], disclosures: [], stepUps: h.step_ups, expires: new Date(h.exp * 1000).toISOString().slice(0, 10), statusIdx: 0, simulated: false,
  };
}

export function gatewayBank(call: BankCall, delegation: BankApi, today = () => new Date().toISOString().slice(0, 10), given: MandateRegistry = registry): BankApi {
  const accounts = () => get<{ savings: BSavings[]; loans: BLoan[]; deposits: BDeposit[] }>(call, `${BANK}/accounts`);
  const unanswered = new Map<string, string>();
  const limit = async () => (await get<{ limit: Limit | null }>(call, `${BANK}/delegation/limits`)).limit;
  const held = async () => {
    const r = await given.held();
    if (r.status !== 200) throw new Error(`mandate registry: HTTP ${r.status}`);
    return (JSON.parse(r.body) as { mandates: Held[] }).mandates.map(fromHeld);
  };
  return {
    ...delegation,
    mandates: async () => {
      const l = await limit();
      return l ? [fromLimit(l, l.expires_at * 1000 > Date.now() ? "signed" : "expired")] : [];
    },
    outsideMandates: held,
    signMandate: async () => { throw new Error("Set a limit under Ask to let DIFME act for you."); },
    revokeMandate: async (id, ev) => {
      // the bank may have no limit service here; the registry stops any mandate this device gave, the limit too
      const l = await limit().catch(() => null);
      if (l?.mandate_id !== id) {
        const m = (await held()).find((x) => x.id === id);
        if (m?.state !== "signed") throw new Error("This mandate has already ended.");
        const s = await given.stop(id, ev.eventJws ?? "", ev.deviceEat ?? "");
        if (s.status !== 200) throw new Error(`Not stopped (HTTP ${s.status}). Try again.`);
        return { ...m, state: "revoked" };
      }
      const r = await call("POST", `${BANK}/delegation/limits/${encodeURIComponent(id)}/revoke`, { event_jws: ev.eventJws, device_eat: ev.deviceEat }, `stop-${id}`);
      if (r.status !== 200) throw new Error(`Not stopped (HTTP ${r.status}). Try again.`);
      return fromLimit(l, "revoked");
    },
    profile: async () => {
      const me = await get<{ client_id: number; display_name: string }>(call, `${BANK}/me`);
      return { name: me.display_name, clientId: me.client_id, kyc: "", simulated: false };
    },
    savings: async () => (await accounts()).savings.map(fromBankSavings),
    deposits: async () => (await accounts()).deposits.map((d) => ({ id: d.id, accountNo: d.account_no, productName: d.product, amount: d.amount_minor, currency: d.currency, maturesOn: d.matures_on })),
    loans: async () => (await accounts()).loans.map(fromBankLoan),
    transactions: async (id) => (await get<BTxn[]>(call, `${BANK}/accounts/${id}/transactions`)).map(fromBankTxn),
    beneficiaries: async () =>
      (await get<{ payees: BPayee[] }>(call, `${BANK}/payees`)).payees.map((p): Beneficiary => ({ id: p.id, name: p.label, accountNo: p.account, bank: "DIFME Bank", transferLimit: p.limit_minor })),
    transfer: async (fromId, benId, amount, note) => {
      // a transfer with no clear answer keeps its key: tapping again asks about that one and never pays a second time
      const same = JSON.stringify([fromId, benId, amount, note]);
      const again = unanswered.has(same);
      const key = unanswered.get(same) ?? `tpt-${fromId}-${benId}-${amount}-${Date.now()}`;
      unanswered.set(same, key);
      const r = await call("POST", `${BANK}/transfers`, { from_account_id: fromId, payee_id: benId, amount_minor: amount, note }, key);
      // a refusal the second time says nothing about the first: it may have been paid, and that is why the balance is short
      if (again && r.status !== 200) throw new Error("We can't tell yet whether this transfer went through. Check your transactions before you send it again.");
      if (r.status < 500) unanswered.delete(same);
      if (r.status !== 200) throw new Error(JSON.parse(r.body || "{}").message ?? `transfer refused (HTTP ${r.status})`);
      const t = JSON.parse(r.body) as { transfer_id: number };
      const payee = (await get<{ payees: BPayee[] }>(call, `${BANK}/payees`)).payees.find((p) => p.id === benId);
      return { id: t.transfer_id, date: today(), type: "transfer-out", amount, runningBalance: 0, description: `To ${payee?.label ?? "payee"}${note.trim() ? `: ${note.trim()}` : ""}` };
    },
  };
}
