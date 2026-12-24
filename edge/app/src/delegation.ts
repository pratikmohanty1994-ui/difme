// Delegation to the task exchange from the bank app (ADR-038 B7), through the bank's facade (rails-worker
// /bank/v1/delegation, behind the gateway's bank route). The facade is the TaskSpec's buyer and the front door drafts and
// audits the spec, but only this device signs it: the core signs the audited JCS bytes with the customer's own holder
// key (src-tauri `task_sign`), and the exchange verifies them under the key the facade registered for this customer.
// Funding locks the fee ceiling on the customer's own savings account first; the facade settles it when the task ends.
import type { BankCall } from "./invest";

const D = "/bank/v1/delegation";

/**
 * The device: the public holder key, signatures over a drafted limit or TaskSpec, and the customer's confirmation on the
 * trusted surface. No key ever reaches the page.
 */
export interface DeviceSigner {
  holder(): Promise<{ jwk: Record<string, string> }>;
  signTask(specJcs: string, digest: string): Promise<{ jws: string; kid: string }>;
  signMandate(mandate: unknown): Promise<{ jws: string; digest: string }>;
  confirm(action: "register" | "revoke" | "esign", mandateId: string, digest?: string): Promise<{ eventJws: string; deviceEat: string }>;
}

/** What the customer lets DIFME fund on the exchange: an open mandate signed on this device, checked at every funding. */
export interface Limit {
  mandate_id: string;
  currency: string;
  per_task_minor: number;
  total_minor: number;
  used_minor: number;
  left_minor: number;
  expires_at: number;     // epoch seconds
}

/** A limit to review: exactly the mandate this device will sign. */
export interface LimitDraft {
  mandate_id: string;
  terms: string;
  mandate: { exp: number; policy_constraints: { currency: string; max_order_minor: number; cap_minor: number } };
}

export interface TemplateParam { min: number; max: number; description: string }
export interface Template { pack: string; template: string; version: string; title: string; tier: number; params: Record<string, TemplateParam> }

export interface DraftRequest {
  openMandateId: string;
  objective: string;
  pack: string;
  template: string;
  params: Record<string, number>;
  bondMinor: number;
  expiresAt: number;     // epoch seconds
}

export interface Counterexample { id: string; description: string; model: Record<string, number> }

/** One round at the front door (spec-compiler Decision), as the facade passes it on. */
export interface Decision {
  intent_id: string;
  round: number;
  route: "in_house" | "market" | "none";
  status: "in_house" | "draft" | "needs_changes" | "refused" | "deferred";
  reason: string;
  missing: string[];
  template?: string;
  spec?: { task_id: string; max_fee_minor: number; collateral_bond_minor: number; currency: string; expires_at: number; objective: string; verification: { tier: number } };
  spec_jcs?: string;
  spec_digest?: string;
  audit?: { findings: string[]; counterexamples: Counterexample[]; caveat: string; headroom_minor: number };
}

export type TaskState = "OPEN" | "FUNDED" | "SUBMITTED" | "COMPLETED" | "REJECTED" | "EXPIRED";

export interface TaskView {
  task_id: string;
  state: TaskState;
  spec_digest: string;
  /** The awarded provider and the fee it bid, from the award on. */
  provider: string | null;
  fee_minor: number | null;
  max_fee_minor: number;
  collateral_bond_minor: number;
  paid_minor: number;
  refunded_minor: number;
  slashed_minor: number;
  expires_at: number;
  receipt_id: string | null;
}

export interface Delegation {
  limit(): Promise<Limit | null>;
  draftLimit(perTaskMinor: number, totalMinor: number, validDays: number): Promise<LimitDraft>;
  /** Signs the reviewed limit on the device, with the customer's confirmation, and registers it. */
  approveLimit(d: LimitDraft): Promise<Limit | null>;
  revokeLimit(mandateId: string): Promise<Limit | null>;
  templates(): Promise<Template[]>;
  draft(req: DraftRequest): Promise<Decision>;
  /** Registers this device's key once, signs the audited draft on the device and opens the task. */
  open(d: Decision): Promise<TaskView>;
  task(taskId: string): Promise<{ task: TaskView; validations: unknown[] }>;
  award(taskId: string): Promise<TaskView>;
  /** Locks the fee ceiling on `fromAccountId` (the customer's own), then funds the awarded task. */
  fund(t: TaskView, fromAccountId: number): Promise<TaskView>;
  refund(taskId: string): Promise<TaskView>;
}

