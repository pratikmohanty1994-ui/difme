// What agents outside the bank may do with the customer's account (ADR-040): requests to answer, payments and service
// requests that wait for the customer, permissions given, and ending one. Served by the open-finance gateway's customer
// side (api/openapi/open-finance.openapi.yaml) through the shell. A yes is signed in the core over the statement shown
// here (`permission_confirm`); a no, or ending a permission, needs only the sign-in, because it can only take power away.
import { invoke, isTauri } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { money } from "./bank";
import type { BankCall } from "./invest";

export interface AccountRead { type: "account_read"; datatypes: ("balances" | "transactions")[] }
export type Mode = "authorised" | "user_consented" | "autonomous";
export interface PaymentInitiation {
  type: "payment_initiation"; mode: Mode; rail: "recurring" | "block"; payee: string; category: string; currency: string; not_after: number;
  per_payment_minor?: number; per_period_minor?: number; period?: "day" | "week" | "month"; period_count?: number; total_minor?: number; block_minor?: number;
}
export interface ServiceInitiation { type: "service_initiation"; mode: Mode; verbs: string[] }
export type Detail = AccountRead | PaymentInitiation | ServiceInitiation;

export interface GrantStatement {
  approval_id: string; client_id: string; client_name: string; grant_management_action: "create" | "merge" | "replace"; level: "read" | "write";
  upgrade: boolean; expires_at: number; grant_id?: string; authorization_details: Detail[];
}
interface HoldBase { hold_id: string; grant_id: string; client_id: string; client_name: string; expires_at: number }
export interface PaymentStatement extends HoldBase { kind: "payment"; mandate_id: string; amount_minor: number; currency: string; payee: string; category: string }
export interface ServiceStatement extends HoldBase { kind: "service"; verb: string; request: Record<string, unknown> }
export type HoldStatement = PaymentStatement | ServiceStatement;

export interface Headroom {
  mandate_id: string; state: string; payee: string; category: string; currency: string;
  next_payment_minor: number; period_minor: number; total_minor: number; not_after: number; simulated: boolean;
}
export interface Permission {
  grant_id: string; client_id: string; client_name: string; level: "read" | "write"; state: string; created_at: number; expires_at: number;
  authorization_details: Detail[]; mandates?: Headroom[];
}
export interface AuditEntry { grant_id: string; actor: string; action: string; subject: string | null; outcome: string; at: number }

/** What came of a yes. `simulated`: for a service request, that nothing acts on what the bank recorded. */
export interface Outcome { state: string; reason?: string; simulated?: boolean }

export interface PermissionsApi {
  readonly simulated: boolean;
  /** Opens an agent's request from its link; from then on only this customer can answer it. */
  open(link: string): Promise<GrantStatement>;
  /** Answers it; the customer's browser then goes back to the agent. */
  decide(s: GrantStatement, approve: boolean): Promise<void>;
  holds(): Promise<HoldStatement[]>;
  /** Answers it, and says what came of it. */
  answer(s: HoldStatement, approve: boolean): Promise<Outcome>;
  permissions(): Promise<Permission[]>;
  revoke(grantId: string): Promise<void>;
  audit(): Promise<AuditEntry[]>;
}

// ------------------------------------------------------------------------------------------------ in plain words

const VERB: Record<string, string> = {
  open_deposit: "open a deposit", close_deposit: "close a deposit", update_nominee: "change your nominee", raise_dispute: "raise a dispute",
  stop_cheque: "stop a cheque", update_contact: "change your contact details",
};
/** The gateway runs only these without asking, and only for an autonomous permission (Actions.UNPROMPTED). */
const UNPROMPTED = new Set(["raise_dispute", "stop_cheque"]);
const words = (s: string) => s.replace(/_/g, " ");
/** What came of the customer's answer: a yes is not yet the bank's doing it. */
export function outcome(h: HoldStatement, yes: boolean, o: Outcome): string {
  if (!yes) return "Declined. Nothing was done.";
  if (h.kind === "payment") return "Confirmed.";
  if (o.state === "ACCEPTED") return "Confirmed. The bank hasn't answered yet; it is asked again until it does.";
  if (o.state === "REFUSED") return `Confirmed, but the bank didn't do it${o.reason ? `: ${o.reason}` : ""}.`;
  return o.simulated ? "Confirmed. The bank recorded it. In this simulation nothing acts on it." : "Confirmed. The bank has done it.";
}
export const verb = (v: string) => VERB[v] ?? words(v);
export const day = (epochS: number) => new Date(epochS * 1000).toLocaleDateString("en-IN", { day: "numeric", month: "short", year: "numeric" });

