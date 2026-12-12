// OfferMate's API (offermate-svc, /v1/offermate/) behind one interface, three ways to reach it:
//  - "shell": inside the Tauri app. offermate_call (src-tauri/src/lib.rs) forwards to the gateway with the customer's
//    token, which the shell holds and the page never sees; sign-in is PKCE in the system browser (offermate_sign_in).
//  - "web": the browser build. Same-origin fetch to /api/v1/offermate/ behind the edge's OIDC session cookie (HttpOnly,
//    set and checked at the gateway); sign-in is a redirect to the edge's login. Writes carry a custom header (CSRF).
//  - "sample": an in-memory stand-in (fake.ts) for development and tests; every screen it feeds says "sample".
// Every write carries an Idempotency-Key, so a retried tap never orders or pays twice.
import { invoke, isTauri } from "@tauri-apps/api/core";
import {
  ApiError,
  type Address, type AddressIn, type Catalog, type Claim, type EarnRules, type EarnSummary, type Earnings, type LinkedProduct,
  type ManualRequest, type Notice, type Order, type PayMethod, type Profile, type ProofCheck, type ProofIn, type Quote, type Card,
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

export interface OfferMateApi {
  auth: Auth;
  me(): Promise<Profile>;
  updateMe(p: { name?: string; shopper?: boolean; earner?: boolean }): Promise<Profile>;
  setPayout(upiId: string): Promise<Profile>;
  setPan(pan: string): Promise<Profile>;
  catalog(): Promise<Catalog>;
  quote(input: { productId: string; offerId: string } | { linked: LinkedProduct; offerId: string }): Promise<Quote>;
  addresses(): Promise<Address[]>;
  addAddress(a: AddressIn): Promise<Address>;
  removeAddress(id: string): Promise<void>;
  makeDefault(id: string): Promise<Address[]>;
  placeOrder(quoteId: string, addressId: string, pay: PayMethod, upiId?: string): Promise<Order>;
  /** The shopper approved the payment on this device's trusted surface; the service then collects it. */
  approvePayment(orderId: string): Promise<Order>;
  orders(): Promise<Order[]>;
  order(id: string): Promise<Order>;
  confirmDelivery(id: string): Promise<Order>;
  cancel(id: string): Promise<Order>;
  reportProblem(id: string, reason: string, text: string): Promise<Order>;
  earn(): Promise<EarnSummary>;
  /** Card on file: the payment partner's secure form takes the number; here only what the form returned. */
  addCard(c: Omit<Card, "id" | "usedMinor">): Promise<EarnSummary>;
  removeCard(id: string): Promise<EarnSummary>;
  setRules(r: EarnRules): Promise<EarnSummary>;
  requests(): Promise<ManualRequest[]>;
  claim(requestId: string): Promise<Claim>;
  claims(): Promise<Claim[]>;
  releaseClaim(claimId: string): Promise<void>;
  submitProof(claimId: string, p: ProofIn): Promise<ProofCheck>;
  earnings(): Promise<Earnings>;
  notices(): Promise<Notice[]>;
  readNotices(): Promise<void>;
}

type Method = "GET" | "POST" | "PUT" | "DELETE";
type Send = (method: Method, path: string, body: string | undefined, key: string | undefined) => Promise<{ status: number; body: string }>;

/** A UUID for the Idempotency-Key of one user action. */
export function newKey(): string {
  return crypto.randomUUID();
}

function client(send: Send, auth: Auth): OfferMateApi {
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
    setPayout: (upiId) => call("PUT", "/me/payout", { upiId }),
    setPan: (pan) => call("PUT", "/me/pan", { pan }),
    catalog: () => call("GET", "/catalog"),
    quote: (input) => call("POST", "/quotes", input),
    addresses: () => call("GET", "/addresses"),
    addAddress: (a) => call("POST", "/addresses", a),
    removeAddress: (id) => call("DELETE", `/addresses/${enc(id)}`),
    makeDefault: (id) => call("POST", `/addresses/${enc(id)}/default`),
    placeOrder: (quoteId, addressId, pay, upiId) => call("POST", "/orders", { quoteId, addressId, pay, upiId }),
    approvePayment: (id) => call("POST", `/orders/${enc(id)}/approve`),
    orders: () => call("GET", "/orders"),
    order: (id) => call("GET", `/orders/${enc(id)}`),
    confirmDelivery: (id) => call("POST", `/orders/${enc(id)}/delivered`),
    cancel: (id) => call("POST", `/orders/${enc(id)}/cancel`),
    reportProblem: (id, reason, text) => call("POST", `/orders/${enc(id)}/problems`, { reason, text }),
    earn: () => call("GET", "/earn"),
    addCard: (c) => call("POST", "/earn/cards", c),
    removeCard: (id) => call("DELETE", `/earn/cards/${enc(id)}`),
    setRules: (r) => call("PUT", "/earn/rules", r),
    requests: () => call("GET", "/earn/requests"),
    claim: (id) => call("POST", `/earn/requests/${enc(id)}/claim`),
    claims: () => call("GET", "/earn/claims"),
    releaseClaim: (id) => call("POST", `/earn/claims/${enc(id)}/release`),
    submitProof: (id, p) => call("POST", `/earn/claims/${enc(id)}/proof`, p),
    earnings: () => call("GET", "/earn/earnings"),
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

/** The browser build: same origin, session cookie set by the edge; writes carry X-OfferMate (CSRF, with SameSite). */
export function webApi(base = "/api"): OfferMateApi {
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
    signIn: async () => { window.location.assign("/login?return=" + encodeURIComponent(window.location.pathname)); },
    signOut: async () => { window.location.assign("/logout"); },
  };
  return client(send, auth);
}

/** Chooses the transport: the shell when running in Tauri, otherwise VITE_OFFERMATE ("web", default "sample"). */
export async function defaultApi(): Promise<OfferMateApi> {
  if (isTauri()) return shellApi();
  if (import.meta.env.VITE_OFFERMATE === "web") return webApi();
  const { sampleApi } = await import("./fake");
  return sampleApi();
}
