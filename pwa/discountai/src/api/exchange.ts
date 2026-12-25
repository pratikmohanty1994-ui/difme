// Typed client for the DIFME exchange API (api/openapi/difme.openapi.yaml, /v1/exchange). Same-origin: the PWA's web
// server proxies /api/ to exchange-svc, so no CORS and no API host baked into the bundle. Money is in minor units
// (paise) on the wire; the screens use rupees. Embedded in the DIFME wallet (edge/app, Tauri) there is no web server: the
// wallet's `exchange_call` command forwards the same requests to its configured gateway over IPC (ADR-020).

const BASE = '/api/v1/exchange';
const PACK = 'fr01-buy';

export class ExchangeError extends Error {
  constructor(readonly status: number, message: string, readonly body?: unknown) { super(message); }
}

type Method = 'GET' | 'POST' | 'PUT';
interface Reply { status: number; body: string }
type Invoke = (cmd: string, args: Record<string, unknown>) => Promise<Reply>;

/** Tauri's IPC entry point when this bundle runs inside the wallet app; undefined in a browser. */
function tauriInvoke(): Invoke | undefined {
  const t = (globalThis as { __TAURI_INTERNALS__?: { invoke?: Invoke } }).__TAURI_INTERNALS__;
  return t?.invoke;
}

async function send(method: Method, path: string, body: unknown, timeoutMs: number): Promise<Reply> {
  const json = body === undefined ? undefined : JSON.stringify(body);
  const ipc = tauriInvoke();
  if (ipc) return ipc('exchange_call', { method, path: '/v1/exchange' + path, body: json ?? null });
  const r = await fetch(BASE + path, {
    method,
    headers: json === undefined ? { Accept: 'application/json' } : { 'Content-Type': 'application/json', Accept: 'application/json' },
    body: json,
    signal: AbortSignal.timeout(timeoutMs),
  });
  return { status: r.status, body: await r.text() };
}

async function call<T>(method: Method, path: string, body?: unknown, timeoutMs = 8000): Promise<T> {
  let r: Reply;
  try {
    r = await send(method, path, body, timeoutMs);
  } catch {
    throw new ExchangeError(0, 'The exchange is unreachable.');
  }
  const text = r.body;
  const json = text ? (() => { try { return JSON.parse(text); } catch { return undefined; } })() : undefined;
  if (r.status < 200 || r.status > 299) {
    const findings = (json as { findings?: { code: string }[] } | undefined)?.findings;
    const msg = (json as { error?: string } | undefined)?.error ?? (findings?.length ? findings.map((f) => f.code).join(', ') : `HTTP ${r.status}`);
    throw new ExchangeError(r.status, msg, json);
  }
  return json as T;
}

