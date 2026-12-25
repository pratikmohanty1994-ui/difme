// A budget said in plain words ("up to 25,000 an order and 75,000 a month for 3 months, only if I save 500"), read on
// the phone into the limits the mandate has. It only reads: the shopper sees each limit with the words it came from and
// signs those limits, never the sentence. What it can't place, or what a budget can't promise, it says; it never guesses.
import type { Address, CardRef, Store } from "./model";
import { rupees } from "./money";

export interface Heard<T> {
  value: T;
  /** The words it was read from. */
  said: string;
}
export interface Intent {
  perOrderMinor?: Heard<number>;
  perMonthMinor?: Heard<number>;
  minSaveMinor?: Heard<number>;
  days?: Heard<number>;
  cardRef?: Heard<string>;
  addressId?: Heard<string>;
  /** Said, but not part of this budget, each as a sentence for the shopper. */
  notes: string[];
}

const ONES = "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split(" ");
const TENS = "twenty thirty forty fifty sixty seventy eighty ninety".split(" ");
const SCALE: Record<string, number> = { hundred: 100, thousand: 1_000, hazaar: 1_000, hazar: 1_000, k: 1_000, lakh: 100_000, lakhs: 100_000, lac: 100_000 };

/** "twenty five thousand" → "25000": number words as dictation may leave them. */
export function digits(text: string): string {
  const out: string[] = [];
  let sum = 0, group = 0, on = false;
  const flush = () => { if (on) out.push(String(sum + group)); sum = group = 0; on = false; };
  for (const w of text.replace(/\b(\w+ty)-(\w+)\b/gi, "$1 $2").split(/\s+/).filter(Boolean)) {
    const bare = w.toLowerCase().replace(/[.,;:!?]+$/, ""), tail = w.slice(bare.length);
    const one = ONES.indexOf(bare), ten = TENS.indexOf(bare);
    if (one >= 0) { group += one; on = true; }
    else if (ten >= 0) { group += (ten + 2) * 10; on = true; }
    else if (on && bare === "hundred") group *= 100;
    else if (on && SCALE[bare]) { sum += (group || 1) * SCALE[bare]!; group = 0; }
    else { flush(); out.push(w); continue; }
    if (tail) { flush(); out[out.length - 1] += tail; }
  }
  flush();
  return out.join(" ");
}

