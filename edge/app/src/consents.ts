// Account data the customer lets an institution see through an account aggregator, and what agents may do with it
// (ADR-040 C2). Served by the aggregator's customer side through the shell. A yes is signed in the core over the whole
// consent shown here; a no, or ending a consent, needs only the sign-in, because it can only take something away.
import { invoke } from "@tauri-apps/api/core";
import type { BankCall } from "./invest";
import { day } from "./permissions";

export type Output = "income_summary" | "cashflow_summary" | "spending_categories" | "affordability_band";
export interface Processing {
  vocabulary: string; agent_classes: { class: string; manifest_hash: string }[]; kinds: Output[]; side_effects: "derive_only" | "internal_action";
  retained_outputs: { output: Output; ttl_seconds: number }[]; forbidden_transforms: string[];
}
/** The consent as the aggregator will sign it. It is confirmed whole, so nothing in it is left out of what is shown. */
export interface ConsentStatement {
  consent_handle: string; aa: string; provider: string; institution: string; purpose: { code: string; text: string }; data_scopes: ("deposit.balance" | "deposit.transactions")[];
  data_range: { from: string; to: string }; frequency: { unit: "HOUR" | "DAY" | "MONTH" | "YEAR"; value: number }; data_life_seconds: number;
  issued_at: number; expires_at: number; processing?: Processing;
}
export type ConsentState = "WAITING" | "ACTIVE" | "DECLINED" | "REVOKED" | "EXPIRED";
export interface Consent { consent_handle: string; institution_name: string; state: ConsentState; statement: ConsentStatement }
export interface Receipt { state: string; summary: string; lines: { at: number; text: string }[]; checked: boolean }

export interface ConsentsApi {
  readonly simulated: boolean;
  list(): Promise<Consent[]>;
  decide(c: Consent, approve: boolean): Promise<void>;
  revoke(handle: string): Promise<void>;
  /** What was done with the data so far; the aggregator has checked that no entry is missing. */
  receipt(handle: string): Promise<Receipt>;
}

// ------------------------------------------------------------------------------------------------ in plain words

const OUTPUT: Record<Output, string> = {
  income_summary: "a summary of your income", cashflow_summary: "a month-by-month summary of money in and out",
  spending_categories: "what you spend by category", affordability_band: "an estimate of what you can afford",
};
const NEVER: Record<string, string> = {
  aggregate: "add your figures up", classify: "sort your spending into categories", score: "score you", share_with_tool: "pass results to other systems",
  train_model: "train an AI model on it", marketing_profile: "build a marketing profile of you",
};
const words = (s: string) => s.replace(/[_-]/g, " ");
const list = (l: string[]) => (l.length < 2 ? l.join("") : `${l.slice(0, -1).join(", ")} and ${l[l.length - 1]}`);
export function span(seconds: number): string {
  for (const [name, size] of [["day", 86_400], ["hour", 3_600], ["minute", 60]] as const) {
    if (seconds >= size && (seconds % size === 0 || seconds >= 2 * size)) { const n = Math.floor(seconds / size); return `${n} ${name}${n === 1 ? "" : "s"}`; }
  }
  return `${seconds} seconds`;
}

export interface PlainConsent { sees: string[]; agents: string[]; never: string[] }

export function plainConsent(s: ConsentStatement): PlainConsent {
  const date = (d: string) => day(Date.parse(`${d}T12:00:00Z`) / 1000);
  const what = s.data_scopes.map((x) => (x === "deposit.balance" ? "your balance" : `your transactions from ${date(s.data_range.from)} to ${date(s.data_range.to)}`));
  const n = s.frequency.value;
  const sees = [`It may see ${list(what)}`, `At most ${n === 1 ? "once" : `${n} times`} in ${s.frequency.unit === "HOUR" ? "an" : "a"} ${s.frequency.unit.toLowerCase()}, until ${day(s.expires_at)}`, `The data is deleted after ${span(s.data_life_seconds)}`];
  const p = s.processing;
  if (!p) return { sees, agents: ["No AI agent may use this data"], never: [] };
  return {
    sees,
    agents: [
      `Only ${list(p.agent_classes.map((a) => words(a.class)))} may work on it, inside a protected environment`,
      `They may work out ${list(p.kinds.map((k) => OUTPUT[k] ?? words(k)))}`,
      p.side_effects === "derive_only" ? "They can't do anything with the result by themselves" : "They may start steps at the institution, such as opening a review",
      ...p.retained_outputs.map((o) => `The institution may keep ${OUTPUT[o.output] ?? words(o.output)} for up to ${span(o.ttl_seconds)}`),
    ],
    never: p.forbidden_transforms.map((t) => NEVER[t] ?? words(t)),
  };
}

