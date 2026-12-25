// OfferMate's API (offermate-svc, /v1/offermate/) behind one interface, three ways to reach it:
//  - "shell": inside the Tauri app. offermate_call (src-tauri/src/lib.rs) forwards to the gateway with the customer's
//    token, which the shell holds and the page never sees; sign-in is PKCE in the system browser (offermate_sign_in).
//  - "web": the browser build. Same-origin fetch to /v1/offermate/ behind the edge's OIDC session cookie (HttpOnly,
//    set and checked at the gateway); sign-in is a redirect to the edge's login. Writes carry a custom header (CSRF).
//  - "sample": an in-memory stand-in (fake.ts) for development and tests; every screen it feeds says "sample".
// Every write carries an Idempotency-Key, so a retried tap never orders or pays twice.
import { live, liveOffers, startLive, trackedProducts } from "./live";
import { invoke, isTauri } from "@tauri-apps/api/core";
import {
  ApiError,
  type Address, type AddressIn, type Allowance, AllowanceRecord, type AllowanceDraft, type AllowanceIn, type ApprovalDraft, type Ask, type CardEnrolment, type CardRef,
  type Catalog, type CustomTable, type Evidence, type KycRequest, type Mandate, type MandateIn, type Notice, type Order, type Partner, type PartnerPurchase, type DeclineReason,
  type Bill, type BillApproval, type BillSort, type BillReturn, type Billers, type Cashback, type Profile, type Referral, type RuleCheck, type RuleOrder, type Run, type SurfaceProof,
} from "./model";

export type AuthKind = "shell" | "web" | "sample";

export interface Auth {
  kind: AuthKind;
  /** Whether there is a session now (no network call in the shell; a cheap probe on the web). */
  session(): Promise<boolean>;
  /** shell: system browser + PKCE; web: navigates to the edge's login; sample: phone + any 6 digits. */
  signIn(phone?: string, code?: string): Promise<void>;
  signOut(): Promise<void>;
}

/** Made-up details the demo app starts with. */
export interface DemoPerson {
  name: string;
  phone: string;
  code: string;
  upi: string;
  address: Omit<AddressIn, "name" | "phone">;
  /** The number to pay for, of each kind; the phone's own for a recharge. */
  accounts: Record<BillSort, string>;
  /** What is printed on the electricity, gas or water bill. */
  billMinor: number;
}

export interface OfferMateApi {
  /** The built-in demo only: what the card company's and the phone's own screens do elsewhere (demo.ts). */
  demo?: {
    /** The person the demo app is filled in for, so nobody has to type; every field can be changed. */
    me?: DemoPerson;
    /** Sample cards not added yet. */
    cards(): Omit<CardRef, "ref">[];
    addCard(last4: string): Promise<void>;
    /** The person approved on the page at this "sample:" address. */
    approve(url: string): Promise<void>;
    /** Forgets everything; the app starts over when it is loaded again. */
    reset(): void;
  };
  auth: Auth;
  me(): Promise<Profile>;
  updateMe(p: { name: string }): Promise<Profile>;
  catalog(): Promise<Catalog>;

  /** The store's page, for a shopper who buys there by themselves; tracked where the store pays OfferMate. */
  refer(what: { productId: string } | { url: string }): Promise<{ url: string; tracked: boolean }>;
  referrals(): Promise<Referral[]>;
  cashback(): Promise<Cashback>;
  /** Sends cashback to the shopper's own UPI ID. */
  withdraw(upiId: string, amountMinor: number): Promise<Cashback>;

  /** Household bills: agents pay them inside a monthly limit the shopper agrees to once, in their bank's app. */
  bills(): Promise<Billers>;
  addBill(billerId: string, account: string): Promise<Bill>;
  /** Asks the bank for the limit; the shopper answers on the page given back. */
  limitBill(id: string, monthlyMaxMinor: number): Promise<BillApproval>;
  /** The bank's answer, from the page it sent the shopper back to. */
  finishBill(answer: BillReturn): Promise<Bill>;
  payBill(id: string): Promise<Bill>;
  /** Ends the permission at the bank too. */
  removeBill(id: string): Promise<void>;

