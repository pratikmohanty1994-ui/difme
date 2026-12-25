// Where a mandate is in its life, in the person's words, with what they can do next.
import { day } from "../budgetRules";
import type { Allowance, AllowanceEvent, Mandate } from "../model";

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
