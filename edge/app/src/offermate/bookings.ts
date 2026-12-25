// Bookings (ADR-047): what the concierge buys that nothing ships for. A flight, train, bus, room, show, table or ride is a
// product of a catalogue store with a `booking`; the shopper adds the day and how many, and from there it is bought like
// anything else: same offers, same ways to pay, same budget. The service applies the same rules (agent/Bookings.java).
import type { Booked, Booking, BookingSort, Catalog, Product, Run, When } from "./model";
import { DAY_MS, istDay } from "./dates";

/** One price is for a person, for a room for a night (two sleep in it), or for the whole ride. */
export function units(sort: BookingSort, w: When): number {
  return sort === "ride" ? 1 : sort === "stay" ? (w.nights ?? 1) * Math.ceil(w.people / 2) : w.people;
}

const IST_MS = 330 * 60_000;
/** When it leaves, starts or (a room) can be entered: the site's own time, which is India's. */
export function startsAt(b: Pick<Booking, "time">, date: string): number {
  return Date.parse(`${date}T${b.time ?? "14:00"}:00Z`) - IST_MS;
}

export const MAX_AHEAD_DAYS = 330;
export const MAX_PEOPLE = 9;
export const MAX_NIGHTS = 30;
/** Nothing is booked in the last minutes before it starts. */
export const LEAD_MS = 30 * 60_000;
/** A partner has 50 minutes to buy, and the shopper has 7 days to say something was wrong: it must start in between. */
export const PARTNER_LEAD_MS = 3 * 3_600_000;
export const PARTNER_AHEAD_DAYS = 6;

/** What is wrong with the day or the number of people; null when it can be booked. */
export function whenProblem(b: Booking, w: Partial<When>, now: number): string | null {
  if (!w.date || !/^\d{4}-\d{2}-\d{2}$/.test(w.date) || Number.isNaN(Date.parse(w.date))) return "Pick the day first.";
  if (!Number.isInteger(w.people) || w.people! < 1 || w.people! > MAX_PEOPLE) return `Book for 1 to ${MAX_PEOPLE} people at a time.`;
  if (b.sort === "stay" ? !Number.isInteger(w.nights) || w.nights! < 1 || w.nights! > MAX_NIGHTS : w.nights !== undefined) return b.sort === "stay" ? `Stay 1 to ${MAX_NIGHTS} nights.` : "Only a stay has nights.";
  const at = startsAt(b, w.date);
  if (at < now + LEAD_MS && !(b.sort === "stay" && w.date === istDay(now))) return "That one has already left or started. Pick a later one.";
  if (at > now + MAX_AHEAD_DAYS * DAY_MS) return "That day is too far ahead to book.";
  return null;
}

/** Why no buying partner can take it; null when one can. */
export function noPartner(b: Booking & When, now: number): string | null {
  if (b.sort === "train") return "Railway rules don't let anyone buy train tickets for others for a reward.";
  const at = startsAt(b, b.date);
  if (at < now + PARTNER_LEAD_MS) return "It starts too soon for someone else to buy it.";
  if (at > now + PARTNER_AHEAD_DAYS * DAY_MS) return "It is more than 6 days away. A partner's booking must take place while your money is still protected.";
  return null;
}
/** Train tickets need the traveller's own railway account, so the agents compare and the person books. */
export const selfOnly = (b: Pick<Booking, "sort">): boolean => b.sort === "train";

export const dayText = (date: string): string => new Date(`${date}T00:00:00Z`).toLocaleDateString("en-IN", { weekday: "short", day: "numeric", month: "short", timeZone: "UTC" });
export const peopleText = (n: number): string => `${n} ${n === 1 ? "person" : "people"}`;
export const nightsText = (n: number): string => `${n} ${n === 1 ? "night" : "nights"}`;
/** "2 h 15 min" */
export const takes = (minutes: number): string => [Math.floor(minutes / 60) && `${Math.floor(minutes / 60)} h`, minutes % 60 && `${minutes % 60} min`].filter(Boolean).join(" ");
export function arrives(b: Booking): string {
  if (!b.time || !b.minutes) return "";
  const [h, m] = b.time.split(":").map(Number), t = h * 60 + m + b.minutes, days = Math.floor(t / 1440);
  return `${String(Math.floor((t % 1440) / 60)).padStart(2, "0")}:${String(t % 60).padStart(2, "0")}${days ? ` +${days}` : ""}`;
}
export const whenText = (b: Booking & When): string => [dayText(b.date), b.time, b.nights && nightsText(b.nights), peopleText(b.people)].filter(Boolean).join(", ");

/** The product for this day and these people: its whole price, so offers and limits count on what is really paid. */
export function booked(p: Product, w: When): Product & { booking: Booked } {
  const booking: Booked = { ...p.booking!, date: w.date, people: w.people, ...(w.nights && { nights: w.nights }), productId: p.id };
  return { ...p, name: `${p.name}, ${whenText(booking)}`.replaceAll(":", "."), listMinor: p.listMinor * units(booking.sort, w), booking };
}

/** The catalogue's product a request is for, priced for its day and people. */
export function listing(c: Catalog, p: NonNullable<Run["product"]>): Product | undefined {
  const b = p.booking;
  if (b) return at(c.products.find((x) => x.id === b.productId), b);
  if (p.bill) { const x = c.products.find((y) => y.id === p.bill!.productId); return x && { ...x, name: p.name, listMinor: p.listMinor + (p.coupon?.offMinor ?? 0) }; }
  return c.products.find((x) => x.store === p.store && (p.url ? x.url === p.url : x.name === p.name));
}
/** The same thing at other stores, for the same day and people. */
export const elsewhere = (c: Catalog, p: Product, b?: Booked): Product[] => (p.model ? c.products.filter((x) => x.model === p.model && x.id !== p.id).map((x) => at(x, b)!) : []);
const at = (p: Product | undefined, b?: Booked) => (p && b && p.booking ? booked(p, b) : p);

