// The customer's own account application (ADR-035 §1). Two steps against the bank (saga-orchestrator through the edge,
// route bank-app-apply): an OpenID4VP request the wallet answers with the Aadhaar VC claims, then the Form.io
// application (verticals/account-open/forms/application.form.json) with the request id and the response code the
// wallet came back with. The bank takes the verified name and identity from the presentation, never from the form.
// In a browser (dev server, tests) a simulation answers, and says `simulated`.
import type { BankCall } from "./invest";
import { newRef } from "./invest";
import type { Submission } from "./forms/formio";

export interface Presentation { requestId: string; authorizationRequest: string; expiresAt: number; simulated?: boolean }
export interface ApplicationStatus { applicationId: string; status: string; path: string; reason: string; simulated?: boolean }

export interface ApplyApi {
  presentation(): Promise<Presentation>;
  submit(requestId: string, responseCode: string, form: Submission): Promise<{ applicationId: string }>;
  status(applicationId: string): Promise<ApplicationStatus>;
}

async function json<T>(r: Promise<{ status: number; body: string }>, ok: number[]): Promise<T> {
  const { status, body } = await r;
  const v = body ? JSON.parse(body) : {};
  if (!ok.includes(status)) throw new Error(v.title ?? v.error ?? `HTTP ${status}`);
  return v as T;
}

const BASE = "/bank/v1/kyc";

export function gatewayApply(call: BankCall): ApplyApi {
  return {
    presentation: () => json<Presentation>(call("POST", `${BASE}/presentations`, undefined, newRef("kycp")), [201]),
    submit: (requestId, responseCode, form) =>
      json<{ applicationId: string }>(call("POST", `${BASE}/applications`, { requestId, responseCode, form }, newRef("kyca")), [202]),
    status: (id) => json<ApplicationStatus>(call("GET", `${BASE}/applications/${encodeURIComponent(id)}`), [200]),
  };
}

/** The simulation: the same steps, no bank behind them. */
export function simulatedApply(): ApplyApi {
  const apps = new Map<string, ApplicationStatus>();
  let req = 0;
  return {
    presentation: async () => {
      const requestId = `01900000-0000-7000-8000-${String(++req).padStart(12, "0")}`;
      return { requestId, authorizationRequest: `openid4vp://?client_id=redirect_uri%3Ahttps%3A%2F%2Fvc.difme.local%2Foid4vp%2Fresponse%2F${requestId}&simulated=1`, expiresAt: Math.floor(Date.now() / 1000) + 300, simulated: true };
    },
    submit: async (requestId, responseCode, form) => {
      if (!responseCode) throw new Error("share your identity from the wallet first");
      const id = `c-${requestId}`;
      if (apps.has(id)) throw new Error("this presentation was already used for an application");
      apps.set(id, { applicationId: id, status: form.path === "FULL_KYC_VCIP" ? "AWAITING_VCIP" : "CAPPED", path: String(form.path), reason: "", simulated: true });
      return { applicationId: id };
    },
    status: async (id) => {
      const a = apps.get(id);
      if (!a) throw new Error("no such application");
      return a;
    },
  };
}
