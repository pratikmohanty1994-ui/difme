// The holder wallet (ADR-034, ADR-039) through the core: credentials sealed under the TEE, OpenID4VCI offers taken with
// the transaction code the human types, deferred issuances polled. The page never sees a key or a raw token.
// Outside the app a simulation answers, and everything it returns says `simulated`.
import { invoke, isTauri } from "@tauri-apps/api/core";

export interface Claim { name: string; value: unknown }

export interface Credential {
  id: string;
  kind: string;
  vct: string;
  issuer: string;
  claims: Claim[];
  issuedAt: number;
  expiresAt: number | null;
  status: { uri: string; idx: number } | null;
  simulated: boolean;
}

export interface Offer {
  issuer: string;
  configurationIds: string[];
  names: string[];
  txCode: { inputMode: string; length: number | null; description: string | null } | null;
}

export type Received =
  | { result: "Issued"; credential: Credential }
  | { result: "Deferred"; transactionId: string; configurationId: string };

/** An OpenID4VP request as the consent screen shows it: who asks, and per query which held credential answers it. */
export interface PresentationRequest {
  verifier: string;
  clientId: string;
  queries: { queryId: string; credentialId: string; kind: string; claims: string[]; simulated: boolean }[];
}

export interface PresentationDone { redirect: string | null; responseCode: string | null; simulated?: boolean }

export interface CredentialApi {
  list(): Promise<{ credentials: Credential[]; pending: number }>;
  offer(link: string): Promise<Offer>;
  accept(txCode?: string): Promise<Received[]>;
  poll(): Promise<Received[]>;
  remove(id: string): Promise<boolean>;
  /**
   * OpenID4VP (ADR-039): opens an openid4vp:// request for the consent screen (nothing is sent yet), then answers
   * it with exactly the claims shown, or declines it. Both resolve with the verifier's redirect and the response_code
   * it carries (the bank app hands that code to its own backend, which collects the result from the verifier).
   */
  openRequest(link: string): Promise<PresentationRequest>;
  answerRequest(): Promise<PresentationDone>;
  declineRequest(): Promise<PresentationDone>;
}

const tauri: CredentialApi = {
  list: () => invoke("credentials_list"),
  offer: (link) => invoke("credential_offer", { link }),
  accept: (txCode) => invoke("credential_accept", { txCode: txCode ?? null }),
  poll: () => invoke("credentials_poll"),
  remove: (id) => invoke("credential_delete", { id }),
  openRequest: (link) => invoke("presentation_open", { link }),
  answerRequest: () => invoke("presentation_answer"),
  declineRequest: () => invoke("presentation_decline"),
};

/** How the screens name the credential types the platform issues (CredentialTypes in vc-mandate-svc). */
export const KINDS: Record<string, string> = {
  BankAccountVC: "Bank account",
  MutualFundFolioVC: "Mutual fund folio",
  SIPMandateVC: "SIP mandate",
  ExecutedAgreementVC: "Signed agreement",
  DeliverableVC: "Accepted deliverable",
  WorkAttestationVC: "Work record",
  AadhaarVC: "Aadhaar (sandbox)",
};

export function kindLabel(kind: string): string {
  return KINDS[kind] ?? kind;
}

const LABELS: Record<string, string> = {
  account_ref: "Account", ifsc: "IFSC", kyc_path: "KYC route", kyc_status: "KYC status", amc: "Fund house", rta: "Registrar",
  ResidentName: "Name", DateOfBirth: "Date of birth", Gender: "Gender", Address: "Address", MaskedUID: "Masked UID", AgeAbove18: "Over 18",
  sip_ref: "SIP", folio_ref: "Folio", scheme_code: "Scheme", amount_minor: "Amount", kyc_upgrade_due: "Full KYC due by", debit_day: "Debit day",
};

/** KYC routes as people read them (ADR-035). */
const KYC: Record<string, string> = {
  FULL_KYC_VCIP: "Full KYC (video call)", CAPPED_OTP_EKYC: "OTP e-KYC, limits apply", NON_F2F_EDD: "Remote, with extra checks",
};

/** Claim names as people read them. */
export function claimLabel(name: string): string {
  if (LABELS[name]) return LABELS[name];
  const s = name.replace(/_minor$/, "").replace(/_/g, " ");
  return s.charAt(0).toUpperCase() + s.slice(1);
}

export function claimValue(v: unknown, name = ""): string {
  if (v === null || v === undefined) return "";
  if (name === "kyc_path" && typeof v === "string" && KYC[v]) return KYC[v];
  if (name.endsWith("_minor") && /^\d+$/.test(String(v))) return (Number(v) / 100).toLocaleString("en-IN", { style: "currency", currency: "INR", minimumFractionDigits: Number(v) % 100 ? 2 : 0 });
  if (typeof v === "boolean") return v ? "Yes" : "No";
  if (typeof v === "string" || typeof v === "number") return String(v);
  return JSON.stringify(v);
}

