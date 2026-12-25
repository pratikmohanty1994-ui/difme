// Live offers, read from where they are published: the banks' own offer pages, and the product page the shopper opened
// (ADR-045). The text is turned into terms the comparison can compute with, strictly: an offer counts towards a price
// only when its discount, its cap and its least order are all stated. Everything else is kept with the reason in
// `needs`, for the shopper to check, so a price we show is never lower than what the terms support.
// Runs in the app and in Node (scripts/bank-offers.mjs), so it must not touch the DOM.
import type { Offer, Store, StoreId } from "./model";

export interface Feed {
  atMs: number;
  offers: Offer[];
  /** What each bank's page gave; `error` when it could not be read this time. */
  sources: { bank: string; url: string; offers: number; error?: string }[];
}

/** Reads one page of a bank as text; the shell allows only the banks' hosts and what their robots.txt allows. */
export type Read = (url: string) => Promise<string>;

const DAY = 86_400_000, IST = 19_800_000, MAX_DETAILS = 12;

// ── Text ─────────────────────────────────────────────────────────────────────────────────────────────────────────────

const ENTITY: Record<string, string> = { amp: "&", quot: '"', apos: "'", lt: "<", gt: ">", nbsp: " ", rsquo: "’", lsquo: "‘", ldquo: "“", rdquo: "”", ndash: "–", mdash: "—", bull: "•" };
const decode = (s: string) => s.replace(/&(?:#(\d{1,6})|#x([\da-f]{1,5})|(\w{2,6}));/gi, (all, d?: string, x?: string, n?: string) => {
  const code = d ? Number(d) : x ? parseInt(x, 16) : 0;
  return code ? (code < 0x110000 ? String.fromCodePoint(code) : all) : ENTITY[n!.toLowerCase()] ?? all;
});

/** The page's visible text, one entry for each piece between tags. */
export function lines(html: string): string[] {
  return decode(html.replace(/<!--[\s\S]*?-->|<(script|style|noscript|svg)\b[\s\S]*?<\/\1\s*>/gi, "\n").replace(/<[^>]*>/g, "\n"))
    .split("\n").map((l) => l.replace(/\s+/g, " ").trim()).filter(Boolean);
}