export interface Plain { title: string; lines: string[]; asks: string; money: boolean }

/** One thing an agent asks for, as the customer reads it before saying yes. */
export function plain(d: Detail): Plain {
  if (d.type === "account_read") {
    const what = d.datatypes.map((t) => (t === "balances" ? "your balances" : "your transactions"));
    return { title: `See ${what.join(" and ")}`, lines: ["It can look. It can't move money."], asks: "", money: false };
  }
  if (d.type === "service_initiation") {
    const alone = d.mode === "autonomous" ? d.verbs.filter((v) => UNPROMPTED.has(v)) : [];
    return {
      title: `Ask the bank to ${d.verbs.map(verb).join(", ")}`, lines: [], money: false,
      asks: alone.length ? `It may ${alone.map(verb).join(" and ")} without asking you.${alone.length < d.verbs.length ? " Everything else waits for your yes." : ""}` : "Each request waits for your yes.",
    };
  }
  const m = (v?: number) => money(v ?? 0, d.currency);
  const lines = d.rail === "block"
    ? [`${m(d.block_minor)} is set aside in your account; it can pay from that and no more`, ...(d.per_payment_minor ? [`Up to ${m(d.per_payment_minor)} a payment`] : [])]
    : [`Up to ${m(d.per_payment_minor)} a payment`, `Up to ${m(d.per_period_minor)} a ${d.period}, for ${d.period_count} ${d.period}${d.period_count === 1 ? "" : "s"}`, `Never more than ${m(d.total_minor)} in all`];
  return {
    title: `Pay ${d.payee} (${words(d.category)})`, lines: [...lines, `Until ${day(d.not_after)}`], money: true,
    asks: d.mode === "authorised" ? "Every payment waits for your yes." : "Payments within these limits don't ask you again. A payment that looks different waits for your yes.",
  };
}

// ------------------------------------------------------------------------------------------------ the request's link

const LINK = "dev.difme.bank:/permissions/approve?";

export function parseLink(link: string): { client_id: string; request_uri: string } {
  const q = new URLSearchParams(link.startsWith(LINK) ? link.slice(LINK.length) : "");
  const client_id = q.get("client_id"), request_uri = q.get("request_uri");
  if (!client_id || !request_uri) throw new Error("This link isn't a request from an agent.");
  return { client_id, request_uri };
}

export interface ApprovalLinks {
  /** The link the app was opened with, once. */
  initial(): Promise<string | null>;
  /** Later links; returns a stop function. */
  watch(on: (link: string) => void): Promise<() => void>;
}

const take = () => invoke<string | null>("approval_launch_link");
export const approvalLinks: ApprovalLinks = isTauri()
  ? { initial: take, watch: (on) => listen<string>("approval-link", async (e) => { await take(); on(e.payload); }) }
  : { initial: async () => null, watch: async () => () => {} };

// ------------------------------------------------------------------------------------------------ against the gateway

interface CoreEvent { eventJws: string; deviceEat: string }

export function gatewayPermissions(call: BankCall, core: typeof invoke = invoke): PermissionsApi {
  const at = "/of/v1/customer";
  async function send<T>(method: string, path: string, body?: unknown): Promise<T> {
    const r = await call(method, `${at}${path}`, body);
    if (r.status === 200) return JSON.parse(r.body) as T;
    if (r.status === 401) throw new Error("You're signed out. Sign in again.");
    let why: string | undefined;
    try { const p = JSON.parse(r.body) as { title?: string; error_description?: string }; why = p.title ?? p.error_description; } catch { /* not ours to read */ }
    throw new Error(why ? why[0].toUpperCase() + why.slice(1) : `The bank didn't answer (HTTP ${r.status}).`);
  }
  async function answer(statement: GrantStatement | HoldStatement, approve: boolean) {
    if (!approve) return { approve };
    const { jwk } = await core<{ jwk: Record<string, string> }>("holder_identity");
    const e = await core<CoreEvent>("permission_confirm", { statement });
    return { approve, holder_jwk: jwk, surface_event: { event_jws: e.eventJws, device_eat: e.deviceEat } };
  }
  const id = encodeURIComponent;
  return {
    simulated: false,
    open: async (link) => (await send<{ statement: GrantStatement }>("POST", "/approvals", parseLink(link))).statement,
    decide: async (s, approve) => {
      const r = await send<{ redirect: string }>("POST", `/approvals/${id(s.approval_id)}/decision`, await answer(s, approve));
      await core("agent_return", { url: r.redirect });
    },
    holds: async () => (await send<{ holds: { statement: HoldStatement }[] }>("GET", "/holds")).holds.map((h) => h.statement),
    answer: async (s, approve) => send<Outcome>("POST", `/holds/${id(s.hold_id)}/decision`, await answer(s, approve)),
    permissions: async () => (await send<{ permissions: Permission[] }>("GET", "/permissions")).permissions,
    revoke: async (g) => { await send("POST", `/grants/${id(g)}/revoke`, {}); },
    audit: async () => (await send<{ entries: AuditEntry[] }>("GET", "/audit")).entries,
  };
}