/** Browser simulation: offers resolve to a fixed issuer, the code is 123456, a link containing "deferred" waits for one poll. */
export function simulatedCredentials(now = () => Date.now(), kept?: Storage): CredentialApi {
  const held: Credential[] = [];
  let pending: { id: string; kind: string } | null = null;
  let waiting = 0;
  let offered: { kind: string; deferred: boolean } | null = null;
  let asked: PresentationRequest | null = null;
  let n = 0;
  const make = (kind: string): Credential => ({
    id: `sim-${++n}`, kind, vct: `https://vc.difme.local/vct/${kind}`, issuer: "https://vc.difme.local",
    claims: kind === "BankAccountVC"
      ? [{ name: "account_ref", value: "XXXXXX4821" }, { name: "ifsc", value: "DIFM0000001" }, { name: "account_type", value: "savings" }, { name: "holder_name", value: "Priya S." }, { name: "kyc_path", value: "CAPPED_OTP_EKYC" }, { name: "balance_cap_minor", value: 10_000_000 }, { name: "kyc_upgrade_due", value: "2027-12-06" }]
      : [{ name: "folio_ref", value: "SIM-FOLIO-1" }, { name: "amc", value: "amc-sim" }],
    issuedAt: Math.floor(now() / 1000), expiresAt: Math.floor(now() / 1000) + 365 * 86400, status: { uri: "https://vc.difme.local/status/2", idx: n }, simulated: true,
  });
  // the demo app: what it holds is still there the next time, and it starts with a bank account
  const KEPT = "demo-credentials";
  const keep = () => kept?.setItem(KEPT, JSON.stringify({ held, pending, n }));
  if (kept) {
    try {
      const was = JSON.parse(kept.getItem(KEPT) ?? "") as { held: Credential[]; pending: typeof pending; n: number };
      held.push(...was.held);
      ({ pending, n } = was);
    } catch {
      held.length = n = 0;
      held.push(make("BankAccountVC"));
      keep();
    }
  }
  return {
    list: async () => ({ credentials: structuredClone(held), pending: pending ? 1 : 0 }),
    openRequest: async (link) => {
      asked = null;
      if (!link.startsWith("openid4vp://")) throw new Error("not an openid4vp:// request");
      // the simulated verifier asks for the Aadhaar identity claims, or bank-account details when the link says so
      const aadhaar = !/BankAccountVC/.test(decodeURIComponent(link));
      const kind = aadhaar ? "AadhaarVC" : "BankAccountVC";
      const claims = aadhaar ? ["ResidentName", "DateOfBirth", "Gender", "Address", "MaskedUID"] : ["account_ref", "ifsc"];
      const c = held.find((x) => x.kind === kind);
      asked = { verifier: "vc.difme.local", clientId: "decentralized_identifier:did:web:vc.difme.local", queries: [{ queryId: "q0", credentialId: c?.id ?? "sim-aadhaar", kind, claims, simulated: true }] };
      return structuredClone(asked);
    },
    answerRequest: async () => {
      if (!asked) throw new Error("no presentation request open");
      asked = null;
      return { redirect: "https://bank.difme.local/kyc/presented#response_code=simulated-response-code-0001", responseCode: "simulated-response-code-0001", simulated: true };
    },
    declineRequest: async () => {
      if (!asked) throw new Error("no presentation request open");
      asked = null;
      return { redirect: null, responseCode: null, simulated: true };
    },
    offer: async (link) => {
      if (!/^openid-credential-offer:\/\/\?credential_offer(_uri)?=/.test(link.trim())) throw new Error("not an openid-credential-offer:// link");
      const kind = /folio/i.test(link) ? "MutualFundFolioVC" : "BankAccountVC";
      offered = { kind, deferred: /deferred/i.test(link) };
      return { issuer: "https://vc.difme.local", configurationIds: [kind], names: [kindLabel(kind)], txCode: { inputMode: "numeric", length: 6, description: "The 6-digit code the bank sent you" } };
    },
    accept: async (txCode) => {
      if (!offered) throw new Error("no credential offer to accept");
      if (txCode !== "123456") throw new Error("token: HTTP 400 invalid_grant wrong transaction code");
      const o = offered;
      offered = null;
      if (o.deferred) {
        pending = { id: `tx-${++n}`, kind: o.kind };
        waiting = 1;
        keep();
        return [{ result: "Deferred", transactionId: pending.id, configurationId: o.kind }];
      }
      const c = make(o.kind);
      held.push(c);
      keep();
      return [{ result: "Issued", credential: structuredClone(c) }];
    },
    poll: async () => {
      if (!pending) return [];
      if (waiting-- > 0) return [{ result: "Deferred", transactionId: pending.id, configurationId: pending.kind }];
      const c = make(pending.kind);
      pending = null;
      held.push(c);
      keep();
      return [{ result: "Issued", credential: structuredClone(c) }];
    },
    remove: async (id) => {
      const i = held.findIndex((c) => c.id === id);
      if (i >= 0) held.splice(i, 1);
      keep();
      return i >= 0;
    },
  };
}

export const credentials: CredentialApi = isTauri() ? tauri : simulatedCredentials();

/** The customer's KYC standing, read from their BankAccountVC (ADR-035): the bank app shows it without a KYC API. */
export interface KycStanding {
  path: string;
  label: string;
  capped: boolean;
  balanceCap: number | null; // minor units
  upgradeDue: string | null; // ISO date
  simulated: boolean;
}

export function kycStanding(held: Credential[]): KycStanding | null {
  const vc = held.filter((c) => c.kind === "BankAccountVC").sort((a, b) => b.issuedAt - a.issuedAt)[0];
  if (!vc) return null;
  const claim = (n: string) => vc.claims.find((c) => c.name === n)?.value;
  const path = String(claim("kyc_path") ?? "");
  const cap = claim("balance_cap_minor");
  const due = claim("kyc_upgrade_due");
  return {
    path, label: claimValue(path, "kyc_path") || "KYC on record", capped: path === "CAPPED_OTP_EKYC",
    balanceCap: typeof cap === "number" ? cap : typeof cap === "string" && /^\d+$/.test(cap) ? Number(cap) : null,
    upgradeDue: typeof due === "string" ? due : null, simulated: vc.simulated,
  };
}