// ------------------------------------------------------------------------------------------------ against the aggregator

export function gatewayConsents(call: BankCall, core: typeof invoke = invoke): ConsentsApi {
  const at = "/aa/v1/customer/consents", id = encodeURIComponent;
  async function send<T>(method: string, path: string, body?: unknown): Promise<T> {
    const r = await call(method, `${at}${path}`, body);
    if (r.status === 200) return JSON.parse(r.body) as T;
    if (r.status === 401) throw new Error("You're signed out. Sign in again.");
    let why: string | undefined;
    try { why = (JSON.parse(r.body) as { title?: string }).title; } catch { /* not ours to read */ }
    throw new Error(why ? why[0].toUpperCase() + why.slice(1) : `The account aggregator didn't answer (HTTP ${r.status}).`);
  }
  return {
    simulated: false,
    list: async () => (await send<{ consents: Consent[] }>("GET", "")).consents,
    decide: async (c, approve) => {
      let body: unknown = { approve };
      if (approve) {
        const { jwk } = await core<{ jwk: Record<string, string> }>("holder_identity");
        const e = await core<{ eventJws: string; deviceEat: string }>("permission_confirm", { statement: c.statement });
        body = { approve, holder_jwk: jwk, surface_event: { event_jws: e.eventJws, device_eat: e.deviceEat } };
      }
      await send("POST", `/${id(c.consent_handle)}/decision`, body);
    },
    revoke: async (h) => { await send("POST", `/${id(h)}/revoke`, {}); },
    receipt: async (h) => (await send<{ receipt: Receipt }>("GET", `/${id(h)}/receipt`)).receipt,
  };
}

// ------------------------------------------------------------------------------------------------ simulation

/** Stands in for the aggregator in a browser and in tests, and says so. */
export function simulatedConsents(now = () => Math.floor(Date.now() / 1000)): ConsentsApi {
  const t = now(), DAY = 86_400, iso = (s: number) => new Date(s * 1000).toISOString().slice(0, 10);
  const statement = (handle: string, institution: string, text: string, processing?: Processing): ConsentStatement => ({
    consent_handle: handle, aa: "aa-sim", provider: "bank-sim", institution, purpose: { code: "103", text }, data_scopes: ["deposit.balance", "deposit.transactions"],
    data_range: { from: iso(t - 90 * DAY), to: iso(t) }, frequency: { unit: "MONTH", value: 1 }, data_life_seconds: 7 * DAY, issued_at: t, expires_at: t + 30 * DAY, ...(processing ? { processing } : {}),
  });
  const work: Processing = {
    vocabulary: "aa-processing/1", agent_classes: [{ class: "loan-analyst", manifest_hash: "A".repeat(43) }], kinds: ["income_summary", "affordability_band"], side_effects: "derive_only",
    retained_outputs: [{ output: "affordability_band", ttl_seconds: DAY }], forbidden_transforms: ["train_model", "marketing_profile"],
  };
  const done = new Map<string, Receipt["lines"]>([["c-2", [
    { at: t - 3 * DAY, text: "DIFME Bank sent your data, locked so that only the protected environment can open it." },
    { at: t - 3 * DAY + 4, text: "Loan analyst opened your data inside the protected environment." },
    { at: t - 3 * DAY + 5, text: "Loan analyst worked out a summary of your income. The result was not kept here." },
  ]]]);
  let all: Consent[] = [
    { consent_handle: "c-1", institution_name: "Hearth Home Loans", state: "WAITING", statement: statement("c-1", "hearth", "To decide on your home loan", work) },
    { consent_handle: "c-2", institution_name: "Northside Finance", state: "ACTIVE", statement: statement("c-2", "northside", "To check what you can borrow", work) },
  ];
  const set = (h: string, state: ConsentState) => { all = all.map((c) => (c.consent_handle === h ? { ...c, state } : c)); };
  const add = (h: string, text: string) => done.set(h, [...(done.get(h) ?? []), { at: now(), text }]);
  return {
    simulated: true,
    list: async () => all,
    decide: async (c, approve) => {
      set(c.consent_handle, approve ? "ACTIVE" : "DECLINED");
      if (approve) add(c.consent_handle, "DIFME Bank sent your data, locked so that only the protected environment can open it.");
    },
    revoke: async (h) => { set(h, "REVOKED"); add(h, "Your data was deleted."); },
    receipt: async (h) => ({ state: all.find((c) => c.consent_handle === h)!.state, summary: "", lines: done.get(h) ?? [], checked: true }),
  };
}
