// A budget said in plain words ("up to 25,000 an order and 75,000 a month for 3 months, only if I save 500"), read on
// the phone into the limits the mandate has. It only reads: the shopper sees each limit with the words it came from and
// signs those limits, never the sentence. What it can't place, or what a budget can't promise, it says; it never guesses.
import type { Address, BudgetRules, CardRef, Store } from "./model";
import { bankCard, rupees } from "./money";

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
  stores?: Heard<string[]>;
  categories?: Heard<string[]>;
  goods?: Heard<string[]>;
  minOrderMinor?: Heard<number>;
  minRatingTenths?: Heard<number>;
  often?: Heard<NonNullable<BudgetRules["often"]>>;
  startsAtMs?: Heard<number>;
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
const MONTHS = "jan feb mar apr may jun jul aug sep oct nov dec".split(" ");
const DAY_MS = 86_400_000;
const DATE = String.raw`(?:(\d{1,2})\s*(?:st|nd|rd|th)?\s+(?:of\s+)?(${MONTHS.join("|")})[a-z]*|(${MONTHS.join("|")})[a-z]*\s+(\d{1,2})(?:st|nd|rd|th)?\b)(?:\s+(20\d\d))?|(tomorrow|next week|next month)`;
const STARTS = new RegExp(String.raw`\b(from|after|(?:start(?:s|ing)?|begin(?:s|ning)?)(?:\s+(?:on|from))?)\s+(?:the\s+)?(?:${DATE})`, "i");
const ENDS = new RegExp(String.raw`\b(until|till|by|before|up to|ends?(?:\s+on)?|ending)\s+(?:the\s+)?(?:${DATE})`, "i");
const OFTEN = /\b(?:at most\s+|only\s+|up to\s+|max(?:imum)?\s+)*(?:(once|twice|thrice)|(\d{1,3})\s*(?:times|orders?|purchases?|buys?))\s*(?:a|per|each|every|in a|in 1|in|1)\s*(day|week|month)\b/i;
const RATED = /\brat(?:ed|ings?)\b|\bstars?\b/i;
const LEAST = /\bat least\b|\bmin(?:imum)?\b|\b(?:not?|nothing)\s+(?:less than|below|under)\b|(?<!\b(?:not?|never|nothing)\s(?:\w+\s)?)\b(?:more than|above|over)\b/i;
const NOT = /\b(?:never|not|don'?t|except|no|avoid|without)\b/i;
/** Words that make "only …" a condition, not a product. */
const CONDITION = /\b(?:if|when|while|unless|with|for|on|in|at|during|weekdays?|weekends?|sales?|discount|price|offers?|coupons?|cards?|once|twice|\d+)\b|%|₹/i;
/** What people call the catalogue's kinds of product. */
const KINDS: Record<string, RegExp> = {
  Appliances: /^(?:home )?appliances?$/i, Audio: /^audio(?: products?)?$/i, Fashion: /^(?:fashion|cloth(?:es|ing)|apparel)$/i, Home: /^(?:home (?:goods|products?)|household(?: goods)?)$/i,
  Laptops: /^laptops?$/i, Mobiles: /^(?:mobiles?|phones?|smartphones?|mobile phones?)$/i, Wearables: /^wearables?$/i,
};
const PER = { day: 1, week: 7, month: 30, year: 365 } as const;
const LIMITING = /\b(?:only|never|not|don'?t|except|no|avoid|rated|rating|brand|before|after|until|till)\b|%|\bpercent\b/i;

const trim = (s: string) => s.replace(/\s+/g, " ").replace(/^[\s,.;]+|[\s,.;]+$/g, "");

function role(s: string): "order" | "month" | "save" | null {
  const r = [SAVE.test(s) && "save", MONTH.test(s) && "month", ORDER.test(s) && "order"].filter(Boolean) as ("order" | "month" | "save")[];
  return r.length === 1 ? r[0]! : null;
}

/** Midnight, on this phone, of the day a STARTS or ENDS match names: the next such day unless it has a year; null when there is none. */
function midnight(m: RegExpExecArray, now: number): number | null {
  const t = new Date(now), y = t.getFullYear(), rel = m[7]?.toLowerCase();
  if (rel === "tomorrow") return new Date(y, t.getMonth(), t.getDate() + 1).getTime();
  if (rel === "next week") return new Date(y, t.getMonth(), t.getDate() + 7 - ((t.getDay() + 6) % 7)).getTime();
  if (rel) return new Date(y, t.getMonth() + 1, 1).getTime();
  const d = Number(m[2] ?? m[5]), mo = MONTHS.indexOf((m[3] ?? m[4])!.toLowerCase());
  const on = (year: number) => { const x = new Date(year, mo, d); return x.getMonth() === mo && x.getDate() === d ? x.getTime() : null; };
  const at = on(m[6] ? Number(m[6]) : y);
  return !m[6] && at !== null && at + DAY_MS <= now ? on(y + 1) : at;
}

/** {@link stores} and {@link kinds} are the catalogue's: a budget names those, or words of the product's name. */
export function readIntent(raw: string, cards: CardRef[], addresses: Address[], stores: Store[] = [], kinds: string[] = [], now = Date.now()): Intent {
  const it: Intent = { notes: [] };
  const twice = new Set<string>();
  const put = (key: "perOrderMinor" | "perMonthMinor" | "minSaveMinor", value: number, said: string, name: string) => {
    if (it[key] && it[key]!.value !== value) twice.add(`You gave two different amounts for ${name}: “${it[key]!.said}” and “${said}”. Please choose one.`);
    else it[key] = { value, said };
  };
  const add = (key: "stores" | "categories" | "goods", value: string, said: string) => {
    const h = (it[key] ??= { value: [], said: "" });
    if (!h.value.includes(value)) h.value.push(value);
    if (!h.said.includes(said)) h.said = h.said ? `${h.said}, ${said}` : said;
  };
  let listing = false; // "only from Amazon, Flipkart and Croma": the clauses after the first carry its list on
  // a comma inside a number is no pause
  const clauses = digits(raw.slice(0, 500)).split(/[;.!?]+(?=\s|$)|,(?!\d)|\n+|\b(?:and|but|also|aur|lekin)\b/i).map(trim).filter(Boolean);
  for (const c of clauses) {
    let used = false, rest = c;
    const take = (m: RegExpExecArray) => { rest = rest.replace(m[0], " "); used = true; };
    const freq = OFTEN.exec(rest);
    if (freq) {
      const purchases = freq[1] ? { once: 1, twice: 2, thrice: 3 }[freq[1].toLowerCase() as "once"] : Number(freq[2]);
      if (purchases >= 1 && purchases <= 100) it.often = { value: { every: freq[3]!.toUpperCase() as "DAY", purchases }, said: trim(freq[0]) };
      else it.notes.push(`“${trim(freq[0])}”: a budget allows 1 to 100 purchases in that time. Please set it below.`);
      take(freq);
    }
    const ends = ENDS.exec(rest);
    if (ends) {
      const at = midnight(ends, now), last = at === null ? 0 : at + (/^before$/i.test(ends[1]!) ? 0 : DAY_MS);
      const value = Math.floor((last - now) / DAY_MS); // whole days from now, so never past the day they named
      if (value >= 1 && value <= 365) it.days = { value, said: trim(ends[0]) };
      else it.notes.push(`“${trim(ends[0])}”: a budget lasts from a day to a year. Please choose the end below.`);
      take(ends);
    }
    const starts = STARTS.exec(rest);
    if (starts) {
      const at = midnight(starts, now);
      if (at !== null) it.startsAtMs = { value: at + (/^after$/i.test(starts[1]!) && !starts[7] ? DAY_MS : 0), said: trim(starts[0]) };
      else it.notes.push(`“${trim(starts[0])}” isn't a day we know. Please choose the start below.`);
      take(starts);
    }
    if (RATED.test(rest)) {
      const n = /(?<![\d,.])([1-5](?:\.\d)?)(?![\d,]|\.\d)\s*\+?/.exec(rest);
      if (n && !/\b(?:below|under|less than|at most)\b/i.test(rest)) {
        it.minRatingTenths = { value: Math.round(Number(n[1]) * 10), said: trim(c) };
        take(n);
      } else {
        it.notes.push(`“${c}”: please choose the rating below, from 1 to 5.`);
        used = true;
      }
    }
    const items = /\b(\d+)\s*(?:items?|pieces?|units?)\s*(?:an|per|in (?:an|1)|each|1)\s*order\b/i.exec(rest);
    if (items) {
      if (Number(items[1]) !== 1) it.notes.push(`“${trim(items[0])}”: your agent buys one item in each order.`);
      take(items);
    }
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
      const before = amounts.length > 1 ? rest.slice(from, m.index) : rest;
      if (r === "order" && LEAST.test(before)) it.minOrderMinor = { value: minor, said };
      else if (r === "order") put("perOrderMinor", minor, said, "one order");
      else if (r === "month") put("perMonthMinor", minor, said, "one month");
      else if (r === "save") put("minSaveMinor", minor, said, "the least saving");
      else it.notes.push(`“${said}”: is ${rupees(minor)} for one order, or for a month? Please fill it in below.`);
    });
    const low = ` ${c.toLowerCase()} `;
    const named = cards.filter((k) => low.includes(k.bank.toLowerCase().split(" ")[0]!) || new RegExp(`\\b${k.last4}\\b`).test(c));
    const exact = named.filter((k) => new RegExp(`\\b${k.last4}\\b`).test(c) || low.includes(k.network.toLowerCase()));
    const card = exact.length === 1 ? exact[0] : named.length === 1 ? named[0] : undefined;
    if (card) { it.cardRef = { value: card.ref, said: c }; used = true; }
    else if (named.length > 1) { it.notes.push(`You have more than one ${bankCard(named[0]!.bank)}. Please choose below.`); used = true; }
    else if (/\bcards?\b/i.test(c)) { it.notes.push(`“${c}”: please choose the card below.`); used = true; }
    const place = /\b(home|house|work|office)\b/i.exec(c)?.[1]?.toLowerCase();
    const label = place && (place === "home" || place === "house" ? "Home" : "Work");
    const at = addresses.filter((a) => (label ? a.label === label : low.includes(` ${a.city.toLowerCase()} `)));
    if (at.length === 1) { it.addressId = { value: at[0]!.id, said: c }; used = true; }
    else if (label || at.length > 1) { it.notes.push(`“${c}”: please choose the address below.`); used = true; }
    const from = card ? [] : stores.filter((s) => low.includes(s.name.toLowerCase()));
    const only = /\b(?:only|just)\s+(?:(?:buy|get|order|purchase|for|on|spend(?:\s+it)?\s+on)\s+)*(.+)$/i.exec(rest)?.[1] ?? /\b(?:buy|get|for|on)\s+(.+?)\s+only\b/i.exec(rest)?.[1] ?? (listing && !used ? rest : "");
    let what = trim(from.reduce((t, s) => t.replace(new RegExp(`\\b(?:from|on|at)?\\s*${s.name.replace(/[^\w ]/g, "\\$&")}\\b`, "i"), " "), only)).replace(/^(?:from|on|at|or|any|some|the|my|new)\s+/i, "").replace(/\s+(?:please|or)$/i, "");
    if (/^(?:please|or|from|on|at|buy)?$/i.test(what)) what = "";
    if (from.length && NOT.test(c)) { it.notes.push(`“${c}”: a budget names the stores your agents may use. Please choose them below.`); used = true; }
    else if (from.length) { for (const s of from) add("stores", s.id, c); used = listing = true; }
    if (what && !NOT.test(c) && !CONDITION.test(what) && !RATED.test(what) && what.split(" ").length <= 4) {
      const kind = kinds.find((k) => KINDS[k]?.test(what) || k.toLowerCase() === what.toLowerCase());
      if (kind) add("categories", kind, c);
      else add("goods", what.toLowerCase(), c);
      used = listing = true;
    } else if (!from.length) listing = false;
    // a wish the budget doesn't hold is never passed over in silence
    if (!used && LIMITING.test(c)) it.notes.push(`“${c}”: a budget can't hold this yet, so your agents won't be bound by it.`);
  }
  if (twice.size) {
    it.notes.unshift(...twice);
    for (const [key, name] of [["perOrderMinor", "one order"], ["perMonthMinor", "one month"], ["minSaveMinor", "the least saving"]] as const)
      if ([...twice].some((t) => t.includes(`for ${name}:`))) delete it[key];
  }
  return it;
}
