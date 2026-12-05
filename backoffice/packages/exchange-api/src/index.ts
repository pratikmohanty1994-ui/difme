// Read-only client for exchange-svc's operator APIs (services/core/exchange-svc ExchangeResource, /v1/exchange), shared
// by the back-office Exchange OME and Audit remotes. The gateway maps ops.difme.local/api/exchange → /v1/exchange, GET
// only (deploy/platform/ingress-system/gateway-config/routes.yaml). There is deliberately no bid call: bids reach the
// engine over Aeron (resting bids) or FIX only (ADR-032), never REST. Money is in minor units on the wire.
import { api, session } from "@difme/auth";

export const BASE = "/api/exchange";

/** Vertical packs the exchange runs. FR-01 is live; FR-02…FR-09 are declared packs only (ADR-020), so not listed. */
export const PACKS = ["fr01-buy"] as const;

export interface Ranked { nodeRef: number; askMinor: number; score: number }
export interface CommerceSplit { a: number; b: number; yield: number; fee: number; buyerSaves: number }
export interface Award { winner: Ranked; split: CommerceSplit; collateralMinor: number; tier?: string; mandateId?: number | null }
/** GET /auctions/{id}: the result once closed, or { status: "OPEN" } while the window runs. */
export interface AuctionResult { auctionId: number; pack: string; ranked: number; top: Ranked[]; award: Award | null; closedAtMs: number }
export type AuctionView = AuctionResult | { auctionId: number; status: "OPEN" };
export const isOpen = (a: AuctionView): a is { auctionId: number; status: "OPEN" } => (a as { status?: string }).status === "OPEN";

export interface EvidenceArtifact { seq: number; type: string; signal: string; payload: Record<string, unknown>; prevHash: string; hash: string; postSeal: boolean }
export interface EvidenceView {
  chain: string; sealed: boolean; artifacts?: EvidenceArtifact[];
  verdict: { hashes: boolean; links: boolean; seal: boolean; witnesses: boolean; notes: string[] };
}

export interface OrderRow {
  auctionId: number; pack: string; closedAtMs: number; state: string; ranked: number; merchant?: string;
  winnerNode?: number; mandateId?: number; tier?: string; aMinor?: number; yieldMinor?: number; feeMinor?: number; bMinor?: number;
  boughtBy?: number; failovers?: number; slashedMinor?: number; yieldReleaseAtMs?: number; refundedMinor?: number;
  escrow?: { state: string; heldMinor: number; releasedMinor: number; refundedMinor: number };
}
export interface OrderTotals { orders: number; byState: Record<string, number>; boughtMinor: number; buyersSavedMinor: number; feesMinor: number; partnerYieldMinor: number; refundedMinor: number }
export interface OrdersView { orders: OrderRow[]; totals: OrderTotals }

export interface PartnerRow {
  nodeRef: number; partnerRef: string; tier: string; verifiedDeliveries: number; reputation: number | null;
  mandates: number; activeMandates: number; awards: number; yieldEarnedMinor: number; budgetLeftMinor: number; depositMinor: number;
}
export interface PartnerState { pack: string; nodeRef: number; reputation: number | null; tracked: boolean; verifiedDeliveries: number; tier: string }

export interface MandateState {
  mandateId: number; partnerRef: string; nodeRef: number; standing: boolean; status: "ACTIVE" | "PAUSED" | "REVOKED";
  budgetTotalMinor: number; budgetLeftMinor: number; awards: number; yieldEarnedMinor: number; minYieldPct: number;
  ageDays: number; validityDays: number; tier: string; yieldByDay?: Record<string, number>;
}

export interface ExchangeSettings {
  priceWeight: number; reputationWeight: number; latencyWeight: number; windowMs: number; latencyMaxMs: number; backups: number;
  minRiskScore: number; slashIso51Bps: number; slashOtherBps: number; mandateDepositBps: number; returnWindowDays: number;
}
export interface SettingsView {
  pack: string; settings: ExchangeSettings; defaults: ExchangeSettings; version: number;
  log: { atMs: number; by: string; field: string; from: string; to: string; version: number }[];
}

const q = (o: Record<string, string | number | undefined>) => {
  const p = new URLSearchParams();
  for (const [k, v] of Object.entries(o)) if (v !== undefined && v !== "") p.set(k, String(v));
  const s = p.toString();
  return s ? `?${s}` : "";
};

const enc = encodeURIComponent;

/** Every call is a GET: the back-office never writes to the exchange through these remotes. */
export const exchange = {
  orders: (o: { pack?: string; state?: string; limit?: number } = {}) => api<OrdersView>(`${BASE}/orders${q(o)}`),
  auction: (id: number) => api<AuctionView>(`${BASE}/auctions/${id}`),
  evidence: (id: number) => api<EvidenceView>(`${BASE}/auctions/${id}/evidence`),
  partners: (pack: string) => api<{ pack: string; partners: PartnerRow[] }>(`${BASE}/${enc(pack)}/partners`),
  partner: (pack: string, nodeRef: number) => api<PartnerState>(`${BASE}/${enc(pack)}/partners/${nodeRef}`),
  mandate: (pack: string, id: number) => api<MandateState>(`${BASE}/${enc(pack)}/mandates/${id}`),
  settings: (pack: string) => api<SettingsView>(`${BASE}/${enc(pack)}/settings`),
  /** Public keys for the evidence seals and signed reports: name → X.509 SubjectPublicKeyInfo, base64. */
  keys: () => api<Record<string, string>>(`${BASE}/keys`),
  /** The signed orders report (JSON form) as the raw text, so its digest can be checked over the exact bytes served. */
  ordersReportJson: async (o: { from: string; to: string; pack?: string }) => {
    const token = session.getState().user?.access_token;
    const res = await fetch(`${BASE}/reports/orders${q({ ...o, format: "json" })}`, {
      headers: { Accept: "application/json", ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    });
    const text = await res.text();
    if (!res.ok) throw Object.assign(new Error(`${res.status} ${BASE}/reports/orders`), { status: res.status, body: text });
    return { text, sha256Header: res.headers.get("X-Report-SHA256") };
  },
};

/** A positive whole number from user input (auction, mandate and node ids are longs/ints), else null. */
export function parseId(s: string): number | null {
  const t = s.trim();
  if (!/^[0-9]{1,15}$/.test(t)) return null;
  const n = Number(t);
  return n > 0 ? n : null;
}

export const formatMinor = (minor: number | undefined | null, currency = "INR") =>
  minor === undefined || minor === null ? "—" : new Intl.NumberFormat("en-IN", { style: "currency", currency }).format(minor / 100);

export const formatTime = (ms: number | undefined | null) => (ms ? new Date(ms).toISOString().replace("T", " ").slice(0, 19) + "Z" : "—");
