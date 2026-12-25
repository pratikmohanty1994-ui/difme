// The reports' numbers, worked out on the phone from what the person's own orders and card budgets say.
import { DAY_MS, istDay } from "./dates";
import type { AllowanceRecord, Mandate, Order } from "./model";
import { savesOn } from "./money";

export interface Bar { day: string; minor: number }
/** One value a day, oldest first; a day without any is 0. */
export function byDay(values: { atMs?: number; day?: string; minor: number }[], days: number, now = Date.now()): Bar[] {
  const sum = new Map<string, number>();
  for (const v of values) {
    const d = v.day ?? istDay(v.atMs!);
    sum.set(d, (sum.get(d) ?? 0) + v.minor);
  }
  return Array.from({ length: days }, (_, i) => istDay(now - (days - 1 - i) * DAY_MS)).map((day) => ({ day, minor: sum.get(day) ?? 0 }));
}
export const sum = (bars: Bar[]): number => bars.reduce((s, b) => s + b.minor, 0);

const counts = (o: Order) => o.state !== "FAILED" && o.state !== "RETURNED";
export interface Own { spent: Bar[]; saved: Bar[]; orders: Order[]; stores: { store: string; spentMinor: number; savedMinor: number; orders: number }[] }
export function ownReport(all: Order[], days: number, now = Date.now()): Own {
  const from = istDay(now - (days - 1) * DAY_MS);
  const orders = all.filter((o) => counts(o) && istDay(o.createdAtMs) >= from);
  const stores = new Map<string, Own["stores"][number]>();
  for (const o of orders) {
    const s = stores.get(o.product.store) ?? { store: o.product.store, spentMinor: 0, savedMinor: 0, orders: 0 };
    stores.set(o.product.store, { ...s, spentMinor: s.spentMinor + o.split.bMinor, savedMinor: s.savedMinor + savesOn(o.split, o.product), orders: s.orders + 1 });
  }
  return {
    orders, stores: [...stores.values()].sort((a, b) => b.spentMinor - a.spentMinor),
    spent: byDay(orders.map((o) => ({ atMs: o.createdAtMs, minor: o.split.bMinor })), days, now),
    saved: byDay(orders.map((o) => ({ atMs: o.createdAtMs, minor: savesOn(o.split, o.product) })), days, now),
  };
}

export const earnedByDay = (ms: Pick<Mandate, "yieldByDay">[], days: number, now = Date.now()): Bar[] =>
  byDay(ms.flatMap((m) => Object.entries(m.yieldByDay).map(([day, minor]) => ({ day, minor }))), days, now);
/** What a card budget earned for each rupee in it, in percent of the budget, to one decimal. */
export const earnedPct = (m: Pick<Mandate, "yieldEarnedMinor" | "budgetTotalMinor">): number => Math.round((m.yieldEarnedMinor / m.budgetTotalMinor) * 1000) / 10;

/** A made-up month for a demo that has only just started; the screen says it is an example. */
export function exampleMonth(now = Date.now()): { earned: Bar[]; awards: number } {
  const earned = byDay([], 30, now).map((b, i) => ({ ...b, minor: [0, 18, 34, 22, 41, 0, 27, 52, 31, 46][i % 10] * (100 + i * 3) * 10 }));
  return { earned, awards: 58 };
}

const cell = (v: string | number) => {
  const s = String(v), safe = /^[=+\-@\t\r]/.test(s) && typeof v === "string" ? `'${s}` : s;     // a spreadsheet must not run a product's name
  return /[",\n\r]/.test(safe) ? `"${safe.replaceAll('"', '""')}"` : safe;
};
const csv = (rows: (string | number)[][]) => rows.map((r) => r.map(cell).join(",")).join("\r\n") + "\r\n";
const money = (minor: number) => (minor / 100).toFixed(2);

export function ownStatement(records: AllowanceRecord[], orders: Order[]): string {
  const under = new Map(records.flatMap((r) => r.purchases.map((p) => [p.orderId, r.allowance.mandateId] as const)));
  return csv([["Date", "Order", "Item", "Store", "Paid (INR)", "Saved (INR)", "Paid with", "State", "Mandate"],
    ...orders.map((o) => [istDay(o.createdAtMs), o.id, o.product.name, o.product.store, money(counts(o) ? o.split.bMinor : 0), money(counts(o) ? savesOn(o.split, o.product) : 0),
      o.route === "exchange" ? "A buying partner's card" : `${o.bank} card`, o.state, under.get(o.id) ?? ""])]);
}
export function earnStatement(ms: Mandate[]): string {
  return csv([["Date", "Card", "Card budget", "What happened", "Earned (INR)"],
    ...ms.flatMap((m) => m.history.map((h) => [istDay(h.atMs), `${m.card.bank} ${m.card.last4}`, m.mandateId, h.text, h.yieldMinor === undefined ? "" : money(h.yieldMinor)]))]);
}
