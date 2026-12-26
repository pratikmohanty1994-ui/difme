// Mobile banking for the edge app: the customer's accounts, transfers and loans (the bank's accounts facade,
// /bank/v1, over Apache Fineract), plus DIFME's delegation flows (ADR-034, ADR-038): ask the
// platform, review and sign mandates on the trusted surface, kill switch.
//
// Until the gateway forwards these calls (vc-mandate-svc is Phase 1 work), a deterministic simulation answers.
// Everything it returns is marked `simulated`, and the UI shows that badge. No Aadhaar number is ever held here
// (ADR-034 §8): identity appears only as selectively disclosed claims such as a masked reference.

export type Minor = number; // integer minor units (paise)

export interface SavingsAccount {
  id: number;
  accountNo: string;
  productName: string;
  balance: Minor;
  currency: string;
  active: boolean;
}

/** A term deposit: money that is set aside, so it is shown apart from the savings. */
export interface DepositAccount { id: number; accountNo: string; productName: string; amount: Minor; currency: string; maturesOn: string }

export interface LoanAccount {
  id: number;
  accountNo: string;
  productName: string;
  principal: Minor;
  outstanding: Minor;
  nextDueDate: string; // ISO date
  nextDue: Minor;
  currency: string;
}

export interface Txn {
  id: number;
  date: string; // ISO date
  type: "deposit" | "withdrawal" | "transfer-in" | "transfer-out";
  amount: Minor;
  runningBalance: Minor;
  description: string;
}

export interface Beneficiary {
  id: number;
  name: string;
  accountNo: string;
  bank: string;
  transferLimit: Minor;
}

export type MandateState = "proposed" | "signed" | "revoked" | "expired";

export interface MandateBounds {
  currency: string;
  maxOrder: Minor;
  cap: Minor;
  monthlyCap?: Minor;
  counterparties: string[];
  extra: Record<string, string>; // vertical-specific bounds (e.g. max_sebi_riskometer)
}

export interface Disclosure {
  claim: string;        // e.g. "AgeAbove18", "MaskedUID"
  label: string;
  value: string;        // what the verifier would see
  required: boolean;
  shared: boolean;      // the customer's per-claim toggle
}

export interface Mandate {
  id: string;
  title: string;
  vertical: string;
  agent: { name: string; workload: string };
  platform: string;
  state: MandateState;
  bounds: MandateBounds;
  spent: Minor;
  documents: { name: string; sha256: string }[];
  disclosures: Disclosure[];
  stepUps: string[];
  expires: string; // ISO date
  statusIdx: number;
  esign?: { txnId: string; inputHash: string; esp: "mock" };
  simulated: boolean;
}

export interface TaskSpecDraft {
  id: string;
  objective: string;
  tier: 1 | 2 | 3 | 4;
  tierName: string;
  acceptance: string[];
  maxFee: Minor;
  bond: Minor;
  currency: string;
  expiresInDays: number;
  auditFindings: string[];
  caveat: string;
}

export type AskOutcome =
  | { route: "in-house"; reason: string; mandate: Mandate }
  | { route: "market"; reason: string; draft: TaskSpecDraft }
  | { route: "none"; reason: string; missing: string[] };

/** A confirmation from the trusted surface: in the app the core's TEE signs it; in a browser it is simulated. */
export interface SurfaceEvent {
  action: "sign-mandate" | "revoke-mandate" | "fund-task";
  subject: string;
  at: number;
  /** Single use: the event's jti (TEE-signed) or a simulated tag. */
  signature: string;
  /** TEE-signed only: the JWS (signed by the human's holder key) and the device EAT, as vc-mandate-svc takes them. */
  eventJws?: string;
  deviceEat?: string;
  simulated: boolean;
}