  /** The shopper's agent: understands the ask (front door), finds offers, checks own cards, proposes routes. */
  ask(a: Ask): Promise<Run>;
  /** Stops a request that is not bought yet; nothing is bought for it. */
  stop(id: string): Promise<Run>;
  run(id: string): Promise<Run>;
  runs(): Promise<Run[]>;
  /** The shopper picked a route: own card (agent PSP) or an exchange intent and its auction. */
  choose(runId: string, routeId: string): Promise<Run>;
  /** The agent prepares the purchase as a closed mandate for this address and card; the phone confirms its digest. */
  draftApproval(runId: string, addressId: string, cardRef: string): Promise<ApprovalDraft>;
  /**
   * The shopper approved the prepared purchase on the trusted surface. The service checks the closed mandate against
   * the allowance, places the card hold (B) and only then gives the address to the winning partner's agent.
   */
  approve(runId: string, proof: SurfaceProof): Promise<Order>;

  allowance(): Promise<Allowance | null>;
  draftAllowance(a: AllowanceIn): Promise<AllowanceDraft>;
  /** The device signed the draft (mandate JWS) and confirmed it on the trusted surface. */
  registerAllowance(mandateId: string, jws: string, proof: SurfaceProof): Promise<Allowance>;
  revokeAllowance(mandateId: string, proof: SurfaceProof): Promise<Allowance>;
  pauseAllowance(mandateId: string, proof: SurfaceProof): Promise<Allowance>;
  resumeAllowance(mandateId: string, proof: SurfaceProof): Promise<Allowance>;
  /** Every allowance the shopper signed, newest first, with its history. */
  allowances(): Promise<AllowanceRecord[]>;

  orders(): Promise<Order[]>;
  order(id: string): Promise<Order>;
  evidence(id: string): Promise<Evidence>;
  /** Development clusters only: the simulated store and carrier deliver and sign the proof of delivery. */
  simulateDelivery(id: string): Promise<Order>;
  /** A full (10000) or partial return inside the return window. */
  /** Asks for a return; the refund comes once the store confirms. */
  returnOrder(id: string, fractionBps: number): Promise<Order>;
  /** Cancels an open return: the shopper keeps it. */
  keepOrder(id: string): Promise<Order>;
  /** Development clusters and the demo: the simulated store confirms an open return. */
  simulateReturn(id: string): Promise<Order>;
  /** Sent back, but the store doesn't confirm: the money stays held until it does or OfferMate decides. */
  disputeReturn(id: string, carrier: string, trackingRef: string): Promise<Order>;

  addresses(): Promise<Address[]>;
  addAddress(a: AddressIn): Promise<Address>;
  removeAddress(id: string): Promise<void>;
  makeDefault(id: string): Promise<Address[]>;

  cards(): Promise<CardRef[]>;
  /** Starts enrolment at the agent PSP; the app opens its consent page (card entry and passkey happen there). */
  enrolCard(): Promise<CardEnrolment>;
  removeCard(ref: string): Promise<void>;

  partner(): Promise<Partner>;
  /** An OpenID4VP request for the KYC credential; the wallet answers it, then the service has the verified claims. */
  startKyc(): Promise<KycRequest>;
  kycResult(requestId: string): Promise<Partner>;
  /** Validates the partner's rules table (at the exchange) and shows what it decides for a sample order. */
  checkRules(table: CustomTable, order: RuleOrder): Promise<RuleCheck>;
  createMandate(m: MandateIn): Promise<Mandate>;
  setMandateStatus(id: number, status: Mandate["status"]): Promise<Mandate>;
  /** Orders the partner has to buy themselves, on their own phone. */
  purchases(): Promise<PartnerPurchase[]>;
  /** The answer has the shopper's address. */
  startPurchase(id: string): Promise<PartnerPurchase>;
  purchasePlaced(id: string, storeOrderId: string): Promise<PartnerPurchase[]>;
  declinePurchase(id: string, reason: DeclineReason): Promise<PartnerPurchase[]>;

  notices(): Promise<Notice[]>;
  readNotices(): Promise<void>;
}

export type Method = "GET" | "POST" | "PUT" | "DELETE";
export type Send = (method: Method, path: string, body: string | undefined, key: string | undefined) => Promise<{ status: number; body: string }>;

/** A UUID for the Idempotency-Key of one user action. */
export function newKey(): string {
  return crypto.randomUUID();
}

