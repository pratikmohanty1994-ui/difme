// What else a budget says besides its amounts, card, address and end: where, what, how good, how often and from when.
// offermate-svc's Rules.java and vc-mandate-svc's PurchaseMatch.java keep the same rules; the sample service uses these.
import type { BudgetRules, Catalog, ProductKind, StoreId } from "./model";
import { rupees } from "./money";

const DAY = 86_400_000, INDIA = 5.5 * 3_600_000;

export const OFTEN = { DAY: "a day", WEEK: "a week", MONTH: "a month" } as const;
export const often = (o: NonNullable<BudgetRules["often"]>) => `${o.purchases === 1 ? "Once" : o.purchases === 2 ? "Twice" : `${o.purchases} times`} ${OFTEN[o.every]}`;
export const stars = (tenths: number) => (tenths / 10).toFixed(1);
export const day = (ms: number) => new Date(ms).toLocaleDateString("en-IN", { day: "numeric", month: "short", year: "numeric" });
export const kinds = (c: Catalog | null) => [...new Set(c?.products.map((p) => p.category) ?? [])].sort();

/** Every word of the phrase is in the name, a plural as its singular. */
export function named(name: string, phrase: string): boolean {
  const words = phrase.toLowerCase().split(/[^\p{L}\p{N}]+/u).filter(Boolean);
  return words.length > 0 && words.every((w) => name.toLowerCase().includes(w.length > 3 && w.endsWith("s") ? w.slice(0, -1) : w));
}

/** When the period that `often` counts in began: the day, the week from Monday or the month, India time. */
export function periodStart(every: keyof typeof OFTEN, now: number): number {
  const d = new Date(now + INDIA);
  const date = every === "MONTH" ? 1 : every === "WEEK" ? d.getUTCDate() - ((d.getUTCDay() + 6) % 7) : d.getUTCDate();
  return Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), date) - INDIA;
}

export interface Buying { store: StoreId; kind?: ProductKind; category: string; name: string; rating?: number; payMinor: number }

/** Why the agent may not buy this on its own, for the shopper; null when nothing here stops it. */
export function outside(r: BudgetRules | null | undefined, b: Buying, bought: number, now: number): string | null {
  if (!r) return null;
  if (r.startsAtMs && now < r.startsAtMs) return "your budget hasn't started yet";
  if (r.stores && !r.stores.includes(b.store)) return "your budget is for other stores";
  if (r.categories && !r.categories.includes(b.category)) return `your budget is for ${r.categories.join(", ")}`;
  if (r.goods && !r.goods.some((g) => named(b.name, g))) return `your budget is for ${r.goods.join(", ")}`;
  if (r.minRatingTenths && b.rating === undefined) return "we don't know its rating";
  if (r.minRatingTenths && Math.round(b.rating! * 10) < r.minRatingTenths) return `it is rated below ${stars(r.minRatingTenths)}`;
  if (r.minOrderMinor && b.payMinor < r.minOrderMinor) return `it costs less than ${rupees(r.minOrderMinor)}`;
  if (r.often && bought >= r.often.purchases) return `your budget allows a purchase ${often(r.often).toLowerCase()}`;
  return null;
}

/** What is wrong with the rules of a budget being set, each as a sentence; offermate-svc refuses the same. */
export function problems(r: BudgetRules, perOrderMinor: number | null, endsAtMs: number): string[] {
  const out: string[] = [];
  if (r.minOrderMinor !== undefined && (r.minOrderMinor < 1_00 || (perOrderMinor !== null && r.minOrderMinor > perOrderMinor))) out.push("The least for one order is not above the most for one order.");
  if (r.minRatingTenths !== undefined && (r.minRatingTenths < 10 || r.minRatingTenths > 50)) out.push("A rating is between 1 and 5.");
  if (r.often && !(Number.isInteger(r.often.purchases) && r.often.purchases >= 1 && r.often.purchases <= 100)) out.push("How often: 1 to 100 purchases.");
  if (r.startsAtMs !== undefined && r.startsAtMs >= endsAtMs) out.push("The budget starts before it ends.");
  if (r.goods?.some((g) => g.length > 60 || !named(g, g)) || (r.goods?.length ?? 0) > 10) out.push("Name up to 10 products, each in a few words.");
  return out;
}

/** The most a budget can take before it ends: its monthly limit for each 30 days begun, which is also what the card approves. */
export const total = (monthlyMinor: number, days: number) => monthlyMinor * Math.ceil(days / 30);
export const daysLeft = (endsAtMs: number, now: number) => Math.max(1, Math.ceil((endsAtMs - now) / DAY));