export interface BankApi {
  profile(): Promise<{ name: string; clientId: number; kyc: string; simulated: boolean }>;
  savings(): Promise<SavingsAccount[]>;
  deposits(): Promise<DepositAccount[]>;
  loans(): Promise<LoanAccount[]>;
  transactions(accountId: number): Promise<Txn[]>;
  beneficiaries(): Promise<Beneficiary[]>;
  transfer(fromAccountId: number, beneficiaryId: number, amount: Minor, note: string): Promise<Txn>;
  ask(intent: string): Promise<AskOutcome>;
  mandates(): Promise<Mandate[]>;
  /** Mandates this device's owner gave outside the bank app (another app, or an agent's own registration), newest first. */
  outsideMandates(): Promise<Mandate[]>;
  /** Only with a fresh trusted-surface event: an agent cannot sign (NoAutonomousESign). */
  signMandate(id: string, disclosures: Disclosure[], ev: SurfaceEvent): Promise<Mandate>;
  revokeMandate(id: string, ev: SurfaceEvent): Promise<Mandate>;
  fundTask(draftId: string, ev: SurfaceEvent): Promise<{ taskId: string; state: "FUNDED"; locked: Minor }>;
}

// ---- Amounts ---------------------------------------------------------------------------------------------------

/** A decimal amount in major units to DIFME's integer minor units. */
export function toMinor(major: number | string): Minor {
  const [i, f = ""] = String(major).split(".");
  const sign = i.startsWith("-") ? -1 : 1;
  return sign * (Math.abs(Number(i)) * 100 + Number((f + "00").slice(0, 2)));
}

// ---- The front door's capability check (ADR-038 §1) -----------------------------------------------------------

interface Capability { id: string; words: RegExp; title: string; vertical: string; agent: string }

/** What DIFME's own agents can do today. Anything else goes to the market as a TaskSpec draft. */
export const CAPABILITIES: Capability[] = [
  { id: "sip", words: /\b(sip|mutual fund|invest|index fund)\b/i, title: "Monthly SIP into an index fund", vertical: "mf-invest", agent: "DIFME invest agent" },
  { id: "bills", words: /\b(bill|electricity|broadband|recharge)\b/i, title: "Pay my utility bills each month", vertical: "bills", agent: "DIFME bills agent" },
  { id: "account", words: /\b(open|new)\b.*\b(account|savings)\b/i, title: "Open a savings account at the best rate", vertical: "bank-account", agent: "DIFME account agent" },
  { id: "buy", words: /\b(buy|order|purchase)\b/i, title: "Buy within a budget", vertical: "fr01-buy", agent: "DIFME shopping agent" },
];

/** Requests the market can take: the verifier tier that can check the deliverable (ADR-037). */
const MARKET: { words: RegExp; tier: 1 | 2 | 3 | 4; tierName: string; acceptance: string[] }[] = [
  { words: /\b(proof|prove|theorem|lemma|verify .*algorithm)\b/i, tier: 1, tierName: "Formal proof (certificate checker)", acceptance: ["a checkable certificate for the stated property: an SMT model re-evaluated in Z3, an unsat proof in Alethe checked by Carcara, or a DRAT proof checked by drat-trim", "or a TLA+ model check (TLC, Apalache) of the pinned spec"] },
  { words: /\b(app|software|website|script|api|code|program|bot)\b/i, tier: 2, tierName: "Sealed software sandbox", acceptance: ["builds from source in the pinned sandbox", "passes the public tests and the sealed hidden tests", "SBOM with OSI licences only"] },
  { words: /\b(manufacture|fabricate|3d[- ]print|machine|weld)\w*\b|\b(make|build|print)\b.*\b(bracket|part|furniture|enclosure|product|prototype|mould|mold)s?\b/i, tier: 4, tierName: "Physical inspection", acceptance: ["dimensions within the CAD tolerance, from signed metrology logs", "an accredited inspector's credential", "a bonded challenge window before payout"] },
  { words: /\b(report|research|filing|compliance|audit|translate)\b/i, tier: 3, tierName: "Policy and signed records", acceptance: ["sources cited with signed fetch transcripts", "passes the pinned policy checks"] },
];

// ---- Simulation ----------------------------------------------------------------------------------------------