/** The service behind any transport (also what the contract test records). */
export function client(send: Send, auth: Auth): OfferMateApi {
  async function call<T>(method: Method, path: string, body?: unknown, key?: string): Promise<T> {
    const json = body === undefined ? undefined : JSON.stringify(body);
    const idem = method === "GET" ? undefined : key ?? newKey();
    let r: { status: number; body: string };
    try {
      r = await send(method, "/v1/offermate" + path, json, idem);
    } catch (e) {
      throw new ApiError(0, typeof e === "string" && e === "not signed in" ? "Please sign in again." : "We couldn't reach OfferMate. Check your connection and try again.");
    }
    const parsed = r.body ? safeJson(r.body) : undefined;
    if (r.status < 200 || r.status > 299) {
      const p = parsed as { error?: string; problems?: string[] } | undefined;
      throw new ApiError(r.status, p?.error ?? message(r.status), p?.problems ?? []);
    }
    return parsed as T;
  }
  const enc = encodeURIComponent;
  return {
    auth,
    me: () => call("GET", "/me"),
    updateMe: (p) => call("PUT", "/me", p),
    catalog: () => call("GET", "/catalog"),
    refer: (what) => call("POST", "/referrals", what),
    referrals: () => call("GET", "/referrals"),
    cashback: () => call("GET", "/cashback"),
    withdraw: (upiId, amountMinor) => call("POST", "/cashback/withdrawals", { upiId, amountMinor }),
    bills: () => call("GET", "/bills"),
    addBill: (billerId, account) => call("POST", "/bills", { billerId, account }),
    limitBill: (id, monthlyMaxMinor) => call("POST", `/bills/${enc(id)}/limit`, { monthlyMaxMinor }),
    finishBill: (answer) => call("POST", "/bills/return", answer),
    payBill: (id) => call("POST", `/bills/${enc(id)}/pay`),
    removeBill: (id) => call("DELETE", `/bills/${enc(id)}`),
    ask: (a) => call("POST", "/runs", a),
    stop: (id) => call("POST", `/runs/${enc(id)}/stop`, {}),
    run: (id) => call("GET", `/runs/${enc(id)}`),
    runs: () => call("GET", "/runs"),
    choose: (id, routeId) => call("POST", `/runs/${enc(id)}/choice`, { routeId }),
    draftApproval: (id, addressId, cardRef) => call("POST", `/runs/${enc(id)}/approval/draft`, { addressId, cardRef }),
    approve: (id, proof) => call("POST", `/runs/${enc(id)}/approval`, { proof }),
    allowance: async () => (await call<{ allowance: Allowance | null }>("GET", "/allowance")).allowance,
    draftAllowance: (a) => call("POST", "/allowance/drafts", a),
    registerAllowance: (mandateId, jws, proof) => call("POST", "/allowance", { mandateId, jws, proof }),
    revokeAllowance: (mandateId, proof) => call("POST", `/allowance/${enc(mandateId)}/revoke`, { proof }),
    pauseAllowance: (mandateId, proof) => call("POST", `/allowance/${enc(mandateId)}/pause`, { proof }),
    resumeAllowance: (mandateId, proof) => call("POST", `/allowance/${enc(mandateId)}/resume`, { proof }),
    allowances: async () => (await call<{ allowances: AllowanceRecord[] }>("GET", "/allowances")).allowances,
    orders: () => call("GET", "/orders"),
    order: (id) => call("GET", `/orders/${enc(id)}`),
    evidence: (id) => call("GET", `/orders/${enc(id)}/evidence`),
    simulateDelivery: (id) => call("POST", `/orders/${enc(id)}/sim/delivery`),
    keepOrder: (id) => call("DELETE", `/orders/${enc(id)}/returns`),
    disputeReturn: (id, carrier, trackingRef) => call("POST", `/orders/${enc(id)}/returns/dispute`, { carrier, trackingRef }),
    simulateReturn: (id) => call("POST", `/orders/${enc(id)}/sim/return`),
    returnOrder: (id, fractionBps) => call("POST", `/orders/${enc(id)}/returns`, { fractionBps }),
    addresses: () => call("GET", "/addresses"),
    addAddress: (a) => call("POST", "/addresses", a),
    removeAddress: (id) => call("DELETE", `/addresses/${enc(id)}`),
    makeDefault: (id) => call("POST", `/addresses/${enc(id)}/default`),
    cards: () => call("GET", "/cards"),
    enrolCard: () => call("POST", "/cards/enrolments"),
    removeCard: (ref) => call("DELETE", `/cards/${enc(ref)}`),
    partner: () => call("GET", "/partner"),
    startKyc: () => call("POST", "/partner/kyc"),
    kycResult: (id) => call("GET", `/partner/kyc/${enc(id)}`),
    checkRules: (table, order) => call("POST", "/partner/rules/check", { table, order }),
    createMandate: (m) => call("POST", "/partner/mandates", m),
    setMandateStatus: (id, status) => call("POST", `/partner/mandates/${id}/status`, { status }),
    purchases: () => call("GET", "/partner/purchases"),
    startPurchase: (id) => call("POST", `/partner/purchases/${enc(id)}/start`),
    purchasePlaced: (id, storeOrderId) => call("POST", `/partner/purchases/${enc(id)}/placed`, { storeOrderId }),
    declinePurchase: (id, reason) => call("POST", `/partner/purchases/${enc(id)}/decline`, { reason }),
    notices: () => call("GET", "/notices"),
    readNotices: () => call("POST", "/notices/read"),
  };
}