// ------------------------------------------------------------------------------------------------ simulation

/** Stands in for the gateway in a browser and in tests, and says so. */
export function simulatedPermissions(now = () => Math.floor(Date.now() / 1000)): PermissionsApi {
  const t = now(), DAY = 86_400;
  const groceries: PaymentInitiation = {
    type: "payment_initiation", mode: "user_consented", rail: "recurring", payee: "merchant:fresh-basket", category: "groceries", currency: "INR",
    not_after: t + 90 * DAY, per_payment_minor: 150_000, per_period_minor: 400_000, period: "month", period_count: 3, total_minor: 1_200_000,
  };
  const headroom: Headroom = {
    mandate_id: "m-1", state: "ACTIVE", payee: groceries.payee, category: "groceries", currency: "INR", next_payment_minor: 150_000,
    period_minor: 265_000, total_minor: 1_065_000, not_after: groceries.not_after, simulated: true,
  };
  let given: Permission[] = [
    { grant_id: "g-1", client_id: "pantry", client_name: "Pantry Helper", level: "write", state: "ACTIVE", created_at: t - 5 * DAY, expires_at: t + 90 * DAY, authorization_details: [groceries], mandates: [headroom] },
    { grant_id: "g-2", client_id: "tally", client_name: "Tally Budget", level: "read", state: "ACTIVE", created_at: t - 20 * DAY, expires_at: t + 60 * DAY, authorization_details: [{ type: "account_read", datatypes: ["balances", "transactions"] }] },
  ];
  let waiting: HoldStatement[] = [
    { kind: "payment", hold_id: "h-1", grant_id: "g-1", client_id: "pantry", client_name: "Pantry Helper", expires_at: t + 600, mandate_id: "m-1", amount_minor: 149_900, currency: "INR", payee: groceries.payee, category: "electronics" },
  ];
  const log: AuditEntry[] = [{ grant_id: "g-1", actor: "agent", action: "pay", subject: "h-1", outcome: "HELD", at: t - 60 }];
  const say = (grant_id: string, action: string, subject: string, outcome: string) => log.unshift({ grant_id, actor: "customer", action, subject, outcome, at: now() });
  return {
    simulated: true,
    open: async (link) => {
      const { client_id } = parseLink(link);
      return { approval_id: "a-1", client_id, client_name: "Trip Planner", grant_management_action: "create", level: "write", upgrade: false, expires_at: now() + 300,
        authorization_details: [{ ...groceries, mode: "autonomous", rail: "block", payee: "merchant:blue-rail", category: "travel", block_minor: 800_000 }, { type: "service_initiation", mode: "autonomous", verbs: ["raise_dispute", "update_contact"] }] };
    },
    decide: async (s, approve) => {
      if (approve) given = [{ grant_id: "g-3", client_id: s.client_id, client_name: s.client_name, level: s.level, state: "ACTIVE", created_at: now(), expires_at: now() + 90 * DAY, authorization_details: s.authorization_details }, ...given];
    },
    holds: async () => waiting,
    answer: async (s, approve) => { waiting = waiting.filter((h) => h.hold_id !== s.hold_id); say(s.grant_id, approve ? "confirm_payment" : "decline_payment", s.hold_id, approve ? "SETTLED" : "DECLINED"); return { state: approve ? "SETTLED" : "DECLINED" }; },
    permissions: async () => given,
    revoke: async (g) => {
      given = given.map((p) => (p.grant_id === g ? { ...p, state: "REVOKED", mandates: undefined } : p));
      waiting = waiting.filter((h) => h.grant_id !== g);
      say(g, "revoke", g, "REVOKED");
    },
    audit: async () => log,
  };
}
