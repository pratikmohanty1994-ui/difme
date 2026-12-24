// The bank app against the real platform, through the shell (src-tauri `bank_call`, `bank_sign_in`): accounts, loans,
// transactions, payees and transfers come from the bank's accounts facade (rails-worker /bank/v1, api/openapi/
// bank.openapi.yaml) behind the edge gateway (route bank-app on bank.difme.local, which checks the customer's token and
// passes only the token's account on). The shell holds the token; the page never sees it. The exchange route of Ask
// runs through the facade's /bank/v1/delegation (delegation.ts) with this device signing the limit and every request; the
// Mandates screen and the in-house route keep answering from the given fallback until they are routed for customers, labelled `simulated`.
import { invoke } from "@tauri-apps/api/core";
import type { BankApi, Beneficiary, LoanAccount, SavingsAccount, Txn } from "./bank";
import type { BankCall } from "./invest";
import type { DeviceSigner } from "./delegation";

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

/** Authorization code + PKCE in the system browser (src-tauri signin.rs); resolves once the shell holds a token. */
export const bankSignIn = () => invoke<{ signedIn: boolean; expiresIn: number }>("bank_sign_in");
export const bankLogout = () => invoke<void>("bank_logout");

async function get<T>(call: BankCall, path: string): Promise<T> {
  const r = await call("GET", path);
  if (r.status !== 200) throw new Error(r.status === 401 ? "signed out: sign in again" : r.status === 404 ? "no customer record for this sign-in" : `bank: HTTP ${r.status}`);
  return JSON.parse(r.body) as T;
}

/** difme.balance.v1 as the facade returns it. */
interface Balance { account_ref: string; currency: string; ledger_minor: number; available_spendable_minor: number; held_minor: number; overdraft_headroom_minor: number; as_of: string }
interface BSavings { id: number; account_no: string; product: string; currency: string; active: boolean; balance: Balance }
interface BLoan { id: number; account_no: string; product: string; currency: string; active: boolean; principal_minor: number; outstanding_minor: number }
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

export function gatewayBank(call: BankCall, delegation: BankApi, today = () => new Date().toISOString().slice(0, 10)): BankApi {
  const accounts = () => get<{ savings: BSavings[]; loans: BLoan[] }>(call, `${BANK}/accounts`);
  return {
    ...delegation,
    profile: async () => {
      const me = await get<{ client_id: number; display_name: string }>(call, `${BANK}/me`);
      return { name: me.display_name, clientId: me.client_id, kyc: "", simulated: false };
    },
    savings: async () => (await accounts()).savings.map(fromBankSavings),
    loans: async () => (await accounts()).loans.map(fromBankLoan),
    transactions: async (id) => (await get<BTxn[]>(call, `${BANK}/accounts/${id}/transactions`)).map(fromBankTxn),
    beneficiaries: async () =>
      (await get<{ payees: BPayee[] }>(call, `${BANK}/payees`)).payees.map((p): Beneficiary => ({ id: p.id, name: p.label, accountNo: p.account, bank: "DIFME Bank", transferLimit: p.limit_minor })),
    transfer: async (fromId, benId, amount, note) => {
      const key = `tpt-${fromId}-${benId}-${amount}-${Date.now()}`;
      const r = await call("POST", `${BANK}/transfers`, { from_account_id: fromId, payee_id: benId, amount_minor: amount, note }, key);
      if (r.status !== 200) throw new Error(JSON.parse(r.body || "{}").message ?? `transfer refused (HTTP ${r.status})`);
      const t = JSON.parse(r.body) as { transfer_id: number };
      const payee = (await get<{ payees: BPayee[] }>(call, `${BANK}/payees`)).payees.find((p) => p.id === benId);
      return { id: t.transfer_id, date: today(), type: "transfer-out", amount, runningBalance: 0, description: `To ${payee?.label ?? "payee"}${note.trim() ? `: ${note.trim()}` : ""}` };
    },
  };
}