function safeJson(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return undefined;
  }
}

function message(status: number): string {
  if (status === 401) return "Please sign in again.";
  if (status === 403) return "That isn't allowed for your account.";
  if (status === 404) return "We couldn't find that.";
  if (status === 409) return "That changed in the meantime. Please refresh.";
  if (status === 429) return "Too many tries. Please wait a moment.";
  return "Something went wrong on our side. Please try again.";
}

/** Inside the Tauri app: the shell holds the token and forwards to the gateway. */
export function shellApi(): OfferMateApi {
  const send: Send = (method, path, body, key) =>
    invoke<{ status: number; body: string }>("offermate_call", { method, path, body: body ?? null, idempotencyKey: key ?? null });
  const auth: Auth = {
    kind: "shell",
    session: () => invoke<boolean>("offermate_session"),
    signIn: async () => { await invoke("offermate_sign_in"); },
    signOut: async () => { await invoke("offermate_logout"); },
  };
  return client(send, auth);
}

/** The browser build (offermate.difme.local): the API on the page's own origin, and the session is the edge's OIDC
 *  cookies (HttpOnly; no script sees a token). Writes carry X-OfferMate and an Idempotency-Key: custom headers a
 *  cross-site page cannot send without a CORS preflight the edge never answers (CSRF, with SameSite). */
export function webApi(base = ""): OfferMateApi {
  const send: Send = async (method, path, body, key) => {
    const headers: Record<string, string> = { Accept: "application/json" };
    if (body !== undefined) headers["Content-Type"] = "application/json";
    if (method !== "GET") headers["X-OfferMate"] = "1";
    if (key) headers["Idempotency-Key"] = key;
    const r = await fetch(base + path, { method, headers, body, credentials: "same-origin", redirect: "manual", signal: AbortSignal.timeout(15_000) });
    // the edge answers an expired session with a redirect to its login; treat it as signed out
    if (r.type === "opaqueredirect") return { status: 401, body: "" };
    return { status: r.status, body: await r.text() };
  };
  const auth: Auth = {
    kind: "web",
    session: async () => (await send("GET", "/v1/offermate/me", undefined, undefined).catch(() => ({ status: 0, body: "" }))).status === 200,
    // the edge starts the code flow on any request without a session and comes back to the same page
    signIn: async () => { window.location.assign(window.location.pathname); },
    signOut: async () => { window.location.assign("/logout"); },
  };
  return client(send, auth);
}

/** Chooses the transport: VITE_OFFERMATE "demo" is the sample service everywhere; else the shell in Tauri, "web", or the sample. */
export async function defaultApi(): Promise<OfferMateApi> {
  if (isTauri() && import.meta.env.VITE_OFFERMATE !== "demo") return shellApi();
  if (import.meta.env.VITE_OFFERMATE === "web") return webApi();
  const { SAMPLE_PERSON, sampleApi } = await import("./fake");
  await startLive();
  return sampleApi({ storage: window.localStorage, me: SAMPLE_PERSON, choiceMs: 15_000, interactive: true, live: { products: trackedProducts, offers: liveOffers, emi: () => live.emi } });
}