const AMOUNT = /(?:₹|\brs\.?|\binr\b|\brupees?\b)?\s*(\d[\d,]*(?:\.\d{1,2})?)\s*(k|thousand|hazaar|hazar|lakhs?|lac)?\b(?!\s*(?:%|percent|per cent|(?:days?|weeks?|months?|years?|orders?|purchases?|items?|things?)\b|(?:st|nd|rd|th)?\s*(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)))(?:\s*(?:rupees?|rs\.?|inr))?/gi;
const MONTH = /\b(?:a|per|every|each|in a|in 1|1)\s+month\b|\bmonthly\b|\bmahine\b/i;
const ORDER = /\b(?:an|per|each|every|1|one|single|any one)\s+(?:order|purchase|item|thing|buy)\b|\bat a time\b|\beach time\b|\bin one go\b|\bin 1 go\b/i;
const SAVE = /\bsav(?:e|es|ing|ings)\b|\bdiscount\b|\bcheaper\b|\boff\b|\bbachat\b/i;
const LASTS = /\b(?:for|next|valid|lasts?|within|keep it (?:on )?for)\s+(?:the\s+)?(?:next\s+)?(\d{1,3})\s*(day|week|month|year)s?\b/i;
/** "March 31": a day, not an amount. */
const DATED = /\b(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\s*$/i;
const PER = { day: 1, week: 7, month: 30, year: 365 } as const;
const LIMITING = /\b(?:only|never|not|don'?t|except|no|avoid|rated|rating|brand|before|after|until|till)\b|%|\bpercent\b/i;

const trim = (s: string) => s.replace(/\s+/g, " ").replace(/^[\s,.;]+|[\s,.;]+$/g, "");

function role(s: string): "order" | "month" | "save" | null {
  const r = [SAVE.test(s) && "save", MONTH.test(s) && "month", ORDER.test(s) && "order"].filter(Boolean) as ("order" | "month" | "save")[];
  return r.length === 1 ? r[0]! : null;
}

export function readIntent(raw: string, cards: CardRef[], addresses: Address[], stores: Store[] = []): Intent {
  const it: Intent = { notes: [] };
  const twice = new Set<string>();
  const put = (key: "perOrderMinor" | "perMonthMinor" | "minSaveMinor", value: number, said: string, name: string) => {
    if (it[key] && it[key]!.value !== value) twice.add(`You gave two different amounts for ${name}: “${it[key]!.said}” and “${said}”. Please choose one.`);
    else it[key] = { value, said };
  };
  // a comma inside a number is no pause
  const clauses = digits(raw.slice(0, 500)).split(/[;.!?]+(?=\s|$)|,(?!\d)|\n+|\b(?:and|but|also|aur|lekin)\b/i).map(trim).filter(Boolean);
  for (const c of clauses) {
    let used = false, rest = c;
    const lasts = LASTS.exec(c);
    if (lasts) {
      const value = Number(lasts[1]) * PER[lasts[2]!.toLowerCase() as keyof typeof PER];
      if (value >= 1 && value <= 365) it.days = { value, said: trim(lasts[0]) };
      else it.notes.push(`A budget lasts at most a year, so “${trim(lasts[0])}” can't be used.`);
      rest = rest.replace(lasts[0], " ");
      used = true;
    }
    const amounts = [...rest.matchAll(AMOUNT)].filter((m) => !DATED.test(rest.slice(0, m.index)));
    amounts.forEach((m, i) => {
      const minor = Math.round(Number(m[1]!.replace(/,/g, "")) * (SCALE[(m[2] ?? "").toLowerCase()] ?? 1) * 100);
      if (!Number.isSafeInteger(minor) || (new RegExp(`\\b(?:card|ending|ends)\\b[^\\d]*${m[1]}`, "i").test(rest) && m[1]!.length === 4)) return;   // a card's last four digits
      const from = i ? amounts[i - 1]!.index + amounts[i - 1]![0].length : 0, to = amounts[i + 1]?.index ?? rest.length;
      const said = trim(rest.slice(amounts.length > 1 ? m.index : from, to));
      const r = amounts.length > 1 ? role(rest.slice(m.index + m[0].length, to)) ?? role(rest.slice(from, m.index)) : role(rest);
      used = true;
      if (minor <= 0 && r !== "save") return;
      if (r === "order") put("perOrderMinor", minor, said, "one order");
      else if (r === "month") put("perMonthMinor", minor, said, "one month");
      else if (r === "save") put("minSaveMinor", minor, said, "the least saving");
      else it.notes.push(`“${said}”: is ${rupees(minor)} for one order, or for a month? Please fill it in below.`);
    });
    const low = ` ${c.toLowerCase()} `;
    const named = cards.filter((k) => low.includes(k.bank.toLowerCase().split(" ")[0]!) || new RegExp(`\\b${k.last4}\\b`).test(c));
    const exact = named.filter((k) => new RegExp(`\\b${k.last4}\\b`).test(c) || low.includes(k.network.toLowerCase()));
    const card = exact.length === 1 ? exact[0] : named.length === 1 ? named[0] : undefined;
    if (card) { it.cardRef = { value: card.ref, said: c }; used = true; }
    else if (named.length > 1) { it.notes.push(`You have more than one ${named[0]!.bank} card. Please choose below.`); used = true; }
    else if (/\bcards?\b/i.test(c)) { it.notes.push(`“${c}”: please choose the card below.`); used = true; }
    const place = /\b(home|house|work|office)\b/i.exec(c)?.[1]?.toLowerCase();
    const label = place && (place === "home" || place === "house" ? "Home" : "Work");
    const at = addresses.filter((a) => (label ? a.label === label : low.includes(` ${a.city.toLowerCase()} `)));
    if (at.length === 1) { it.addressId = { value: at[0]!.id, said: c }; used = true; }
    else if (label || at.length > 1) { it.notes.push(`“${c}”: please choose the address below.`); used = true; }
    const store = stores.find((s) => low.includes(s.name.toLowerCase()));
    // a wish the budget doesn't hold is never passed over in silence
    if (store) it.notes.push(`“${c}”: a budget can't be limited to a store yet. Name the store when you ask for something.`);
    else if (!used && LIMITING.test(c)) it.notes.push(`“${c}”: a budget can't hold this yet, so your agents won't be bound by it.`);
  }
  if (twice.size) {
    it.notes.unshift(...twice);
    for (const [key, name] of [["perOrderMinor", "one order"], ["perMonthMinor", "one month"], ["minSaveMinor", "the least saving"]] as const)
      if ([...twice].some((t) => t.includes(`for ${name}:`))) delete it[key];
  }
  return it;
}