/** RFC 9562 UUIDv7: the facade takes only these as Idempotency-Key and intent ids. */
export function uuid7(now: number = Date.now(), rnd: (n: number) => Uint8Array = (n) => crypto.getRandomValues(new Uint8Array(n))): string {
  const b = rnd(16);
  let t = now;
  for (let i = 5; i >= 0; i--) {
    b[i] = t % 256;
    t = Math.floor(t / 256);
  }
  b[6] = 0x70 | (b[6] & 0x0f);
  b[8] = 0x80 | (b[8] & 0x3f);
  const h = Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}

async function ok<T>(r: Promise<{ status: number; body: string }>): Promise<T> {
  const { status, body } = await r;
  if (status >= 200 && status < 300) return JSON.parse(body) as T;
  let why = "";
  try {
    why = (JSON.parse(body) as { message?: string }).message ?? "";
  } catch {
    // not JSON: the status says enough
  }
  throw new Error(status === 401 ? "signed out: sign in again" : why || `delegation: HTTP ${status}`);
}

export function gatewayDelegation(call: BankCall, device: DeviceSigner, key: () => string = () => uuid7()): Delegation {
  let registered: Promise<string> | null = null;
  const register = () => {
    // once per session; the facade answers the same kid for the same key (idempotent by key at the exchange)
    registered ??= device.holder().then((h) => ok<{ kid: string }>(call("POST", `${D}/keys`, { jwk: h.jwk }, key())).then((r) => r.kid));
    registered.catch(() => (registered = null));
    return registered;
  };
  const limitAt = (r: Promise<{ status: number; body: string }>) => ok<{ limit: Limit | null }>(r).then((x) => x.limit);
  return {
    limit: () => limitAt(call("GET", `${D}/limits`)),
    draftLimit: async (perTask, total, days) =>
      ok<LimitDraft>(call("POST", `${D}/limits`, { jwk: (await device.holder()).jwk, per_task_minor: perTask, total_minor: total, valid_days: days })),
    approveLimit: async (d) => {
      const signed = await device.signMandate(d.mandate);
      const e = await device.confirm("register", d.mandate_id, signed.digest);
      return limitAt(call("POST", `${D}/limits/${encodeURIComponent(d.mandate_id)}/register`, { jws: signed.jws, event_jws: e.eventJws, device_eat: e.deviceEat }));
    },
    revokeLimit: async (id) => {
      const e = await device.confirm("revoke", id);
      return limitAt(call("POST", `${D}/limits/${encodeURIComponent(id)}/revoke`, { event_jws: e.eventJws, device_eat: e.deviceEat }));
    },
    templates: async () => (await ok<{ market: Template[] }>(call("GET", `${D}/templates`))).market,
    draft: (r) =>
      ok<Decision>(call("POST", `${D}/intents`, {
        intent_id: key(), open_mandate_id: r.openMandateId, objective: r.objective, pack: r.pack, template: r.template,
        params: r.params, collateral_bond_minor: r.bondMinor, expires_at: r.expiresAt,
      })),
    open: async (d) => {
      if (d.status !== "draft" || !d.spec_jcs || !d.spec_digest) throw new Error("only a clean draft can be signed");
      const kid = await register();
      const signed = await device.signTask(d.spec_jcs, d.spec_digest);
      if (signed.kid !== kid) throw new Error("this device's key is not the one registered for you");
      return ok<TaskView>(call("POST", `${D}/tasks`, { jws: signed.jws }, key()));
    },
    task: (id) => ok<{ task: TaskView; validations: unknown[] }>(call("GET", `${D}/tasks/${encodeURIComponent(id)}`)),
    award: (id) => ok<TaskView>(call("POST", `${D}/tasks/${encodeURIComponent(id)}/award`, undefined, key())),
    fund: (t, from) => {
      if (!t.provider) throw new Error("award the task before funding it");
      return ok<TaskView>(call("POST", `${D}/tasks/${encodeURIComponent(t.task_id)}/fund`, {
        from_account_id: from, expected_max_fee_minor: t.max_fee_minor, expected_spec_digest: t.spec_digest, provider: t.provider,
      }, key()));
    },
    refund: (id) => ok<TaskView>(call("POST", `${D}/tasks/${encodeURIComponent(id)}/refund`, undefined, key())),
  };
}