function hex(n: number, len = 64): string {
  let s = "";
  let x = n >>> 0 || 1;
  while (s.length < len) { x = (x * 1103515245 + 12345) >>> 0; s += (x >>> 8).toString(16).padStart(6, "0"); }
  return s.slice(0, len);
}

/** A trusted-surface confirmation. In the app the core's TEE signs it (COSE_Sign1); in a browser it is simulated. */
export function surfaceEvent(action: SurfaceEvent["action"], subject: string, now = Date.now()): SurfaceEvent {
  return { action, subject, at: now, signature: `sim-${hex(subject.length * 31 + now, 32)}`, simulated: true };
}

/** 2027-01-17 as "17 Jan 2027"; anything else as it came. */
export function niceDate(iso: string): string {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(iso);
  if (!m) return iso;
  return new Date(Date.UTC(Number(m[1]), Number(m[2]) - 1, Number(m[3]))).toLocaleDateString("en-IN", { day: "numeric", month: "short", year: "numeric", timeZone: "UTC" });
}

/** The day `days` after `today` (ISO dates), so the sample accounts are never out of date. */
export function daysFrom(today: string, days: number): string {
  const [y, m, d] = today.split("-").map(Number) as [number, number, number];
  return new Date(Date.UTC(y, m - 1, d + days)).toISOString().slice(0, 10);
}

