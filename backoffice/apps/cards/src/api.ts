// Card operations against card-issuer (services/card-issuer/internal/issuer/http.go), ADR-024. The gateway exposes only
// these card-issuer paths to the back-office (routes.yaml, back-office-cards; writes need the card-ops / ops groups):
// card detail, undelivered cards, open-to-buy, status, card and agent controls, issuer scripts, statements, reissue (answered with the masked card). PINs, dCVV2, perso and authorisations
// are never reachable from here. Cards are looked up by card id only, never by PAN; the PAN is shown masked.
import { api } from "@difme/auth";

export const BASE = "/v1/cards";

export interface AgentControls { off: boolean; attendedOnly: boolean; perTxnMinor?: number; dailyMinor?: number; merchants?: string[] }
export const CHANNELS = { pos: "At a terminal", contactless: "Contactless", online: "Online", atm: "Cash machine" } as const;
export type Channel = keyof typeof CHANNELS;
export interface CardControls {
  perTxnMinor?: number; dailyMinor?: number; channels?: Partial<Record<Channel, { off?: boolean; perTxnMinor?: number }>>; blockedMccs?: string[];
}
export interface ScriptOutcome { id: string; command: string; result: "PERFORMED" | "FAILED" | "NOT_PERFORMED"; at: string }
/** Where a card is between the issuer and its holder, by the card bureau's word. */
export interface Delivery { order: string; state: "ORDERED" | "MADE" | "POSTED" | "RETURNED" | "REJECTED"; reason?: string; at: string }
export interface Undelivered { id: string; maskedPan: string; holder: string; delivery: Delivery }
export const DELIVERY: Record<Delivery["state"], string> = {
  ORDERED: "With the bureau", MADE: "Made, not posted yet", POSTED: "Posted", RETURNED: "Came back undelivered", REJECTED: "The bureau could not make it",
};
export interface CardView {
  id: string; maskedPan: string; expiry: string; product: string; account: number; limitMinor?: number; status: string; holder: string;
  channels?: string[]; agentControls?: AgentControls; controls?: CardControls; createdAt: string; replacedBy?: string; replaces?: string; bureauDue?: boolean; delivery?: Delivery; activationDue?: string; virtual?: boolean; prevExpiry?: string; lastAtc?: number;
  pendingScripts?: string[]; sentScripts?: Record<string, string>; scriptLog?: ScriptOutcome[];
}

export const SCRIPTS = ["APPLICATION_BLOCK", "APPLICATION_UNBLOCK", "PIN_UNBLOCK", "PUT_DATA"] as const;
export const PUT_DATA_TAGS: Record<string, string> = {
  "9F14": "Lower consecutive offline limit (1 byte)", "9F23": "Upper consecutive offline limit (1 byte)",
  "9F58": "Lower consecutive offline limit, M/Chip (1 byte)", "9F59": "Upper consecutive offline limit, M/Chip (1 byte)",
  "9F54": "Cumulative total transaction amount limit (6 bytes)", "9F5C": "Cumulative total transaction amount upper limit (6 bytes)",
};

export const REASONS = {
  REPLACEMENT: { label: "Damaged", note: "The old card works until the new one is first used, or for 45 days." },
  LOST_STOLEN: { label: "Lost or stolen", note: "Blocks this card at once and for good. The new card has a new number and needs a new PIN." },
  RENEWAL: { label: "Expires soon", note: "Cards are renewed by themselves 45 days before they expire. The old card keeps working until the new one is used." },
} as const;
export type Reason = keyof typeof REASONS;
export interface Reissued { card: CardView; samePan: boolean; pinRequired: boolean }

/** A card id from user input; a PAN-like value (12+ digits) is refused so PANs never travel in URLs or logs. */
export function parseCardId(s: string): string | null {
  const t = s.trim();
  if (!/^[A-Za-z0-9_-]{3,64}$/.test(t) || /^[0-9]{12,}$/.test(t)) return null;
  return t;
}

const id = encodeURIComponent;
const json = (method: string, body: unknown): RequestInit => ({ method, body: JSON.stringify(body) });

export const cards = {
  get: (c: string) => api<CardView>(`${BASE}/${id(c)}`),
  undelivered: () => api<{ cards: Undelivered[] }>(`${BASE}/undelivered`),
  openToBuy: (c: string) => api<{ openToBuyMinor: number }>(`${BASE}/${id(c)}/open-to-buy`),
  setStatus: (c: string, status: "ACTIVE" | "BLOCKED") => api<CardView>(`${BASE}/${id(c)}/status`, json("PUT", { status })),
  activate: (c: string) => api<CardView>(`${BASE}/${id(c)}/activate`, { method: "POST" }),
  queueScript: (c: string, r: { command: string; tag?: string; value?: string }) => api<CardView>(`${BASE}/${id(c)}/scripts`, json("POST", r)),
  setControls: (c: string, x: CardControls) => api<CardView>(`${BASE}/${id(c)}/controls`, json("PUT", x)),
  setAgentControls: (c: string, a: AgentControls | null) => api<CardView>(`${BASE}/${id(c)}/agent-controls`, json("PUT", a)),
  reissue: (c: string, reason: Reason) => api<Reissued>(`${BASE}/${id(c)}/reissue`, json("POST", { reason })),
  closeCycle: (c: string, cycleDays: number) => api<unknown>(`${BASE}/${id(c)}/statements`, json("POST", { cycleDays })),
};

export const formatMinor = (minor: number | undefined | null) =>
  minor === undefined || minor === null ? "—" : new Intl.NumberFormat("en-IN", { style: "currency", currency: "INR" }).format(minor / 100);
