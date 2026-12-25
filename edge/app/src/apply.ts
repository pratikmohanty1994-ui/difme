// The customer's own account application (ADR-035 §1). Two steps against the bank (saga-orchestrator through the edge,
// route bank-app-apply): an OpenID4VP request the wallet answers with the Aadhaar VC claims, then the Form.io
// application (verticals/account-open/forms/application.form.json) with the request id and the response code the
// wallet came back with. The bank takes the verified name and identity from the presentation, never from the form.
// In a browser (dev server, tests) a simulation answers, and says `simulated`.
import type { BankCall } from "./invest";
import { newRef } from "./invest";
import type { DeviceSigner } from "./delegation";
import type { Submission } from "./forms/formio";

export interface Presentation { requestId: string; authorizationRequest: string; expiresAt: number; simulated?: boolean }
export interface ApplicationStatus { applicationId: string; status: string; path: string; reason: string; /** the documents wait for the customer's signature */ toSign?: boolean; /** the message this phone sends to prove its number */ message?: { to: string; text: string }; simulated?: boolean }
export interface Documents { reference: string; text: string }
export interface Signed { state: "signed" | "sent"; txnId?: string }

/** base64url SHA-256 of exactly the text on the screen: the phone signs this, whatever digest the bank names. */
export async function textDigest(text: string): Promise<string> {
  const h = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)));
  return btoa(String.fromCharCode(...h)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export interface ApplyApi {
  presentation(): Promise<Presentation>;
  submit(requestId: string, responseCode: string, form: Submission): Promise<{ applicationId: string }>;
  status(applicationId: string): Promise<ApplicationStatus>;
  /** The message that proves the number, sent from its SIM; the phone network is simulated. */
  sendMessage(applicationId: string): Promise<void>;
  /** The account documents, to be shown in full before they are signed. */
  documents(applicationId: string): Promise<Documents>;
  /** The customer's eSign of the documents shown; `sent` when the eSign provider needs longer (then `signature`). */
  sign(applicationId: string, shown: Documents): Promise<Signed>;
  signature(applicationId: string, txnId: string): Promise<Signed>;
}

async function json<T>(r: Promise<{ status: number; body: string }>, ok: number[]): Promise<T> {
  const { status, body } = await r;
  const v = body ? JSON.parse(body) : {};
  if (!ok.includes(status)) throw new Error(v.title ?? v.error ?? `HTTP ${status}`);
  return v as T;
}

const BASE = "/bank/v1/kyc";

export function gatewayApply(call: BankCall, device: Pick<DeviceSigner, "holder" | "confirm">): ApplyApi {
  const at = (id: string, step = "") => `${BASE}/applications/${encodeURIComponent(id)}${step}`;
  return {
    presentation: () => json<Presentation>(call("POST", `${BASE}/presentations`, undefined, newRef("kycp")), [201]),
    submit: (requestId, responseCode, form) =>
      json<{ applicationId: string }>(call("POST", `${BASE}/applications`, { requestId, responseCode, form }, newRef("kyca")), [202]),
    status: (id) => json<ApplicationStatus>(call("GET", at(id)), [200]),
    sendMessage: async (id) => { await json(call("POST", at(id, "/message"), undefined, newRef("kycm")), [202]); },
    documents: (id) => json<Documents>(call("GET", at(id, "/documents")), [200]),
    sign: async (id, shown) => {
      const { jwk } = await device.holder();
      const e = await device.confirm("esign", shown.reference, await textDigest(shown.text));
      return json<Signed>(call("POST", at(id, "/esign"), { holderJwk: jwk, surfaceEvent: { event_jws: e.eventJws, device_eat: e.deviceEat } }, newRef("kycs")), [200, 202]);
    },
    signature: (id, txnId) => json<Signed>(call("POST", at(id, "/esign"), { txnId }, newRef("kycs")), [200, 202]),
  };
}

/** The simulation: the same steps, no bank behind them. */
export function simulatedApply(): ApplyApi {
  const apps = new Map<string, ApplicationStatus>();
  const own = (id: string) => {
    const a = apps.get(id);
    if (!a) throw new Error("no such application");
    return a;
  };
  let req = 0;
  return {
    presentation: async () => {
      const requestId = `01900000-0000-7000-8000-${String(++req).padStart(12, "0")}`;
      return { requestId, authorizationRequest: `openid4vp://?client_id=decentralized_identifier%3Adid%3Aweb%3Avc.difme.local&request_uri=https%3A%2F%2Fvc.difme.local%2Foid4vp%2Frequest%2F${requestId}&simulated=1`, expiresAt: Math.floor(Date.now() / 1000) + 300, simulated: true };
    },
    submit: async (requestId, responseCode, form) => {
      if (!responseCode) throw new Error("share your identity from the wallet first");
      const id = `c-${requestId}`;
      if (apps.has(id)) throw new Error("this presentation was already used for an application");
      apps.set(id, { applicationId: id, status: "AWAITING_NUMBER", path: String(form.path), reason: "", toSign: false, message: { to: "DIFMEBANK", text: "DIFME KYC SIMULATED" }, simulated: true });
      return { applicationId: id };
    },
    status: async (id) => ({ ...own(id) }),
    sendMessage: async (id) => {
      const a = own(id);
      if (!a.message) throw new Error("this application waits for no message");
      delete a.message;
      a.status = a.path === "FULL_KYC_VCIP" ? "AWAITING_VCIP" : "CAPPED";
      a.toSign = true;
    },
    documents: async (id) => ({ reference: own(id).applicationId, text: "SAVINGS ACCOUNT: DOCUMENTS TO SIGN (simulated)\n\nKey facts, terms and tax declaration of the account." }),
    sign: async (id) => {
      own(id).toSign = false;
      return { state: "signed" };
    },
    signature: async () => ({ state: "signed" }),
  };
}