/** Goods only: the shelves and comparisons never mix with bookings, whose price needs a day, or with bills, which need a number. */
export const goods = (c: Catalog): Catalog => ({ ...c, products: c.products.filter((p) => !p.booking && !p.bill) });

export const CITY_WORDS: Record<string, RegExp> = {
  Mumbai: /\b(mumbai|bombay)\b/i, Goa: /\b(goa|panaji)\b/i, Bengaluru: /\b(bengaluru|bangalore|blr)\b/i, Delhi: /\b(new delhi|delhi)\b/i,
};
const SORT_WORDS: [BookingSort | "trip", RegExp][] = [
  ["trip", /\b(trip|holiday|vacation|getaway)\b/i], ["flight", /\b(flights?|fly|flying|airfare)\b/i], ["train", /\b(trains?|railways?|irctc)\b/i], ["bus", /\b(bus|buses|volvo)\b/i],
  ["stay", /\b(hotels?|rooms?|resorts?|homestays?|stay)\b/i], ["movie", /\b(movies?|films?|cinema|show ?times?)\b/i], ["dining", /\b(dining|dine|dinner|restaurants?|brunch|table for)\b/i],
  ["ride", /\b(cabs?|taxis?|rides?|autos?|auto ?rickshaw|airport drop|airport pick ?up)\b/i],
];
/** What a person types about a trip on the home screen: what to book and whatever else they said. */
export interface Wish { sort: BookingSort | "trip"; from?: string; to?: string; date?: string; people?: number; nights?: number }

const NUMBERS: Record<string, number> = { one: 1, two: 2, three: 3, four: 4, five: 5, six: 6, seven: 7, eight: 8, nine: 9 };
const numberOf = (s: string) => NUMBERS[s.toLowerCase()] ?? Number(s);
const N = "(\\d{1,2}|one|two|three|four|five|six|seven|eight|nine)";
const WEEKDAYS = ["sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday"];
const MONTHS = ["jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"];

export function dateIn(text: string, now: number): string | undefined {
  const t = text.toLowerCase(), today = istDay(now);
  const plus = (days: number) => istDay(now + days * DAY_MS);
  if (/\b(today|tonight|this evening)\b/.test(t)) return today;
  if (/\bday after tomorrow\b/.test(t)) return plus(2);
  if (/\btomorrow\b/.test(t)) return plus(1);
  const weekday = new Date(`${today}T00:00:00Z`).getUTCDay();
  const named = /\bweekend\b/.test(t) ? 6 : WEEKDAYS.findIndex((d) => new RegExp(`\\b${d}\\b`).test(t));
  if (named >= 0) return plus((named - weekday + 7) % 7 || 7);
  const m = new RegExp(`\\b(\\d{1,2})(?:st|nd|rd|th)?\\s+(${MONTHS.join("|")})[a-z]*\\b`).exec(t) ?? undefined;
  const rev = m ? undefined : new RegExp(`\\b(${MONTHS.join("|")})[a-z]*\\s+(\\d{1,2})\\b`).exec(t) ?? undefined;
  const day = Number(m?.[1] ?? rev?.[2]), month = MONTHS.indexOf(m?.[2] ?? rev?.[1] ?? "");
  if (month < 0 || !day) return undefined;
  for (const year of [Number(today.slice(0, 4)), Number(today.slice(0, 4)) + 1]) {
    const d = new Date(Date.UTC(year, month, day));
    if (d.getUTCDate() !== day) continue;
    const s = d.toISOString().slice(0, 10);
    if (s >= today) return s;
  }
  return undefined;
}

export function readWish(text: string, now = Date.now()): Wish | null {
  const sort = SORT_WORDS.find(([, re]) => re.test(text))?.[0];
  if (!sort) return null;
  const found = Object.entries(CITY_WORDS).map(([city, re]) => ({ city, at: text.search(re) })).filter((x) => x.at >= 0).sort((a, b) => a.at - b.at);
  const said = (word: string) => found.find((f) => new RegExp(`\\b${word}\\s+$`, "i").test(text.slice(0, f.at)))?.city;
  const travels = sort === "trip" || sort === "flight" || sort === "train" || sort === "bus";
  const to = said("to") ?? (travels ? (found.length > 1 ? found.filter((f) => f.city !== said("from")).at(-1)?.city : said("from") ? undefined : found[0]?.city) : found[0]?.city);
  const from = travels ? said("from") ?? found.find((f) => f.city !== to)?.city : undefined;
  const people = new RegExp(`\\b${N}\\s+(?:people|persons?|adults?|tickets?|seats?|passengers?|of us)\\b|\\bfor\\s+${N}(?!\\s*(?:nights?|days?))\\b`, "i").exec(text);
  const nights = new RegExp(`\\b${N}[\\s-]+nights?\\b`, "i").exec(text);
  const n = people && numberOf(people[1] ?? people[2]), k = nights && numberOf(nights[1]);
  const date = dateIn(text, now);
  return { sort, ...(from && { from }), ...(to && { to }), ...(date && { date }), ...(n && n >= 1 && n <= MAX_PEOPLE && { people: n }), ...(k && k >= 1 && k <= MAX_NIGHTS && { nights: k }) };
}
