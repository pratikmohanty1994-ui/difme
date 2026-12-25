// Recharges and bills paid like any purchase (ADR-047): a plan has its price, a bill the amount printed on it. The shopper
// adds the number; offers, budgets and the ways to pay are the same, but there is no price to wait for. The service applies
// the same rules (agent/Payables.java).
import type { BillSort, Billed, Catalog, Payable, Product } from "./model";
import { bestWay, type Best } from "./best";
import { landed } from "./best";

export const BILL_SORTS: { id: BillSort; name: string; recharge?: boolean }[] = [
  { id: "mobile", name: "Mobile", recharge: true }, { id: "dth", name: "DTH", recharge: true }, { id: "broadband", name: "Broadband", recharge: true },
  { id: "electricity", name: "Electricity" }, { id: "gas", name: "Gas" }, { id: "water", name: "Water" },
];
export const isRecharge = (s: BillSort): boolean => BILL_SORTS.some((x) => x.id === s && x.recharge);
/** A bill or plan is paid as it is: its price doesn't come down by waiting. */
export const NO_WAIT = "A bill or recharge has a fixed price, so there is none to wait for.";
export const BILL_MIN = 1_000, BILL_MAX = 10_000_000;

export function accountProblem(b: Payable, account: string): string | null {
  const a = account.trim();
  if (/^\d{12}$/.test(a)) return "That looks like an identity number. Enter the number printed on your bill.";
  if (!/^[A-Za-z0-9-]+$/.test(a) || a.length < b.min || a.length > b.max || (b.digits && !/^\d+$/.test(a)))
    return `Enter the ${b.account}: ${b.min === b.max ? b.min : `${b.min} to ${b.max}`} ${b.digits ? "digits" : "letters and digits"}.`;
  return null;
}
export function amountProblem(b: Payable, amountMinor: number | undefined): string | null {
  if (!b.open) return amountMinor === undefined ? null : "A plan has its own price.";
  return Number.isSafeInteger(amountMinor) && amountMinor! >= BILL_MIN && amountMinor! <= BILL_MAX ? null : "Enter the amount on your bill, from ₹10 to ₹1,00,000.";
}
/** The product for this number: only its last four characters are shown anywhere. */
export function billed(p: Product, account: string, amountMinor?: number): Product & { bill: Billed } {
  const ending = account.trim().slice(-4), b = p.bill!;
  return { ...p, name: `${p.name}, ending ${ending}`, listMinor: b.open ? amountMinor! : p.listMinor, bill: { ...b, ending, productId: p.id } };
}

/** One plan or biller, at every site it can be paid at, the cheapest first. */
export interface Plan { key: string; ways: Best[] }
export function plans(c: Catalog, banks: string[], sort: BillSort, amountMinor?: number): Plan[] {
  const by = new Map<string, Best[]>();
  for (const p of c.products) {
    if (p.bill?.sort !== sort) continue;
    const priced = p.bill.open ? { ...p, listMinor: amountMinor ?? 0 } : p;
    by.set(p.model ?? p.id, [...(by.get(p.model ?? p.id) ?? []), bestWay(priced, c, banks)]);
  }
  return [...by].map(([key, ways]) => ({ key, ways: ways.sort((x, y) => landed(x) - landed(y)) }));
}
const WORDS: [BillSort, RegExp][] = [
  ["dth", /\b(dth|set[- ]?top|dish tv|tata play|cable tv)\b/i], ["broadband", /\b(broad ?band|wi-?fi|fib(?:er|re)|internet)\b/i], ["electricity", /\b(electricity|power bill|current bill|light bill)\b/i],
  ["gas", /\b(gas|lpg|png) (bill|cylinder|booking)|\bgas\b.*\bbill\b/i], ["water", /\bwater\b.*\b(bill|tax|charges)\b/i], ["mobile", /\b(recharge|prepaid|top[- ]?up|mobile (bill|plan)|postpaid)\b/i],
];
/** "recharge my mobile", "pay the electricity bill": which kind it is. */
export function readBill(text: string): BillSort | null {
  if (!/\b(pay|bill|recharge|top[- ]?up|plan|renew|book|dues?)\b/i.test(text)) return null;
  return WORDS.find(([, re]) => re.test(text))?.[0] ?? (/\bbills?\b/i.test(text) ? "electricity" : null);
}