const MONTHS = ["jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"];
const endOfDay = (y: number, month: string, d: number) => {
  const m = MONTHS.indexOf(month.slice(0, 3).toLowerCase());
  return m < 0 || d < 1 || d > 31 ? undefined : Date.UTC(y < 100 ? 2000 + y : y, m, d) + DAY - IST - 1;
};
const DATE = /(\d{1,2})(?:st|nd|rd|th)?\s+([A-Za-z]{3,9})[a-z.]*[\s,]*['’]?\s?(\d{4}|\d{2})\b|([A-Za-z]{3,9})\s+(\d{1,2}),?\s+(\d{4})/;

/** The end of the (Indian) day written in `text`: "31st December 2026", "December 31, 2026", "31 Dec'26". */
export function dateIn(text: string): number | undefined {
  const m = DATE.exec(text);
  return m ? (m[1] ? endOfDay(Number(m[3]), m[2], Number(m[1])) : endOfDay(Number(m[6]), m[4], Number(m[5]))) : undefined;
}

// ── One offer's words to its terms ───────────────────────────────────────────────────────────────────────────────────

const RS = "(?:₹|rs\\.?|inr)\\s*([\\d,]+)";
const find = (text: string, ...patterns: string[]) => {
  for (const p of patterns) {
    const m = new RegExp(p, "i").exec(text);
    if (m) return Number(m[1].replace(/,/g, "")) * 100;
  }
  return undefined;
};

export type Terms = Pick<Offer, "pct" | "capMinor" | "minOrderMinor" | "emi" | "needs">;

/** Terms from a sentence such as "10% off up to ₹1,500 on orders of ₹5,000 and above". Null when it is not a discount. */
export function terms(text: string, onProductPage = false): Terms | null {
  const t = text.replace(/\s+/g, " ");
  const pct = Number(/(\d{1,2}(?:\.\d)?)\s?%\s*(?:instant |flat )?(?:discount|off|instant|cashback|savings)/i.exec(t)?.[1] ?? 0);
  const flat = pct ? undefined : find(t, `flat\\s*${RS}`, `${RS}\\s*(?:instant |flat )?(?:off|discount)`, `(?:discount|off) of\\s*${RS}`);
  if (!pct && !flat) return null;
  const min = find(t, `min(?:imum|\\.)?[^₹.]{0,45}?${RS}`, `(?:orders?|purchases?|spends?|transactions?|cart value|carts?)\\s*(?:value\\s*)?(?:of|above|over|worth|from)\\s*(?:at least\\s*)?${RS}`, `you spend\\s*${RS}`, `${RS}\\s*(?:and|or|&)\\s*(?:above|more|over)`);
  const strictly = min !== undefined && !/(?:and|or|&) (?:above|more|over)|or more/i.test(t) && /(?:orders?|purchases?|spends?|value)\s*(?:above|over)\s*(?:₹|rs|inr)/i.test(t);
  const cap = find(t, `up\\s?to\\s*${RS}`, `max(?:imum|\\.)?[^₹.]{0,30}?${RS}`);
  const upTo = !pct && new RegExp(`up\\s?to\\s*${RS}\\s*(?:instant |flat )?(?:off|discount)|(?:off|discount)\\s*(?:of\\s*)?up\\s?to`, "i").test(t);
  const emi = /\bemi\b/i.test(t) && !/non[- ]?emi|including emi|emi (?:and|&|or) (?:non|full)/i.test(t);
  const network = /(american express|amex|rupay|diners|mastercard|visa)\b[^.]{0,20}(?:network|cards?)|on (?:the )?(american express|rupay)/i.exec(t.replace(/not (?:be )?(?:valid|applicable)[^.]*/gi, ""));
  const needs = /cash\s?back/i.test(t) ? "Comes back later as cashback, not off the price"
    : upTo ? "How much comes off depends on the product"
    : pct && !cap ? "The most it can take off isn't stated"
    : min === undefined && !onProductPage ? "The least order isn't stated"
    : /select(?:ed)? (?:products?|items?|models?|samsung|styles)|(?:products?|items?) (?:might|may) not be eligible/i.test(t) ? SELECTED
    : /(?:new|first)[- ](?:time )?(?:users?|customers?|orders?|purchase)/i.test(t) ? "Only for new customers"
    : /only on (?:mon|tues|wednes|thurs|fri|satur|sun|week)[a-z]*|(?:every|on) (?:mon|tues|wednes|thurs|fri|satur|sun)days?\b|weekends? only/i.test(t) ? "Only on some days of the week"
    : network ? `Only for ${network[1] ?? network[2]} cards`
    : undefined;
  return { pct, capMinor: cap ?? flat ?? 0, minOrderMinor: (min ?? 0) + (strictly ? 100 : 0), ...(emi && { emi }), ...(needs && { needs }) };
}

/** Cleared when the store's page of a product shows the bank's offer: then the product takes part. */
export const SELECTED = "Only on selected products";

// ── The banks' pages ─────────────────────────────────────────────────────────────────────────────────────────────────

/** How each bank writes the stores' names in links and headings. */
const ALIAS: Partial<Record<StoreId, RegExp>> = { instamart: /instamart/i, bigbasket: /big ?basket/i, jiomart: /jio ?mart/i };
const storeIn = (text: string, stores: Store[]) => stores.find((s) => (ALIAS[s.id] ?? new RegExp(`\\b${s.name}\\b`, "i")).test(text));
const clean = (t: string) => t.replace(/\s+/g, " ").trim().slice(0, 300);

type Found = Omit<Offer, "id" | "bank" | "source"> & { url: string };
export interface Source {
  bank: string;
  url: string;
  read(html: string, stores: Store[], page: (path: string) => Promise<string>): Promise<Found[]>;
}

const links = (html: string, pattern: RegExp) => [...new Set([...html.matchAll(/href="([^"]+)"/g)].map((m) => decode(m[1])).filter((l) => pattern.test(l)))];

/** Pages with one offer each: which links to follow, and where the offer's words are on such a page. */
export const linked = (pattern: RegExp, from: RegExp, to: RegExp, more: (text: string[], at: number) => Partial<Offer> = () => ({})): Source["read"] => async (html, stores, page) => {
  const out: Found[] = [];
  for (const path of links(html, pattern).filter((l) => storeIn(l.replace(/[-/]/g, " "), stores)).slice(0, MAX_DETAILS)) {
    const text = lines(await page(path)), start = text.findIndex((l) => from.test(l));
    if (start < 0) continue;
    const length = text.slice(start + 1).findIndex((l) => to.test(l));
    const words = clean(text.slice(start + 1, start + 1 + (length < 0 ? 4 : length)).filter((l) => !/^share us on/i.test(l)).join(" "));
    const t = terms(words), store = storeIn(path.replace(/[-/]/g, " "), stores)!;
    if (t) out.push({ store: store.id, ...t, text: words, untilMs: until(text, start), url: path, ...more(text, start) });
  }
  return out;
};
/** The date after "valid till", "expiry date" and the like, nearest to the offer. */
function until(text: string[], near: number): number | undefined {
  const at = text.map((l, i) => (/valid (?:till|until)|expir(?:y|es)|offer ends/i.test(l) ? i : -1)).filter((i) => i >= 0).sort((a, b) => Math.abs(a - near) - Math.abs(b - near))[0];
  return at === undefined ? undefined : dateIn(text.slice(at, at + 3).join(" "));
}

/** One page with a heading for each store (h3), in sections (h2) whose title may name the card they are for. */
export const headed = (needs: (section: string) => string | undefined = () => undefined): Source["read"] => async (html, stores) => {
  const out: Found[] = [];
  let only: string | undefined;
  for (const part of html.split(/(?=<h[23]\b)/i)) {
    const [title = "", ...rest] = lines(part);
    if (/^<h2/i.test(part)) only = needs(title);
    const store = /^<h3/i.test(part) && storeIn(title, stores), words = clean(rest.join(" ").split(/T&Cs/i)[0]), t = store && terms(words);
    if (store && t) out.push({ store: store.id, ...t, ...(only && { needs: only }), text: words, untilMs: until(rest, 0), url: "" });
  }
  return out;
};

const n = (s: string) => (/^(?:rs\.?\s*)?[\d,]+$/i.test(s) ? Number(s.replace(/[^\d]/g, "")) * 100 : NaN);

/** "excluding 21-27 Nov'26": days within the offer without it; undefined once they are over. */
function blackout(text: string, now: number): string | undefined {
  const m = /exclud\w*\s+(\d{1,2})(?:st|nd|rd|th)?\s*[-–]\s*(\d{1,2}(?:st|nd|rd|th)?\s+[A-Za-z]{3,9}\s?['’]?\s?\d{2,4})/i.exec(text);
  return m && (dateIn(m[2]) ?? Infinity) >= now ? `${m[1]}–${m[2]}` : undefined;
}

/** SBI Card's offer page: a sentence, or a table of categories with a least order and a cap, and bonuses that add up. */
export function sbiTerms(text: string[], now = Date.now()): (Terms & Pick<Offer, "bonus" | "only" | "except" | "text">)[] {
  const start = text.findIndex((l) => /^summary$/i.test(l));
  const end = text.findIndex((l, i) => i > start && /^steps to avail/i.test(l));
  if (start < 0 || end < 0) return [];
  const part = text.slice(start + 1, end), all = part.join(" ");
  const base = terms(clean(part[0]) + ".", true);
  if (!base) return [];
  const emi = /only on emi|on emi transactions only/i.test(all) || undefined;
  const gap = blackout(text.join(" "), now);
  const needs = gap ? `Not on ${gap}` : /select(?:ed)? products?|might not be eligible/i.test(all) ? SELECTED : undefined;
  const head = part.findIndex((l) => /^applicable categor/i.test(l));
  if (head < 0) return [{ ...terms(all.slice(0, 160).split(/offer valid/i)[0])!, emi, ...(needs && { needs }), text: clean(part[0]) }];
  if (!/minimum/i.test(part[head + 1] ?? "") || !/maximum/i.test(part[head + 2] ?? "")) return [];
  const rows: { category: string; min: number; cap: number }[] = [];
  const stop = part.findIndex((l, i) => i > head && /^bonus offers?$|^\*/i.test(l));
  for (let i = head + 3; i < (stop < 0 ? part.length : stop); i++) {
    const min = n(part[i]), cap = n(part[i + 1] ?? "");
    if (!Number.isNaN(min) && !Number.isNaN(cap) && Number.isNaN(n(part[i - 1]))) rows.push({ category: part[i - 1], min, cap });
  }
  const bonus = /additive/i.test(all) ? [...all.matchAll(/additional instant discount of rs\.? ?([\d,]+) on a single transaction worth rs\.? ?([\d,]+)/gi)]
    .map((m) => ({ offMinor: n(m[1]), minOrderMinor: n(m[2]) })) : [];
  const named = rows.filter((r) => !/other/i.test(r.category)).map((r) => r.category);
  return rows.map((r) => ({
    pct: base.pct, capMinor: r.cap, minOrderMinor: r.min, emi, ...(needs && { needs }), ...(bonus.length && { bonus }),
    ...(/other/i.test(r.category) ? { except: named } : { only: [r.category] }), text: clean(part[0]),
  }));
}

export const SOURCES: Source[] = [
  { bank: "SBI Card", url: "https://www.sbicard.com/en/personal/offers.page", async read(html, stores, page) {
    const out: Found[] = [];
    for (const [json] of html.matchAll(/\{"offerId":[^{}]*\}/g)) {
      let o: Record<string, unknown>;
      try {
        o = JSON.parse(json);
      } catch {
        continue;
      }
      const store = stores.find((s) => s.name.toLowerCase() === String(o.brandName).toLowerCase());
      const untilMs = dateIn(String(o.endDate).replace(/^(\d{4})-(\d\d)-(\d\d)$/, (_, y, m, d) => `${d} ${MONTHS[Number(m) - 1]} ${y}`));
      if (!store || !/discount/i.test(String(o.text)) || !/^[\w-]+\.page$/.test(String(o.offerId)) || (untilMs ?? 0) < Date.now() || out.length > MAX_DETAILS) continue;
      const path = `/en/personal/offer/${o.offerId}`;
      for (const t of sbiTerms(lines(await page(path)))) out.push({ ...t, store: store.id, untilMs, url: path });
    }
    return out;
  } },
  { bank: "Axis Bank", url: "https://www.axis.bank.in/offers", read: linked(/^\/offers\/[\w-]+-offers\/[\w-]+$/, /^about the offer$/i, /^terms & conditions/i) },
  { bank: "Kotak Bank", url: "https://www.kotak.bank.in/en/offers.html", read: linked(/\/offers\/offer-details\/\d+\/[\w-]+\.html$/, /^get directions$/i, /^offer period/i) },
  { bank: "RBL Bank", url: "https://www.rbl.bank.in/offers", read: linked(/^\/offers-and-promotions\/[\w-]+$/, /^offers and deals$/i, /^credit card$|^debit card$/i, (text, at) => {
    const expiry = text.findIndex((l, i) => i > at && /^expiry date/i.test(l)), code = text.slice(expiry + 1, expiry + 4).find((l) => /^[A-Z][A-Z0-9]{4,14}$/.test(l));
    return code ? { code } : {};
  }) },
  { bank: "HSBC", url: "https://www.hsbc.bank.in/credit-cards/offers/", read: headed((title) => {
    const card = /hsbc ([\w ]+?) credit cards? offers/i.exec(title)?.[1];
    return card && `Only for the HSBC ${card} card`;
  }) },
];
export const BANKS = SOURCES.map((s) => s.bank);

/** Reads every bank's page. One that can't be read keeps what it gave last time, until those offers end. */
export async function collect(read: Read, stores: Store[], last: Feed | null, now = Date.now(), sources = SOURCES): Promise<Feed> {
  const feed: Feed = { atMs: now, offers: [], sources: [] };
  await Promise.all(sources.map(async (s) => {
    const page = (path: string) => read(new URL(path, s.url).toString());
    let error: string | undefined, found: Offer[];
    try {
      found = (await s.read(await read(s.url), stores, page)).map(({ url, ...o }, i) => ({
        ...o, id: `${s.bank.toLowerCase().replace(/\W+/g, "-")}-${i + 1}`, bank: s.bank, source: { url: new URL(url, s.url).toString(), seenAtMs: now },
      }));
    } catch (e) {
      error = typeof e === "string" ? e : e instanceof Error ? e.message : "It couldn't be read.";
      found = last?.offers.filter((o) => o.bank === s.bank) ?? [];
    }
    found = found.filter((o) => o.untilMs === undefined || o.untilMs >= now);
    feed.offers.push(...found);
    feed.sources.push({ bank: s.bank, url: s.url, offers: found.length, ...(error && { error }) });
  }));
  const order = sources.map((s) => s.bank);
  feed.sources.sort((a, b) => order.indexOf(a.bank) - order.indexOf(b.bank));
  return feed;
}

// ── The offers a store prints on its own product page ────────────────────────────────────────────────────────────────

/** A bank named in a store's offer line. Names as the banks' cards are shown in the app. */
const BANK: [RegExp, string][] = [
  [/\bsbi\b|state bank/i, "SBI Card"], [/\bhdfc\b/i, "HDFC Bank"], [/\bicici\b/i, "ICICI Bank"], [/\baxis\b/i, "Axis Bank"], [/\bkotak\b/i, "Kotak Bank"], [/\brbl\b/i, "RBL Bank"], [/\bhsbc\b/i, "HSBC"],
  [/\bidfc\b/i, "IDFC FIRST Bank"], [/\bindusind\b/i, "IndusInd Bank"], [/\byes bank\b/i, "Yes Bank"], [/\bfederal\b/i, "Federal Bank"], [/\bau (?:small|bank)/i, "AU Bank"], [/\bone ?card\b/i, "OneCard"],
  [/\bbob ?card\b|bank of baroda/i, "Bank of Baroda"], [/\bcanara\b/i, "Canara Bank"], [/\bpnb\b/i, "PNB"], [/american express|\bamex\b/i, "American Express"],
];
/** Cards sold together with a store: their rate isn't for the bank's other cards. */
const COBRAND = /\b(flipkart|amazon pay|myntra|swiggy|tata neu|cashback)\s+(?:axis|icici|sbi|hdfc|kotak)|\b(?:axis|icici|sbi|hdfc|kotak)(?: bank)?\s+(flipkart|amazon pay|myntra|swiggy|tata neu|cashback)/i;

export function pageOffers(texts: unknown, store: StoreId, url: string, now = Date.now()): Offer[] {
  if (!Array.isArray(texts)) return [];
  const out: Offer[] = [];
  for (const raw of texts.slice(0, 30)) {
    if (typeof raw !== "string" || raw.length > 400) continue;
    const text = clean(raw), bank = BANK.find(([r]) => r.test(text))?.[1], t = bank && terms(text, true);
    if (!bank || !t || BANK.filter(([r]) => r.test(text)).length > 1) continue;
    const brand = COBRAND.exec(text), needs = brand ? `Only for the ${brand[0].trim()} card` : /\bdebit\b/i.test(text) && !/credit/i.test(text) ? "Only for debit cards" : t.needs;
    const o: Offer = { ...t, ...(needs && { needs }), id: `page-${out.length + 1}`, store, bank, text, page: url, source: { url, seenAtMs: now } };
    if (!out.some((x) => x.bank === bank && x.pct === o.pct && x.capMinor === o.capMinor && x.minOrderMinor === o.minOrderMinor && x.emi === o.emi)) out.push(o);
  }
  return out;
}
