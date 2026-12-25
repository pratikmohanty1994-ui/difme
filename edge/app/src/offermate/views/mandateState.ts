// Where a mandate is in its life, in the person's words, with what they can do next.
import { day } from "../budgetRules";
import { DAY_MS } from "../dates";
import type { Allowance, AllowanceEvent, AllowanceRecord, Mandate } from "../model";

/** From here a mandate is shown as ending soon; offermate-svc sends its reminder three days before the end. */
export const SOON_DAYS = 7;

export interface State { label: string; tone: "good" | "warn" | ""; warn?: boolean; next?: string }

export function ownState(a: Allowance, now: number): State {
  if (a.status === "REVOKED") return { label: "Ended", tone: "" };
  if (a.status === "EXPIRED" || a.expiresAtMs <= now) return { label: "Expired", tone: "" };
  if (a.status === "PAUSED") return { label: "Paused", tone: "warn", warn: true, next: "Paused by you. Your agents buy nothing until you resume." };
  if (!a.budget) return { label: "Asks each time", tone: "", next: "You approve every purchase yourself." };
  if (a.budget.cardStatus === "WAITING") return { label: "Confirm your card", tone: "warn", warn: true, next: "One step left: approve it with your card's passkey." };
  if (a.budget.cardStatus === "ENDED") return { label: "Card approval ended", tone: "warn", warn: true, next: "Your card no longer covers this. Change the budget to approve it again." };
  const from = a.budget.rules?.startsAtMs;
  if (from && from > now) return { label: `Starts ${day(from)}`, tone: "", next: `Your agents start buying on ${day(from)}.` };
  return { label: "Active", tone: "good" };
}

export const PARTNER_STATE: Record<Mandate["status"], State> = {
  AWAITING_CARD: { label: "Confirm your card", tone: "warn" }, ACTIVE: { label: "Active", tone: "good" }, PAUSED: { label: "Paused", tone: "warn" }, REVOKED: { label: "Ended", tone: "" },
};

export const EVENT: Record<AllowanceEvent["kind"], [string, string]> = {
  SIGNED: ["Signed", "You set the limits and signed them on your phone"],
  CARD_APPROVED: ["Approved with your card", "Your card's passkey allowed payments inside the limits"],
  CARD_ENDED: ["Card approval ended", "Your card stopped covering this budget"],
  PAUSED: ["Paused", "Nothing could be bought"],
  RESUMED: ["Resumed", "Your agents could buy again"],
  REMINDED: ["Reminder sent", "We told you that it ends soon"],
  REVOKED: ["Ended by you", "Your agents and your card were told at once"],
  EXPIRED: ["Expired", "It reached its last day"],
};

/** Where it stands on the line Signed, Card approved, In use, Ends. */
export interface Life { at: 0 | 1 | 2 | 3; paused?: boolean; dates: (string | undefined)[] }
export function ownLife(r: AllowanceRecord, now = Date.now()): Life {
  const a = r.allowance, on = (k: AllowanceEvent["kind"]) => r.events.find((e) => e.kind === k)?.atMs;
  const over = a.status === "REVOKED" || a.status === "EXPIRED" || a.expiresAtMs <= now;
  const card = on("CARD_APPROVED"), first = r.purchases.length ? Math.min(...r.purchases.map((p) => p.atMs)) : undefined;
  const waits = a.budget && a.budget.cardStatus !== "ACTIVE";
  return {
    at: over ? 3 : waits ? 1 : 2, paused: !over && a.status === "PAUSED",
    dates: [day(r.signedAtMs), card ? day(card) : a.budget ? "Waiting" : "Each time", first ? `Since ${day(first)}` : "", day(over ? on("REVOKED") ?? a.expiresAtMs : a.expiresAtMs)],
  };
}
export function partnerLife(m: Mandate, now = Date.now()): Life {
  const over = m.status === "REVOKED", first = m.history[0]?.atMs, end = (first ?? now - m.ageDays * DAY_MS) + m.validityDays * DAY_MS, won = m.history.find((h) => h.yieldMinor !== undefined)?.atMs;
  return {
    at: over ? 3 : m.status === "AWAITING_CARD" ? 1 : 2, paused: !over && m.status === "PAUSED",
    dates: [first ? day(first) : "", m.status === "AWAITING_CARD" ? "Waiting" : `•• ${m.card.last4}`, won ? `Earning since ${day(won)}` : "", day(over ? Math.min(m.history.at(-1)?.atMs ?? end, end) : end)],
  };
}