export interface Finding { code: string; action?: string; message?: string }
export interface IntentOpened { auctionId: number; maxYieldMinor: number; findings: Finding[]; standingBids?: number }
export interface SplitMinor { a: number; b: number; yield: number; fee: number; buyerSaves: number }
export interface Award { winner: { nodeRef: number; askMinor: number; score: number }; split: SplitMinor; collateralMinor: number; tier?: string }
export interface AuctionResult { auctionId: number; pack: string; ranked: number; top: { nodeRef: number; askMinor: number; score: number }[]; award: Award | null }
export interface Execution { auctionId: number; fulfilled: boolean; boughtBy: number; slashedMinor: number; attempts: { partnerId: number; responseCode: string }[]; escrow?: Hold }
export interface EvidenceArtifact { seq: number; type: string; signal: string; payload: Record<string, unknown>; prevHash: string; hash: string; postSeal: boolean }
export interface EvidenceView {
  chain: string; sealed: boolean; artifacts?: EvidenceArtifact[];
  verdict: { hashes: boolean; links: boolean; seal: boolean; witnesses: boolean; notes: string[] };
}
export interface Hold { holdId: string; heldMinor: number; releasedMinor: number; state: string }
export interface Fulfilment { auctionId: number; verified: boolean; problems: string[]; escrow: Hold; yieldReleaseAtMs: number }
export interface ReturnResult {
  auctionId: number; fractionBps: number; buyerRefundMinor: number; merchantRefundMinor: number; partnerClawbackMinor: number;
  yieldVoidedMinor: number; feeReversedMinor: number; escrow: Hold;
}
export interface MandateIn {
  partnerRef: string; limitMinor: number; maxPerOrderMinor: number; minYieldPct: number; depositMinor: number;
  budgetTotalMinor: number; merchantCount: number; goodsCount: number; validityDays: number; cardJurisdiction: string;
  /** The partner's own rules (same shape as sim/dmn-compile CustomTable); the exchange validates, compiles and runs them. */
  customRules?: import('../sim/dmn-compile').CustomTable;
}
export interface CatalogAttribute { key: string; type: 'number' | 'string' | 'boolean'; label?: string | null; example?: string | null }
export interface AttributeCatalog { pack: string; builtIn: { key: string; type: string }[]; attributes: CatalogAttribute[] }
export interface ExchangeSettings {
  priceWeight: number; reputationWeight: number; latencyWeight: number; windowMs: number; latencyMaxMs: number; backups: number;
  minRiskScore: number; slashIso51Bps: number; slashOtherBps: number; mandateDepositBps: number; returnWindowDays: number;
}
export interface SettingsView {
  pack: string; settings: ExchangeSettings; defaults: ExchangeSettings; version: number;
  log: { atMs: number; by: string; field: string; from: string; to: string; version: number }[];
}
export interface OrderRow {
  auctionId: number; pack: string; closedAtMs: number; state: string; ranked: number; merchant?: string;
  winnerNode?: number; mandateId?: number; tier?: string; aMinor?: number; yieldMinor?: number; feeMinor?: number; bMinor?: number;
  boughtBy?: number; failovers?: number; slashedMinor?: number; yieldReleaseAtMs?: number; refundedMinor?: number;
  escrow?: { state: string; heldMinor: number; releasedMinor: number; refundedMinor: number };
  /** A return that waits for the store, or, once the buyer disputes it, for the operator's decision. */
  return?: { fractionBps: number; state: string; dispute: { carrier: string; trackingRef: string; openedAtMs: number } | null };
}
export interface OrdersView {
  orders: OrderRow[];
  totals: { orders: number; byState: Record<string, number>; boughtMinor: number; buyersSavedMinor: number; feesMinor: number; partnerYieldMinor: number; refundedMinor: number };
}
export interface PartnerRow {
  nodeRef: number; partnerRef: string; tier: string; verifiedDeliveries: number; reputation: number | null;
  mandates: number; activeMandates: number; awards: number; yieldEarnedMinor: number; budgetLeftMinor: number; depositMinor: number;
}
/** W3C Payment Request ContactAddress fields, as OME's PartnerAgentPort.ShipTo takes them. */
export interface ShipTo { recipient: string; addressLine: string[]; city: string; region?: string; postalCode: string; country: string; phone?: string }

/** "Plot 42, Gachibowli, Hyderabad 500032" -> a ShipTo (last part: city and PIN code). */
export function shipToFrom(address: string, recipient: string, region?: string): ShipTo {
  const parts = address.split(',').map((x) => x.trim()).filter(Boolean);
  const last = parts.pop() ?? '';
  const postalCode = (last.match(/\d{6}/) ?? [''])[0];
  return { recipient, addressLine: parts.length ? parts : [last], city: last.replace(/\s*\d{6}$/, '') || last, region, postalCode, country: 'IN' };
}

export interface OrderInfo { merchant?: string; category?: string; brand?: string; mcc?: string; quantity?: number; city?: string; pincode?: string }
export interface CustomCheck { ok: boolean; problems?: string[]; outcome?: { action: 'APPROVE' | 'REJECT' | 'FLAG'; message: string; rule: number } }
export interface MandateRegistered { mandateId: number; depositRequiredMinor: number; findings: Finding[] }
export interface MandateState {
  mandateId: number; partnerRef: string; nodeRef: number; standing: boolean; budgetTotalMinor: number; budgetLeftMinor: number;
  awards: number; yieldEarnedMinor: number; minYieldPct: number; ageDays: number; validityDays: number; tier: string;
  status: 'ACTIVE' | 'PAUSED' | 'REVOKED';
  /** Net yield per IST day (yyyy-MM-dd → paise), last 30 days. */
  yieldByDay?: Record<string, number>;
}

/** A payment that hasn't finished is answered 503: the same call finds it, so it is asked again, for two minutes. */
export async function untilFinished<T>(ask: () => Promise<T>, pauseMs = 5_000, patienceMs = 120_000): Promise<T> {
  const end = Date.now() + patienceMs;
  for (;;) {
    try {
      return await ask();
    } catch (e) {
      if (!(e instanceof ExchangeError) || e.status !== 503 || Date.now() + pauseMs > end) throw e;
      await new Promise((r) => setTimeout(r, pauseMs));
    }
  }
}