/** Today where the person is. */
function localToday(now = new Date()): string {
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, "0")}-${String(now.getDate()).padStart(2, "0")}`;
}

export function simulatedBank(today = localToday()): BankApi {
  const day = (n: number): string => daysFrom(today, n);
  const savings: SavingsAccount[] = [
    { id: 101, accountNo: "000000101", productName: "DIFME Savings", balance: 8_425_050, currency: "INR", active: true },
    { id: 102, accountNo: "000000102", productName: "Salary Account", balance: 2_310_000, currency: "INR", active: true },
  ];
  const loans: LoanAccount[] = [
    { id: 201, accountNo: "000000201", productName: "Personal Loan (co-lent)", principal: 30_000_000, outstanding: 21_480_000, nextDueDate: day(22), nextDue: 1_125_000, currency: "INR" },
  ];
  const txns = new Map<number, Txn[]>([
    [101, [
      { id: 5, date: day(-2), type: "withdrawal", amount: 149_900, runningBalance: 8_425_050, description: "Card: grocery store" },
      { id: 4, date: day(-4), type: "transfer-in", amount: 2_500_000, runningBalance: 8_574_950, description: "From Salary Account" },
      { id: 3, date: day(-8), type: "withdrawal", amount: 1_125_000, runningBalance: 6_074_950, description: "Loan EMI 000000201" },
      { id: 2, date: day(-16), type: "deposit", amount: 50_000, runningBalance: 7_199_950, description: "Interest" },
    ]],
    [102, [{ id: 1, date: day(-5), type: "deposit", amount: 4_810_000, runningBalance: 4_810_000, description: "Salary" }]],
  ]);
  const beneficiaries: Beneficiary[] = [
    { id: 1, name: "Asha (landlord)", accountNo: "000000377", bank: "Payee Bank", transferLimit: 5_000_000 },
    { id: 2, name: "Ravi", accountNo: "000000412", bank: "DIFME Bank", transferLimit: 1_000_000 },
  ];
  const mandates: Mandate[] = [
    {
      id: "01938f2e-7c00-7000-8000-0000000000a1", title: "Pay my broadband bill", vertical: "bills",
      agent: { name: "DIFME bills agent", workload: "spiffe://difme.local/ns/agents/sa/bills-agent" }, platform: "did:web:difme.local",
      state: "signed", bounds: { currency: "INR", maxOrder: 150_000, cap: 1_800_000, monthlyCap: 150_000, counterparties: ["broadband-provider"], extra: {} },
      spent: 299_800, documents: [{ name: "Biller terms", sha256: hex(11) }], disclosures: [], stepUps: ["cap_breach"],
      expires: day(365), statusIdx: 3, esign: { txnId: "01938f2e-7c00-7000-8000-0000000000e1", inputHash: hex(12), esp: "mock" }, simulated: true,
    },
  ];
  const outside: Mandate[] = [
    {
      id: "01938f2e-7c00-7000-8000-0000000000a2", title: "Shopping", vertical: "retail",
      agent: { name: "shop-agent (partner.example)", workload: "spiffe://partner.example/ns/agents/sa/shop-agent" }, platform: "did:web:difme.local",
      state: "signed", bounds: { currency: "INR", maxOrder: 200_000, cap: 500_000, counterparties: ["example-store"], extra: {} },
      spent: 125_000, documents: [], disclosures: [], stepUps: [], expires: day(115), statusIdx: 4, simulated: true,
    },
  ];
  let nextTxn = 100;
  let nextIdx = 10;
  let nextId = 0xb0;
  const drafts = new Map<string, TaskSpecDraft>();
  const usedEvents = new Set<string>();

  function freshEvent(ev: SurfaceEvent, action: SurfaceEvent["action"], subject: string) {
    if (ev.action !== action || ev.subject !== subject) throw new Error("this confirmation was made for something else");
    if (usedEvents.has(ev.signature)) throw new Error("this confirmation was already used; confirm again on the trusted surface");
    usedEvents.add(ev.signature);
  }
  const uuid = () => `01938f2e-7c00-7000-8000-${(nextId++).toString(16).padStart(12, "0")}`;
  const find = (id: string) => {
    const m = [...mandates, ...outside].find((x) => x.id === id);
    if (!m) throw new Error("no such mandate");
    return m;
  };

  function proposal(c: Capability): Mandate {
    const mf = c.vertical === "mf-invest";
    return {
      id: uuid(), title: c.title, vertical: c.vertical,
      agent: { name: c.agent, workload: `spiffe://difme.local/ns/agents/sa/${c.id}-agent` }, platform: "did:web:difme.local",
      state: "proposed",
      bounds: mf
        ? { currency: "INR", maxOrder: 500_000, cap: 6_000_000, monthlyCap: 500_000, counterparties: ["amc-sim"], extra: { allowed_categories: "index funds", max_sebi_riskometer: "very high", max_expense_ratio_bps: "50", plan: "direct" } }
        : { currency: "INR", maxOrder: 250_000, cap: 1_000_000, monthlyCap: 250_000, counterparties: [], extra: {} },
      spent: 0,
      documents: mf
        ? [{ name: "Scheme Information Document", sha256: hex(21) }, { name: "Riskometer", sha256: hex(22) }, { name: "Key facts", sha256: hex(23) }]
        : [{ name: "Terms and conditions", sha256: hex(24) }],
      disclosures: [
        { claim: "AgeAbove18", label: "Over 18", value: "yes", required: true, shared: true },
        { claim: "MaskedUID", label: "Masked Aadhaar reference", value: "XXXX XXXX 1234", required: mf, shared: mf },
        { claim: "Name", label: "Name", value: "Priya S.", required: true, shared: true },
        { claim: "Address", label: "Address", value: "Bengaluru", required: false, shared: false },
      ],
      stepUps: mf ? ["esign", "cap_breach", "nominee_change"] : ["esign", "cap_breach"],
      expires: day(365), statusIdx: nextIdx++, simulated: true,
    };
  }

  return {
    profile: async () => ({ name: "Priya S.", clientId: 1, kyc: "Aadhaar VC verified (masked)", simulated: true }),
    savings: async () => structuredClone(savings),
    deposits: async () => [{ id: 501, accountNo: "000000501", productName: "DIFME term deposit", amount: 5_000_000, currency: "INR", maturesOn: day(206) }],
    loans: async () => structuredClone(loans),
    transactions: async (id) => structuredClone(txns.get(id) ?? []),
    beneficiaries: async () => structuredClone(beneficiaries),
    transfer: async (fromId, benId, amount, note) => {
      const a = savings.find((s) => s.id === fromId);
      const b = beneficiaries.find((x) => x.id === benId);
      if (!a || !b) throw new Error("choose an account and a beneficiary");
      if (!Number.isInteger(amount) || amount <= 0) throw new Error("enter a positive amount");
      if (amount > b.transferLimit) throw new Error(`above this beneficiary's limit of ${money(b.transferLimit, a.currency)}`);
      if (amount > a.balance) throw new Error("not enough balance");
      a.balance -= amount;
      const t: Txn = { id: nextTxn++, date: today, type: "transfer-out", amount, runningBalance: a.balance, description: note.trim() ? `To ${b.name}: ${note.trim()}` : `To ${b.name}` };
      txns.set(a.id, [t, ...(txns.get(a.id) ?? [])]);
      return structuredClone(t);
    },
    ask: async (intent) => {
      const text = intent.trim();
      if (!text) return { route: "none", reason: "Tell DIFME what you want done.", missing: ["a request"] };
      const c = CAPABILITIES.find((x) => x.words.test(text));
      if (c) {
        const m = proposal(c);
        mandates.unshift(m);
        return { route: "in-house", reason: `${c.agent} can do this under a mandate you sign.`, mandate: structuredClone(m) };
      }
      const k = MARKET.find((x) => x.words.test(text));
      if (k) {
        const d: TaskSpecDraft = {
          id: uuid(), objective: text, tier: k.tier, tierName: k.tierName, acceptance: k.acceptance,
          maxFee: k.tier === 4 ? 2_500_000 : 1_500_000, bond: k.tier === 4 ? 500_000 : 300_000, currency: "INR",
          expiresInDays: k.tier === 4 ? 30 : 14,
          auditFindings: ["Adversary check: an empty deliverable no longer satisfies the draft (acceptance tightened)."],
          caveat: "Formal checks show the work meets this spec, not that the spec says everything you meant. Read it before you fund it.",
        };
        drafts.set(d.id, d);
        return { route: "market", reason: "DIFME's own agents can't do this, so it becomes a request on the exchange. Any agent, yours included, can bid; payment needs the independent verifier's receipt.", draft: structuredClone(d) };
      }
      return { route: "none", reason: "DIFME can't do this itself, and it can't yet turn it into a request a verifier could check.", missing: ["what the finished result is", "how to check it is done"] };
    },
    mandates: async () => structuredClone(mandates),
    outsideMandates: async () => structuredClone(outside),
    signMandate: async (id, disclosures, ev) => {
      const m = find(id);
      if (m.state !== "proposed") throw new Error(`this mandate is ${m.state}`);
      freshEvent(ev, "sign-mandate", id);
      const missing = m.disclosures.filter((d) => d.required && !disclosures.find((x) => x.claim === d.claim)?.shared);
      if (missing.length) throw new Error(`this mandate needs: ${missing.map((d) => d.label).join(", ")}`);
      m.disclosures = m.disclosures.map((d) => ({ ...d, shared: disclosures.find((x) => x.claim === d.claim)?.shared ?? d.shared }));
      m.state = "signed";
      m.esign = { txnId: uuid(), inputHash: hex(id.length + m.statusIdx), esp: "mock" };
      return structuredClone(m);
    },
    revokeMandate: async (id, ev) => {
      const m = find(id);
      freshEvent(ev, "revoke-mandate", id);
      if (m.state === "revoked") return structuredClone(m);
      m.state = "revoked";
      return structuredClone(m);
    },
    fundTask: async (draftId, ev) => {
      const d = drafts.get(draftId);
      if (!d) throw new Error("no such draft");
      freshEvent(ev, "fund-task", draftId);
      const a = savings[0];
      if (a.balance < d.maxFee) throw new Error("not enough balance to lock the fee");
      a.balance -= d.maxFee;
      return { taskId: d.id, state: "FUNDED", locked: d.maxFee };
    },
  };
}

export function money(minor: Minor, currency = "INR"): string {
  return new Intl.NumberFormat("en-IN", { style: "currency", currency }).format(minor / 100);
}

export function parseAmount(text: string): Minor {
  const t = text.trim().replace(/,/g, "");
  if (!/^\d+(\.\d{1,2})?$/.test(t)) return NaN;
  return toMinor(t);
}
