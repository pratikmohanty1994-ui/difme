// The bank app against the real platform, through the shell (src-tauri `bank_call`, `bank_login`): accounts, loans,
// transactions, beneficiaries and transfers come from Apache Fineract's self-service API behind the edge gateway
// (route bank-app on bank.difme.local, which checks the customer's token). The shell holds the token; the page never
// sees it. Delegation (ask, mandates, task funding) keeps answering from the given fallback until those flows are routed
// for customers, and the fallback labels what it returns `simulated`.
import { invoke } from "@tauri-apps/api/core";
import { fineractDate, fromFineractSavings, toMinor, tptTransferBody, type BankApi, type Beneficiary, type LoanAccount, type Txn } from "./bank";
import type { BankCall } from "./invest";

const SELF = "/fineract-provider/api/v1/self";

/** bank_call through the shell; the body goes as JSON text. */
export const shellCall: BankCall = (method, path, body, idempotencyKey) =>
  invoke("bank_call", { method, path, body: body === undefined ? null : JSON.stringify(body), idempotencyKey: idempotencyKey ?? null });

export const bankLogin = (username: string, password: string) => invoke<{ signedIn: boolean; expiresIn: number }>("bank_login", { username, password });
export const bankLogout = () => invoke<void>("bank_logout");

async function get<T>(call: BankCall, path: string): Promise<T> {
  const r = await call("GET", path);
  if (r.status !== 200) throw new Error(r.status === 401 ? "signed out: sign in again" : `bank: HTTP ${r.status}`);
  return JSON.parse(r.body) as T;
}

interface Client { id: number; displayName: string; officeId: number }
interface Accounts {
  savingsAccounts?: Parameters<typeof fromFineractSavings>[0][];
  loanAccounts?: { id: number; accountNo: string; productName: string; originalLoan?: number; loanBalance?: number; currency: { code: string } }[];
}
interface FTxn { id: number; date: [number, number, number]; transactionType: { deposit?: boolean; withdrawal?: boolean; value?: string }; amount: number; runningBalance?: number }
interface FBeneficiary { id: number; name: string; accountNumber: string; officeName: string; transferLimit?: number }
interface Option { accountId: number; accountNo: string; clientId: number; officeId: number }

export function fromFineractTxn(t: FTxn): Txn {
  const out = !!t.transactionType.withdrawal;
  return { id: t.id, date: fineractDate(t.date), type: out ? "withdrawal" : "deposit", amount: toMinor(t.amount), runningBalance: toMinor(t.runningBalance ?? 0), description: t.transactionType.value ?? (out ? "Withdrawal" : "Deposit") };
}

export function fromFineractLoan(l: NonNullable<Accounts["loanAccounts"]>[number]): LoanAccount {
  // the self-service account summary has no schedule; the next instalment shows once the loan detail is read
  return { id: l.id, accountNo: l.accountNo, productName: l.productName, principal: toMinor(l.originalLoan ?? 0), outstanding: toMinor(l.loanBalance ?? 0), nextDueDate: "", nextDue: 0, currency: l.currency.code };
}

export function gatewayBank(call: BankCall, delegation: BankApi, today = () => new Date().toISOString().slice(0, 10)): BankApi {
  let me: Client | null = null;
  const client = async (): Promise<Client> => {
    if (!me) {
      const c = (await get<{ pageItems: Client[] }>(call, `${SELF}/clients`)).pageItems[0];
      if (!c) throw new Error("no customer record for this sign-in");
      me = c;
    }
    return me;
  };
  const accounts = async () => get<Accounts>(call, `${SELF}/clients/${(await client()).id}/accounts`);
  return {
    ...delegation,
    profile: async () => {
      const c = await client();
      return { name: c.displayName, clientId: c.id, kyc: "", simulated: false };
    },
    savings: async () => (await accounts()).savingsAccounts?.map(fromFineractSavings) ?? [],
    loans: async () => (await accounts()).loanAccounts?.map(fromFineractLoan) ?? [],
    transactions: async (id) => ((await get<{ transactions?: FTxn[] }>(call, `${SELF}/savingsaccounts/${id}?associations=transactions`)).transactions ?? []).map(fromFineractTxn),
    beneficiaries: async () =>
      (await get<FBeneficiary[]>(call, `${SELF}/beneficiaries/tpt`)).map((b): Beneficiary => ({ id: b.id, name: b.name, accountNo: b.accountNumber, bank: b.officeName, transferLimit: toMinor(b.transferLimit ?? 0) })),
    transfer: async (fromId, benId, amount, note) => {
      const [bens, tpl, c] = await Promise.all([
        get<FBeneficiary[]>(call, `${SELF}/beneficiaries/tpt`),
        get<{ fromAccountOptions: Option[]; toAccountOptions: Option[] }>(call, `${SELF}/accounttransfers/template?type=tpt`),
        client(),
      ]);
      const b = bens.find((x) => x.id === benId);
      const to = b && tpl.toAccountOptions.find((o) => o.accountNo === b.accountNumber);
      const from = tpl.fromAccountOptions.find((o) => o.accountId === fromId);
      if (!b || !to || !from) throw new Error("choose an account and a beneficiary");
      const body = tptTransferBody({ officeId: from.officeId, clientId: c.id, accountId: fromId }, to, amount, note, today());
      const r = await call("POST", `${SELF}/accounttransfers?type=tpt`, body, `tpt-${fromId}-${benId}-${amount}-${Date.now()}`);
      if (r.status !== 200) throw new Error(JSON.parse(r.body || "{}").defaultUserMessage ?? `transfer refused (HTTP ${r.status})`);
      return { id: JSON.parse(r.body).resourceId ?? 0, date: today(), type: "transfer-out", amount, runningBalance: 0, description: `To ${b.name}${note.trim() ? `: ${note.trim()}` : ""}` };
    },
  };
}
