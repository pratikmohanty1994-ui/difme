// A buying partner's own rules, as the mandate factory edits them: one condition per rule (an order attribute, a
// comparison, a value) and what to do when it matches. They become the exchange's custom rules table (FEEL unary
// tests, hit policy FIRST); the exchange validates, compiles and runs it. `decide` is the same reading of the few test
// forms the editor writes, for the sample service and for showing a rule back in words.
import type { CustomAction, CustomTable, RuleCheck, RuleOrder } from "./model";

export type RuleKey = keyof RuleOrder;
export type Op = "<" | "<=" | ">" | ">=" | "=";

export interface Condition {
  key: RuleKey;
  op: Op;
  value: string;
  action: CustomAction;
}

export const KEYS: { key: RuleKey; label: string; type: "number" | "string" }[] = [
  { key: "amount", label: "Order amount (₹)", type: "number" },
  { key: "yieldPct", label: "Yield (%)", type: "number" },
  { key: "merchant", label: "Store", type: "string" },
  { key: "category", label: "Category", type: "string" },
  { key: "city", label: "Delivery city", type: "string" },
];

const TYPE = Object.fromEntries(KEYS.map((k) => [k.key, k.type])) as Record<RuleKey, "number" | "string">;

/** The FEEL unary test for one condition, or an error a person can fix. */
export function toTest(c: Condition): { test: string } | { error: string } {
  const v = c.value.trim();
  const label = KEYS.find((k) => k.key === c.key)?.label ?? c.key;
  if (TYPE[c.key] === "number") {
    if (!/^\d{1,9}(\.\d{1,2})?$/.test(v)) return { error: `${label}: enter a number.` };
    return { test: c.op === "=" ? v : `${c.op} ${v}` };
  }
  if (c.op !== "=") return { error: `${label}: a text value can only be matched exactly.` };
  if (!/^[\p{L}\p{N} .&'-]{1,40}$/u.test(v)) return { error: `${label}: letters, numbers and spaces only.` };
  return { test: JSON.stringify(v.toLowerCase()) };
}

/** The exchange's table for these conditions (no computed fields), or the problems with them. */
export function toTable(conds: Condition[], defaultAction: CustomAction): { table: CustomTable } | { problems: string[] } {
  const problems: string[] = [];
  const rules: CustomTable["rules"] = [];
  for (const c of conds) {
    const t = toTest(c);
    if ("error" in t) problems.push(t.error);
    else rules.push({ tests: { [c.key]: t.test }, action: c.action, message: sentence(c) });
  }
  return problems.length ? { problems } : { table: { fields: [], rules, defaultAction } };
}

/** "Skip when the order amount is above ₹50,000" */
export function sentence(c: Condition): string {
  const verb = c.action === "REJECT" ? "Skip" : c.action === "FLAG" ? "Flag" : "Bid";
  const what = (KEYS.find((k) => k.key === c.key)?.label ?? c.key).replace(/ \((₹|%)\)$/, "").toLowerCase();
  const op = { "<": "below", "<=": "at most", ">": "above", ">=": "at least", "=": "" }[c.op];
  const unit = c.key === "amount" ? "₹" : "";
  const pct = c.key === "yieldPct" ? "%" : "";
  return `${verb} when the ${what} is ${op ? op + " " : ""}${unit}${c.value.trim()}${pct}`;
}

function matches(test: string, value: string | number): boolean | null {
  const t = test.trim();
  if (t === "-") return true;
  const cmp = /^(<=|>=|<|>)\s*(-?\d+(\.\d+)?)$/.exec(t);
  if (cmp) {
    if (typeof value !== "number") return null;
    const n = Number(cmp[2]);
    return cmp[1] === "<" ? value < n : cmp[1] === "<=" ? value <= n : cmp[1] === ">" ? value > n : value >= n;
  }
  if (/^-?\d+(\.\d+)?$/.test(t)) return typeof value === "number" ? value === Number(t) : null;
  if (/^"[^"]*"$/.test(t)) return typeof value === "string" ? value.toLowerCase() === (JSON.parse(t) as string) : null;
  return null;
}

/** Hit policy FIRST over the test forms the editor writes; anything else is reported as a problem. */
export function decide(table: CustomTable, order: RuleOrder): RuleCheck {
  const problems: string[] = [];
  table.rules.forEach((r, i) => {
    for (const [k, t] of Object.entries(r.tests)) {
      if (!(k in order)) problems.push(`Rule ${i + 1}: unknown attribute "${k}".`);
      else if (matches(t, order[k as RuleKey]) === null) problems.push(`Rule ${i + 1}: "${t}" can't be read for ${k}.`);
    }
  });
  if (problems.length) return { ok: false, problems };
  for (let i = 0; i < table.rules.length; i++) {
    const r = table.rules[i];
    if (Object.entries(r.tests).every(([k, t]) => matches(t, order[k as RuleKey]) === true)) return { ok: true, outcome: { action: r.action, message: r.message, rule: i + 1 } };
  }
  return { ok: true, outcome: { action: table.defaultAction, message: "No rule matched", rule: 0 } };
}