export const exchange = {
  openIntent: (i: { riskScore: number; offerSanctioned: boolean; listMinor: number; discountBps: number; feeMinor: number; maxPriceMinor: number; order?: OrderInfo; attributes?: Record<string, string | number | boolean> }) =>
    call<IntentOpened>('POST', `/${PACK}/intents`, i),
  auction: (id: number) => call<AuctionResult>('GET', `/auctions/${id}`),
  /** shipTo: the shopper's delivery address; OME passes it only to the buying partner's agent that buys (ADR-030 6b). */
  execute: (id: number, merchantId: string, shipTo?: ShipTo) => untilFinished(() => call<Execution>('POST', `/auctions/${id}/execute`, shipTo ? { merchantId, shipTo } : { merchantId })),
  evidence: (id: number) => call<EvidenceView>('GET', `/auctions/${id}/evidence`),
  /** Dev clusters: the simulated merchant and carrier deliver and submit their signed proof of delivery. */
  simDelivery: (id: number) => call<Fulfilment>('POST', `/auctions/${id}/sim/delivery`),
  /** FR-01 return inside the return window: full (10000) or partial (fractionBps of the order). The refund waits for the
   * store's signed credit note; on development clusters the simulated store signs it straight away. */
  returnOrder: async (id: number, fractionBps = 10_000) => {
    await call<unknown>('POST', `/auctions/${id}/returns`, { fractionBps });
    return call<ReturnResult>('POST', `/auctions/${id}/sim/return`);
  },
  registerMandate: (m: MandateIn) => call<MandateRegistered>('POST', `/${PACK}/mandates`, m),
  /** Validates a custom rules table and runs it on a sample order (the factory's preview). */
  checkCustomRules: (table: import('../sim/dmn-compile').CustomTable, order: Record<string, unknown>) =>
    call<CustomCheck>('POST', '/custom-rules/check', { table, order }),
  mandate: (id: number) => call<MandateState>('GET', `/${PACK}/mandates/${id}`),
  /** Pause (no new bids), resume, or revoke (final). */
  setMandateStatus: (id: number, status: MandateState['status']) => call<MandateState>('POST', `/${PACK}/mandates/${id}/status`, { status }),
  /** What the exchange knows about a buying partner's node: tier, tracked reputation, verified deliveries. */
  partner: (nodeRef: number) => call<{ nodeRef: number; reputation: number | null; tracked: boolean; verifiedDeliveries: number; tier: string }>('GET', `/${PACK}/partners/${nodeRef}`),
  /** The vertical's attribute catalog for custom rules: built-ins plus the operator's uploaded master list. */
  attributes: () => call<AttributeCatalog>('GET', `/${PACK}/attributes`),
  /** Replaces the master list (the operator's upload). 422/409 carry `problems`. */
  replaceAttributes: (attributes: { key: string; type: string; label?: string; example?: string }[]) =>
    call<AttributeCatalog>('PUT', `/${PACK}/attributes`, { attributes }),
  /** Operator: orders newest first, with totals; optional state filter. */
  orders: (state?: string, limit = 200) => call<OrdersView>('GET', `/orders?limit=${limit}${state ? `&state=${encodeURIComponent(state)}` : ''}`),
  /** Operator: decides a disputed return; final. The buyer sees the reason. */
  decideReturn: (id: number, refund: boolean, by: string, reason: string) =>
    call<unknown>('POST', `/auctions/${id}/returns/decision`, { refund, by, reason }),
  /** Operator: buying partners the exchange knows through their mandates. */
  partnerList: () => call<{ pack: string; partners: PartnerRow[] }>('GET', `/${PACK}/partners`),
  /** Operator: the settings the exchange applies (with defaults and change log). */
  settings: () => call<SettingsView>('GET', `/${PACK}/settings`),
  updateSettings: (settings: ExchangeSettings, by?: string) => call<SettingsView>('PUT', `/${PACK}/settings`, { settings, by }),
  /** Cheap reachability probe (the public verification keys). */
  ping: () => call<Record<string, string>>('GET', '/keys', undefined, 3000).then(() => true, () => false),
};

/** Polls the auction until it has a result (award or none ranked); the batch window is 50 ms, so this is quick. */
export async function awaitResult(id: number, timeoutMs = 10_000): Promise<AuctionResult> {
  const end = Date.now() + timeoutMs;
  for (;;) {
    try {
      const r = await exchange.auction(id);
      if (r.award || (r.ranked !== undefined && r.ranked !== null && r.top !== undefined)) return r;
    } catch (e) {
      if (!(e instanceof ExchangeError) || (e.status !== 404 && e.status !== 409)) throw e; // still open
    }
    if (Date.now() > end) throw new ExchangeError(408, 'The auction did not close in time.');
    await new Promise((r) => setTimeout(r, 60));
  }
}

/** Role builds (shopbot / investor / exchange) run against the live exchange; the full web build keeps the demo simulation. */
export const LIVE = import.meta.env.VITE_APP !== 'web';
