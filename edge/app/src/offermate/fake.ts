// The sample stand-in for offermate-svc: the same contract and rules, in memory, so every screen can be seen working
// without a cluster. It plays the services the real facade calls (the front door, the catalogue, the agent PSP, the
// exchange's auction and escrow, vc-mandate-svc) with fixed sample partners and the clock; nothing here moves money,
// no proof it makes is signed, and the app it feeds says it is a demo.
import {
  ApiError,
  type Address, type Allowance, type AllowanceEvent, type AllowanceRecord, type AgentStep, type Ask, type Bid, type CardRef, type Catalog, type Coupon, type CustomTable, type Deal, type Evidence,
  type Bill, type Biller, type Cashback, type Mandate, type Notice, type Offer, type Order, type OrderState, type Partner, type Product, type Profile, type Referral, type Route, type Run,
  type MandateStep, type Store, type SurfaceProof,
  type PartnerNotice, type PartnerPurchase,
} from "./model";
import { bankCard, bestOffer, discount, due, exchangeBounds, rupees, splitOf } from "./money";
import { bestWay, landed, offersFor, whyNotCoupon } from "./best";
import { decide } from "./rules";
import { daysLeft, outside, periodStart, problems as ruleProblems, total } from "./budgetRules";
import { DAY_MS, istDay, nextIstDay } from "./dates";
import { parseLink } from "./links";
import { kindOf, pageKey } from "./live";
import { booked, goods, noPartner, selfOnly, whenProblem } from "./bookings";
import { AREAS, areaOf } from "./areas";
import { accountProblem, amountProblem, billed, NO_WAIT } from "./bills";
import { BOOKABLE, BOOKING_COUPONS, BOOKING_OFFERS, HEALTH_GOODS, PAYABLES, QUICK_GOODS } from "./demoBookings";
import { LIMITS } from "./limits";
import { STORES, storeName } from "./stores";
import type { Auth, DemoPerson, OfferMateApi } from "./api";

const r = (rupees: number) => rupees * 100;

export const OFFERS = (<Offer[]>[
  { id: "o1", store: "flipkart", bank: "HDFC Bank", pct: 10, capMinor: r(5000), minOrderMinor: r(15000) },
  { id: "o2", store: "flipkart", bank: "ICICI Bank", pct: 10, capMinor: r(4500), minOrderMinor: r(10000) },
  { id: "o3", store: "flipkart", bank: "Axis Bank", pct: 10, capMinor: r(4000), minOrderMinor: r(10000) },
  { id: "o4", store: "amazon", bank: "SBI Card", pct: 10, capMinor: r(1500), minOrderMinor: r(5000) },
  { id: "o5", store: "amazon", bank: "HDFC Bank", pct: 10, capMinor: r(3000), minOrderMinor: r(10000) },
  { id: "o6", store: "amazon", bank: "Kotak Bank", pct: 10, capMinor: r(2500), minOrderMinor: r(10000) },
  { id: "o7", store: "myntra", bank: "HDFC Bank", pct: 10, capMinor: r(750), minOrderMinor: r(3500) },
  { id: "o8", store: "myntra", bank: "Axis Bank", pct: 10, capMinor: r(500), minOrderMinor: r(3000) },
  { id: "o9", store: "meesho", bank: "ICICI Bank", pct: 10, capMinor: r(250), minOrderMinor: r(999) },
  { id: "o10", store: "meesho", bank: "Axis Bank", pct: 10, capMinor: r(200), minOrderMinor: r(999) },
  { id: "o11", store: "nykaa", bank: "Kotak Bank", pct: 10, capMinor: r(300), minOrderMinor: r(1500) },
  { id: "o12", store: "croma", bank: "ICICI Bank", pct: 10, capMinor: r(3000), minOrderMinor: r(15000) },
  { id: "o18", store: "croma", bank: "SBI Card", pct: 10, capMinor: r(1500), minOrderMinor: r(10000) },
  { id: "o13", store: "jiomart", bank: "SBI Card", pct: 10, capMinor: r(1500), minOrderMinor: r(5000) },
  { id: "o14", store: "blinkit", bank: "HDFC Bank", pct: 10, capMinor: r(100), minOrderMinor: r(599) },
  { id: "o15", store: "zepto", bank: "Axis Bank", pct: 10, capMinor: r(100), minOrderMinor: r(499) },
  { id: "o16", store: "instamart", bank: "HDFC Bank", pct: 10, capMinor: r(125), minOrderMinor: r(699) },
  { id: "o17", store: "bigbasket", bank: "ICICI Bank", pct: 10, capMinor: r(150), minOrderMinor: r(999) },
  ...BOOKING_OFFERS,
]).map((x) => ({ ...x, example: true }));

/** The simulated billers of the commerce engine (services/scheme-sim/internal/billsim). */
const BILLERS: (Biller & { matches: RegExp })[] = [
  { id: "sim-electricity", name: "Sample Electricity (simulated)", category: "electricity", accountFormat: "two letters and 8 digits, e.g. EL12345678", matches: /^[A-Z]{2}[0-9]{8}$/ },
  { id: "sim-water", name: "Sample Water Board (simulated)", category: "water", accountFormat: "W and 7 digits, e.g. W1234567", matches: /^W[0-9]{7}$/ },
  { id: "sim-broadband", name: "Sample Broadband (simulated)", category: "broadband", accountFormat: "BB- and 6 digits, e.g. BB-123456", matches: /^BB-[0-9]{6}$/ },
];

export const PRODUCTS = (<Product[]>[
  { id: "p1", name: "Smartphone, 256 GB", category: "Mobiles", store: "flipkart", listMinor: r(69999), kind: "phone", model: "phone-256", rating: 4.4, ratings: 18230 },
  { id: "p2", name: "14-inch thin laptop", category: "Laptops", store: "amazon", listMinor: r(82990), kind: "laptop", model: "laptop-14", rating: 4.3, ratings: 2140 },
  { id: "p3", name: "Front-load washing machine, 8 kg", category: "Appliances", store: "flipkart", listMinor: r(32490), kind: "washer", model: "washer-8", rating: 4.2, ratings: 9310 },
  { id: "p4", name: "Noise-cancelling headphones", category: "Audio", store: "amazon", listMinor: r(24990), kind: "headphones", model: "anc-headphones", rating: 4.5, ratings: 12840 },
  { id: "p5", name: "55-inch 4K smart TV", category: "Appliances", store: "flipkart", listMinor: r(46990), kind: "tv", model: "tv-55", rating: 4.1, ratings: 7605 },
  { id: "p6", name: "Running shoes", category: "Fashion", store: "myntra", listMinor: r(8999), kind: "shoe", model: "running-shoes", rating: 4.3, ratings: 5120 },
  { id: "p7", name: "Smartwatch with GPS", category: "Wearables", store: "amazon", listMinor: r(18999), kind: "watch", model: "gps-watch", rating: 4.4, ratings: 3980 },
  { id: "p8", name: "11-inch tablet", category: "Mobiles", store: "flipkart", listMinor: r(34999), kind: "tablet", model: "tablet-11", rating: 4.3, ratings: 6420 },
  { id: "p9", name: "Cotton kurta set, pack of 3", category: "Fashion", store: "meesho", listMinor: r(2499), kind: "kurta", rating: 3.7, ratings: 860 },
  { id: "p10", name: "King-size bedsheet set", category: "Home", store: "meesho", listMinor: r(1899), kind: "home", rating: 4.0, ratings: 1530 },
  { id: "p13", name: "Smartphone, 256 GB", category: "Mobiles", store: "amazon", listMinor: r(68999), kind: "phone", model: "phone-256", rating: 4.4, ratings: 9870 },
  { id: "p14", name: "Noise-cancelling headphones", category: "Audio", store: "flipkart", listMinor: r(25490), kind: "headphones", model: "anc-headphones", rating: 4.4, ratings: 4410 },
  { id: "p15", name: "Running shoes", category: "Fashion", store: "amazon", listMinor: r(8799), kind: "shoe", model: "running-shoes", rating: 4.2, ratings: 1905 },
  { id: "p16", name: "Bass headphones with mic", category: "Audio", store: "meesho", listMinor: r(1499), kind: "headphones", rating: 4.9, ratings: 7 },
  { id: "p17", name: "Studio headphones, wired", category: "Audio", store: "amazon", listMinor: r(6990), kind: "headphones", rating: 4.6, ratings: 3275 },
  { id: "p18", name: "55-inch 4K smart TV", category: "Appliances", store: "croma", listMinor: r(47490), kind: "tv", model: "tv-55", rating: 4.2, ratings: 1180 },
  { id: "p19", name: "14-inch thin laptop", category: "Laptops", store: "croma", listMinor: r(83490), kind: "laptop", model: "laptop-14", rating: 4.4, ratings: 640 },
  { id: "p21", name: "Air purifier with HEPA filter", category: "Appliances", store: "croma", listMinor: r(17990), kind: "other", rating: 4.4, ratings: 2260 },
  { id: "p20", name: "Front-load washing machine, 8 kg", category: "Appliances", store: "jiomart", listMinor: r(32990), kind: "washer", model: "washer-8", rating: 4.1, ratings: 870 },
  ...QUICK_GOODS, ...HEALTH_GOODS, ...PAYABLES, ...BOOKABLE,
]).map((x) => ({ ...x, example: true }));

const SHELF = (() => {
  const goods = PRODUCTS.filter((p) => areaOf(p) === "shopping");
  const others = AREAS.filter((a) => a.id !== "shopping").map((a) => PRODUCTS.filter((p) => areaOf(p) === a.id && !p.bill?.open && (!p.booking || p.booking.sort !== "train")));
  const mixed = Array.from({ length: 6 }, (_, i) => others.map((l) => l[(i * 7) % (l.length || 1)])).flat().filter(Boolean);
  return Array.from({ length: Math.max(goods.length, mixed.length) }, (_, i) => [goods[i % goods.length], mixed[i % mixed.length]]).flat();
})();

/** The sample store whose checkout wants the shopper's own code, to show where the agent stops. */
const ASKS_FOR_A_CODE = new Set(["croma"]);

export const COUPONS = (<Coupon[]>[
  { id: "c1", store: "flipkart", code: "AUDIO1500", capMinor: r(1500), minOrderMinor: r(15000), category: "Audio", withBankOffer: true },
  { id: "c4", store: "flipkart", code: "FIRST10", pct: 10, capMinor: r(500), minOrderMinor: r(1000), withBankOffer: false },
  { id: "c5", store: "flipkart", code: "BIG5000", capMinor: r(5000), minOrderMinor: r(100000), withBankOffer: true },
  { id: "c6", store: "flipkart", code: "STYLE300", capMinor: r(300), minOrderMinor: r(1500), category: "Fashion", withBankOffer: true },
  { id: "c2", store: "amazon", code: "FIRST5", pct: 5, capMinor: r(400), minOrderMinor: r(2000), withBankOffer: false },
  { id: "c3", store: "myntra", code: "RUN300", capMinor: r(300), minOrderMinor: r(4000), category: "Fashion", withBankOffer: true },
  ...BOOKING_COUPONS,
]).map((x) => ({ ...x, example: true }));
/** Real prices and offers known to the phone (live.ts); the example products never mix with them. */
export interface LiveData {
  products(): Product[];
  offers(): Offer[];
  emi(): boolean;
}

/** Cards the sample agent PSP "enrols", in turn (the real one takes the card on its own consent page). */
const CARD_POOL: Omit<CardRef, "ref">[] = [
  { bank: "Axis Bank", network: "Visa", last4: "4417" },
  { bank: "HDFC Bank", network: "Mastercard", last4: "0921" },
  { bank: "ICICI Bank", network: "RuPay", last4: "3306" },
  { bank: "SBI Card", network: "Visa", last4: "7742" },
];

/** Other buying partners at the sample exchange: reputation, how fast they answer, and how hard they bid. */
const PARTNERS = [
  { nodeRef: 12, reputation: 0.97, latencyMs: 90, askShare: 0.7, tier: "ESTABLISHED" as const },
  { nodeRef: 31, reputation: 0.91, latencyMs: 140, askShare: 0.62, tier: "ESTABLISHED" as const },
  { nodeRef: 7, reputation: 0.88, latencyMs: 60, askShare: 0.78, tier: "ESTABLISHED" as const },
  { nodeRef: 44, reputation: 0.5, latencyMs: 210, askShare: 0.55, tier: "COLD_START" as const },
];

/** fr01-buy's numbers (verticals/fr01-buy/vertical.yaml). */
const WEIGHTS = { price: 0.6, reputation: 0.25, latency: 0.15 };
const DEPOSIT_BPS = 500;
/** The sample's copy of offermate-svc's notice (Partners.NOTICE). */
export const PARTNER_NOTICE: PartnerNotice = {
  version: "2026-12-26.7",
  points: [
    "Your bank decides how your card may be used. Many card terms allow personal use only, and some offers exclude buying for others. Your bank may block the card, or take back rewards and discounts.",
    "The shop's bill is in your name, because your card pays. You may be asked for it if the shopper needs a repair or a return.",
    "What you earn may be taxable, and tax may be deducted before it is paid to you. Large card spending is reported to the tax department, so keep records of these orders.",
    "You are repaid only after delivery and the 7-day dispute window; for a recharge or a bill, one day after the biller confirms it. If the shopper asks to return it, you wait up to 14 more days for the shop to confirm. If they prove they sent it back and the shop still says nothing, we may refund them; you then claim your money back from the shop or your bank. Your card bill may fall due before that, and it stays yours to pay.",
    "Some stores only take a payment from the cardholder in person. You then get 30 minutes to start the order on your own phone, see the shopper's name, address and phone number for that order only, and confirm the payment to your bank yourself. Use them for nothing else.",
    "If your card is declined on an order you won, or you don't buy one you were asked to, part of your deposit goes to the partner who buys it instead, or to the shopper if nobody does. The rest comes back when your card budget has ended and none of your orders is waiting.",
  ],
};
const SLASH_ISO51_BPS = 200;
/** What dropping an order costs of its price, and how long a partner has to start and then to buy, as on the exchange. */
const SLASH_BPS = 50;
const ANSWER_MS = 30 * 60_000;
const BUY_MS = 20 * 60_000;
const RETURN_WINDOW_MS = 10 * 86_400_000;
/** A recharge or a bill has nothing to return: one day after the biller confirms it (settlement.areas, ADR-052). */
const BILL_WINDOW_MS = 86_400_000;
/** How long the store has to confirm a return, as on the exchange. */
const RETURN_CONFIRM_MS = 14 * 86_400_000;

/** How long each step takes in the sample (ms): long enough to watch, short enough to wait for. */
export const STEP_MS = 4_000;
export const AUCTION_MS = 1_200;
/** A partner's sample agent wins at most AWARDS_PER_DAY orders per IST day, one per AWARD_MS. */
export const AWARD_MS = 9_000;
const AWARDS_PER_DAY = 3;
const DAY = DAY_MS;
const CITIES = ["Bengaluru", "Pune", "Hyderabad", "Chennai", "Mumbai"];

const OTHER_PACKS: [RegExp, string][] = [
  [/\b(loans?|emi|credit line)\b/i, "Loans"],
  [/\b(mutual funds?|invest\w*|sip|stocks?|gold)\b/i, "Investments"],
  [/\b(insurance|policy)\b/i, "Insurance"],
];

/** Who the demo app is filled in for. Nothing here belongs to anyone. */
export const SAMPLE_PERSON: DemoPerson = {
  name: "Asha Verma", phone: "9876543210", code: "482913", upi: "asha@samplebank",
  address: { label: "Home", line: "12, Example Street", city: "Mumbai", pincode: "400001" },
  accounts: { mobile: "9876543210", dth: "1029384756", broadband: "BB-120417", electricity: "EL12345678", gas: "7004512", water: "W1050931" },
  billMinor: r(1840),
};

export interface SampleOptions {
  /** Fills the demo in for this person: a home address and a card from the first sign-in, and every form. */
  me?: DemoPerson;
  now?: () => number;
  /** Start signed in as this person (tests). */
  signedIn?: Partial<Profile>;
  /** Where the demo app remembers itself between starts (the phone's own storage). */
  storage?: Pick<Storage, "getItem" | "setItem" | "removeItem">;
  /** How long the shopper can step in before the agent buys inside the budget; none: it goes on at once. */
  choiceMs?: number;
  /** The person approves on the card's page (demo.ts); without it, looking again stands in for that. */
  interactive?: boolean;
  live?: LiveData;
}

interface PartnerMandate extends Mandate {
  createdAtMs: number;
  nextAwardAtMs: number;
  inflight: { aMinor: number; releaseAtMs: number }[];
  perDay: Record<string, number>;
  seq: number;
  rules?: CustomTable;
  /** The one order of this mandate the demo has the partner buy themselves, and what it earns. */
  asked?: { purchase: PartnerPurchase; yieldMinor: number; to: NonNullable<PartnerPurchase["address"]>; done?: boolean };
}

/** A sample digest as long as a real one (not cryptographic: the sample's chain says so). */
function digest(text: string): string {
  let out = "";
  for (let seed = 0; seed < 6; seed++) {
    let h = 0x811c9dc5 ^ seed;
    for (let i = 0; i < text.length; i++) h = Math.imul(h ^ text.charCodeAt(i), 0x01000193);
    out += (h >>> 0).toString(16).padStart(8, "0");
  }
  return out.slice(0, 43);
}

export function sampleApi(opts: SampleOptions = {}): OfferMateApi {
  const now = opts.now ?? Date.now;
  let seq = 100;
  const id = (p: string) => `${p}-${++seq}`;
  const emi = () => opts.live?.emi() ?? false;
  const catalog = (): Catalog => ({
    stores: STORES, offers: [...(opts.live?.offers() ?? []), ...OFFERS], products: [...(opts.live?.products() ?? []), ...PRODUCTS], coupons: COUPONS, emi: emi(), sample: true,
  });
  let session = !!opts.signedIn;
  let profile: Profile = { name: "", phoneMasked: "", devCluster: true, ...opts.signedIn };
  const addresses: Address[] = [];
  const cards: CardRef[] = [];
  let allowance: Allowance | null = null;
  const drafts = new Map<string, { perOrderMaxMinor: number; monthlyMaxMinor: number; expiresAtMs: number; budget?: Allowance["budget"] }>();
  const runs: Run[] = [];
  /** Purchases the agent prepared and the phone has not yet confirmed: run → what the closed mandate binds. */
  const prepared = new Map<string, { addressId: string; cardRef: string; digest: string; expiresAtMs: number }>();
  const auctionsAt = new Map<string, number>();
  const orders: Order[] = [];
  /** Card pages the person has approved (interactive). */
  const approved = new Set<string>();
  const notices: Notice[] = [];
  const kycRequests = new Set<string>();
  const bills: (Bill & { number: string; asked?: number })[] = [];
  const partner: Omit<Partner, "mandates" | "notice"> & { mandates: PartnerMandate[] } = {
    kyc: { verified: false, claims: [] }, tier: "COLD_START", verifiedDeliveries: 0, mandates: [], activity: [],
  };
  let auctionSeq = 7000;

  const auth: Auth = {
    kind: "sample",
    session: async () => session,
    async signIn(phone?: string, code?: string) {
      if (!phone || !/^[6-9]\d{9}$/.test(phone)) throw new ApiError(422, "Enter a 10-digit Indian mobile number.");
      if (!code || !/^\d{6}$/.test(code)) throw new ApiError(422, "Enter the 6-digit code.");
      session = true;
      profile = { ...profile, phoneMasked: `+91 ${phone.slice(0, 2)}•••••${phone.slice(-3)}` };
      if (opts.me && !addresses.length) addresses.push({ ...opts.me.address, name: opts.me.name, phone, id: id("a"), isDefault: true });
      if (opts.me && !cards.length) cards.push({ ...CARD_POOL.find((c) => c.bank === "SBI Card")!, ref: id("card") });
    },
    signOut: async () => { session = false; },
  };

  const need = () => { if (!session) throw new ApiError(401, "Please sign in again."); };
  const copy = <T>(v: T): T => structuredClone(v);
  const notify = (text: string, at = now()) => { notices.unshift({ id: id("n"), text, atMs: at, read: false }); };
  const step = (service: string, title: string, detail: string, facts?: [string, string][], ok = true, at = now()): AgentStep =>
    ({ id: id("s"), service, title, detail, ok, atMs: at, facts });
  const findRun = (rid: string) => {
    const run = runs.find((x) => x.id === rid);
    if (!run) throw new ApiError(404, "We couldn't find that request.");
    return run;
  };
  const findOrder = (oid: string) => {
    const o = orders.find((x) => x.id === oid);
    if (!o) throw new ApiError(404, "We couldn't find that order.");
    return o;
  };
  /** What each allowance signed here went through; the last entry's allowance is `allowance`. */
  const signed: { allowance: Allowance; signedAtMs: number; totalMaxMinor: number; events: AllowanceEvent[] }[] = [];
  const event = (kind: AllowanceEvent["kind"]) => signed[signed.length - 1]?.events.push({ atMs: now(), kind });
  const paused = () => allowance?.status === "PAUSED" && allowance.expiresAtMs > now();
  const ended = () => new ApiError(paused() ? 409 : 403, paused() ? "Your budget is paused. Resume it to go on." : "Your budget has ended. Set a new one in Account.");
  const activeAllowance = () => (allowance && allowance.status === "ACTIVE" && allowance.expiresAtMs > now() ? allowance : null);
  const requireProof = (p: SurfaceProof | undefined, action: string, subject: string) => {
    if (!p || p.action !== action || p.subject !== subject || !p.eventJws || !p.deviceEat) throw new ApiError(403, "This needs your approval on your phone.");
  };

  // ── the shopper's agent ──────────────────────────────────────────────────────────────────────────────────────────

  /** What the ask is about: a catalogue product, a linked product, another pack, or nothing we found. */
  function understand(a: Ask): { product: NonNullable<Run["product"]>; category: string } | { other: string } | { none: string } {
    if ("productId" in a) {
      const p = catalog().products.find((x) => x.id === a.productId);
      if (!p) throw new ApiError(404, "That product isn't in the catalogue any more.");
      if (p.booking) {
        const wrong = whenProblem(p.booking, a, now());
        if (wrong) throw new ApiError(422, wrong);
        if (selfOnly(p.booking)) throw new ApiError(422, "Train tickets need your own railway account, so you book them yourself. Your agent finds the best price and the card to use.");
        const b = booked(p, { date: a.date!, people: a.people!, nights: a.nights });
        return { product: { name: b.name, store: b.store, kind: b.kind, listMinor: b.listMinor, booking: b.booking, ...(b.example && { example: true }) }, category: b.category };
      }
      if (a.date || a.people || a.nights) throw new ApiError(422, "Only a booking has a day and people.");
      if (p.bill) {
        const wrong = accountProblem(p.bill, a.account ?? "") ?? amountProblem(p.bill, a.amountMinor);
        if (wrong) throw new ApiError(422, wrong);
        if (a.maxPayMinor !== undefined) throw new ApiError(422, NO_WAIT);
        const b = billed(p, a.account!, a.amountMinor);
        return { product: { name: b.name, store: b.store, kind: b.kind, listMinor: b.listMinor, bill: b.bill, ...(b.example && { example: true }) }, category: b.category };
      }
      if (a.account !== undefined || a.amountMinor !== undefined) throw new ApiError(422, "Only a recharge or bill has a number.");
      return { product: { name: p.name, store: p.store, kind: p.kind, listMinor: p.listMinor, ...(p.deliveryMinor !== undefined && { deliveryMinor: p.deliveryMinor }), ...(p.url && { url: p.url }), ...(p.example && { example: true }) }, category: p.category };
    }
    if ("link" in a) {
      const l = parseLink(a.link, STORES);
      if (!l) throw new ApiError(422, "That isn't a product link from a store OfferMate supports.");
      if (!Number.isSafeInteger(a.listMinor) || a.listMinor < 100 || a.listMinor > r(10_00_000)) throw new ApiError(422, "Enter the price the store shows.");
      const title = a.title.trim().slice(0, 80) || l.title || "Product from your link";
      return { product: { name: title, store: l.store, kind: opts.live ? kindOf(title).kind : "other", listMinor: a.listMinor, ...(a.deliveryMinor !== undefined && { deliveryMinor: a.deliveryMinor }), url: opts.live ? pageKey(l.url) : l.url, ...(!opts.live && { example: true }) }, category: opts.live ? kindOf(title).category : "Other" };
    }
    const text = a.text.trim();
    if (text.length < 2 || text.length > 300) throw new ApiError(422, "Tell your agent what you'd like to buy.");
    for (const [re, name] of OTHER_PACKS) if (re.test(text)) return { other: name };
    const words = text.toLowerCase().split(/[^\p{L}\p{N}]+/u).filter((w) => w.length >= 3);
    let best: Product | null = null;
    let bestScore = 0;
    for (const p of goods(catalog()).products) {
      const hay = `${p.name} ${p.category} ${p.kind}`.toLowerCase();
      const score = words.filter((w) => hay.includes(w) || hay.includes(w.replace(/s$/, ""))).length;
      if (score > bestScore) { best = p; bestScore = score; }
    }
    if (!best) return { none: "I couldn't find that in the catalogue. Paste the product's link from the store, with the price you see." };
    if (best.model) {
      const c = catalog(), all = c.products.filter((p) => p.model === best!.model), only = activeAllowance()?.budget?.rules?.stores;
      const allowed = only ? all.filter((p) => only.includes(p.store)) : [];   // the budget's stores first, when one of them has it
      const same = (allowed.length ? allowed : all).map((p) => bestWay(p, c, cards.map((x) => x.bank)));
      best = same.reduce((x, y) => (landed(y) < landed(x) ? y : x)).product;
    }
    return { product: { name: best.name, store: best.store, kind: best.kind, listMinor: best.listMinor, ...(best.deliveryMinor !== undefined && { deliveryMinor: best.deliveryMinor }), ...(best.url && { url: best.url }), ...(best.example && { example: true }) }, category: best.category };
  }

  // ── the budget: inside it the agent goes on by itself ──────────────────────────────────────────────────────────────

  const autoRuns = new Set<string>();
  /** Requests that wait for a price: what they are for and since when. The sample's price falls after a few seconds. */
  const waiting = new Map<string, { category: string; since: number }>();
  const PRICE_FALLS_AFTER_MS = 6_000;

  const withdrawals: Cashback["withdrawals"] = [];
  const visits: (Omit<Referral, "state"> & { listMinor?: number })[] = [];
  /** The sample store reports an order after a few seconds, and confirms it a little later where it gives cashback. */
  const PAYS_BACK = new Set(STORES.filter((s) => s.cashback).map((s) => s.id));
  const visitState = (v: { store: string; atMs: number }) => (now() - v.atMs > 20_000 && PAYS_BACK.has(v.store) ? "CONFIRMED" : now() - v.atMs > 6_000 ? "PENDING" : "OPENED");

  /** A coupon the store takes together with a bank offer comes off first, when that is the cheapest way. */
  function useCoupon(run: Run, category: string) {
    const p = run.product!;
    const w = bestWay({ ...p, id: "", category }, catalog(), cards.map((c) => c.bank));
    const used = w.offer && w.coupon?.code;
    const all = COUPONS.filter((c) => c.store === p.store && !!c.example === !!p.example).sort((a, b) => Number(b.code === used) - Number(a.code === used));
    if (all.length) {
      run.steps.push(step("Catalogue", `Checked ${all.length} ${all.length === 1 ? "coupon" : "coupons"} of ${storeName(p.store)}`, used ? `${used} with a bank offer comes out cheapest.` : "None of them makes the cheapest way cheaper.",
        all.slice(0, 6).map((c): [string, string] => [c.code, c.code === used ? "used" : whyNotCoupon(c, p.listMinor, category)]), !!used));
    }
    if (!w.coupon || !w.offer) return;
    run.product = { ...p, listMinor: p.listMinor - w.couponMinor, coupon: { code: w.coupon.code, offMinor: w.couponMinor } };
    run.steps.push(step("Catalogue", `Coupon ${w.coupon.code} applied`, `${storeName(p.store)} takes it together with a bank offer: ${rupees(p.listMinor)} becomes ${rupees(run.product.listMinor)}.`,
      [["Coupon", `−${rupees(w.couponMinor)}`]]));
  }

  /** Plans a request; one that waits for a lower price than it costs now is WAITING. */
  function plan(run: Run, category: string, allow: Allowance) {
    useCoupon(run, category);
    propose(run, category, allow);
    if (run.watch && (run.state === "NO_DEAL" || run.state === "CHOOSE")) {
      const max = run.watch.maxPayMinor, least = run.routes[0]?.payAtMostMinor;
      const fits = least !== undefined && least <= max;
      if (least !== undefined) run.steps.push(step("Agent", "Compared it with your price", fits ? `You'd pay at most ${rupees(least)}, within the ${rupees(max)} you set.`
        : `You'd pay up to ${rupees(least)} now; you want to pay at most ${rupees(max)}.`, undefined, fits));
      if (!fits) {
        waiting.set(run.id, { category, since: now() });
        const { coupon, ...plain } = run.product!;           // the next look decides on a coupon again
        run.product = { ...plain, listMinor: plain.listMinor + (coupon?.offMinor ?? 0) };
        Object.assign(run, { state: "WAITING", routes: [], recommended: undefined, note: undefined });
        return;
      }
      run.routes = run.routes.filter((rt) => rt.payAtMostMinor <= max);
    }
    goAhead(run, allow);
  }

  /** The sample's stand-in for a price that falls: once, to where the shopper's price is reached (half off at most). */
  function settleWait(run: Run) {
    const w = waiting.get(run.id);
    if (!w || run.state !== "WAITING" || now() - w.since < PRICE_FALLS_AFTER_MS || paused()) return;
    const p = run.product!, offers = offersFor({ ...p, category: w.category }, catalog().offers, emi(), now());
    run.watch!.checkedAtMs = now();
    for (let pct = 95; pct >= 50; pct -= 5) {
      const list = Math.round((p.listMinor * pct) / 100);
      if (!offers.some((o) => (exchangeBounds(o, list)?.payAtMostMinor ?? Infinity) + (p.deliveryMinor ?? 0) <= run.watch!.maxPayMinor)) continue;
      waiting.delete(run.id);
      const allow = activeAllowance();
      run.product = { ...p, listMinor: list };
      run.steps = [step("Catalogue", "The price came down", `${p.name} is ${rupees(list)} now, from ${rupees(p.listMinor)}.`)];
      if (!allow) {
        run.state = "NEEDS_ALLOWANCE";
        run.note = "Your budget ended while your agent waited. Set a new one to go on.";
      } else plan(run, w.category, allow);
      if ((run.state as Run["state"]) === "CHOOSE") notify(`${p.name} is at the price you wanted. Open your agent to buy it.`);
      return;
    }
    w.since = now();
  }

  /** The cheapest route the budget covers, or null when the shopper decides. */
  const covered = (run: Run, allow: Allowance): Route | null => run.routes.find((rt) => whyNot(run, allow, rt) === null) ?? null;

  /** What the budget's rules look at besides the route: the product's kind and rating, and each order's budget. */
  const found = new Map<string, { category: string; rating?: number }>();
  const boughtUnder = new Map<string, string>();
  function boughtInPeriod(allow: Allowance): number {
    const often = allow.budget?.rules?.often;
    if (!often) return 0;
    const from = periodStart(often.every, now());
    return orders.filter((o) => boughtUnder.get(o.id) === allow.mandateId && o.createdAtMs >= from && o.state !== "FAILED").length;
  }

  /** Why the budget doesn't cover this way to buy, for the shopper; null when it does. */
  function whyNot(run: Run, allow: Allowance, rt: Route): string | null {
    const b = allow.budget;
    if (!b || b.cardStatus !== "ACTIVE") return "your card hasn't approved it";
    if (rt.saveAtLeastMinor < b.minSaveMinor) return `it saves less than ${rupees(b.minSaveMinor)}`;
    if (rt.kind !== "exchange" && rt.card?.ref !== b.cardRef) return "it uses another card";
    const p = run.product!, f = found.get(run.id);
    return outside(b.rules, { store: p.store, category: f?.category ?? "Other", name: p.name, rating: f?.rating, payMinor: rt.payAtMostMinor }, boughtInPeriod(allow), now());
  }

  function cardSaysYes(a: Allowance) {
    if (a.budget?.cardStatus !== "WAITING") return;
    a.budget = { ...a.budget, cardStatus: "ACTIVE", approvalUrl: null };
    event("CARD_APPROVED");
  }

  function pauseTo(to: "PAUSED" | "ACTIVE", mandateId: string, proof: SurfaceProof): Allowance {
    need();
    if (!allowance || allowance.mandateId !== mandateId) throw new ApiError(404, "We couldn't find that budget.");
    if (allowance.status === "REVOKED" || allowance.expiresAtMs <= now()) throw new ApiError(409, "This budget has ended. Set a new one.");
    if (allowance.status === to) return copy(allowance);
    requireProof(proof, to === "PAUSED" ? "pause" : "resume", mandateId);
    allowance.status = to;
    event(to === "PAUSED" ? "PAUSED" : "RESUMED");
    notify(to === "PAUSED" ? "Your budget is paused. Your agents buy nothing until you resume it." : "Your budget is on again. Your agents can buy inside it.");
    return copy(allowance);
  }

  function goAhead(run: Run, allow: Allowance) {
    if (run.state !== "CHOOSE" || !allow.budget) return;
    const rt = covered(run, allow);
    if (!rt) {
      run.steps.push(step("Agent", "Needs your choice", allow.budget.cardStatus !== "ACTIVE" ? "Your card hasn't approved the budget, so you approve this one yourself."
        : `It isn't covered by your budget (${whyNot(run, allow, run.routes[0]!)}), so you decide.`, undefined, false));
      return;
    }
    run.recommended = rt.id;
    if (opts.choiceMs && !run.watch) {
      run.goesAtMs = now() + opts.choiceMs;
      return;
    }
    goInBudget(run, rt);
  }

  /** The shopper's time to step in is over: the budget is checked again, then the agent goes on. */
  function settleChoice(run: Run) {
    if (run.state !== "CHOOSE" || !run.goesAtMs || now() < run.goesAtMs) return;
    delete run.goesAtMs;
    const allow = activeAllowance(), rt = allow && covered(run, allow);
    if (rt) goInBudget(run, rt);
  }

  function goInBudget(run: Run, rt: Route) {
    autoRuns.add(run.id);
    run.steps.push(step("Agent", "Inside your budget", "You approved this budget, so your agent goes ahead and buys it. You'll get a notice."));
    take(run, rt);
    if (rt.kind === "own-card") buyInBudget(run);              // no auction to wait for
  }

  /** Buys with the budget's address and card; what it can't, waits for the shopper. */
  function buyInBudget(run: Run) {
    if (!autoRuns.delete(run.id)) return;
    const b = activeAllowance()?.budget;
    try {
      if (!b) throw new ApiError(409, "Your budget changed. Please ask again.");
      place(run, b.addressId, b.cardRef, true);
    } catch (e) {
      const why = e instanceof ApiError ? e.message : "Please review it.";
      run.steps.push(step("Agent", "Your agent needs you", why, undefined, false));
      notify(`${run.product!.name} needs you: ${why}`);
    }
  }

  /** The way to buy is taken: the auction opens, or your own card is ready. */
  function take(run: Run, rt: Route) {
    run.chosen = rt.id;
    if (rt.kind === "own-card") {
      run.steps.push(step("Agent PSP", `Ready to pay with your ${bankCard(rt.card!.bank)}`, autoRuns.has(run.id) ? `${rupees(rt.payAtMostMinor)}, which your card already approved with your budget.`
        : `${rupees(rt.payAtMostMinor)} for this one order, once you approve with your passkey.`, [["Card", `${rt.card!.network} •• ${rt.card!.last4}`]]));
      run.state = "APPROVE";
    } else {
      auctionsAt.set(run.id, now());
      run.steps.push(step("Exchange", "Asked buying partners", `Partners holding ${rt.offer.bank} cards bid ${rupees(rt.maxYieldMinor)} at most, so you pay ${rupees(rt.payAtMostMinor)} at most.`,
        [["Most you pay", rupees(rt.payAtMostMinor)]]));
      run.state = "AUCTION";
    }
  }

  const inBudgetOrders = new Set<string>();

  /** One purchase, checked against the allowance: the hold or the card mandate, and the address to whoever buys. */
  const holdOf = (o: Order) => ({ heldMinor: o.split.bMinor, releasedMinor: 0, refundedMinor: 0, state: "AUTHORISED" as const });

  function place(run: Run, addressId: string, cardRef: string, inBudget: boolean): Order {
    const allow = activeAllowance();
    if (!allow) throw ended();
    const addr = addresses.find((a) => a.id === addressId);
    const card = cards.find((c) => c.ref === cardRef);
    if (!addr || !card) throw new ApiError(409, "Your address or card changed. Please approve again.");
    const rt = run.routes.find((x) => x.id === run.chosen)!;
    const split = rt.kind === "exchange" ? run.deal!.award!.split : splitOf(due(run.product!), rt.discountMinor, 0, 0);
    if (split.bMinor > allow.perOrderMaxMinor || allow.spentMinor + split.bMinor > allow.monthlyMaxMinor) throw new ApiError(403, "This would go over your budget.");
    allow.spentMinor += split.bMinor;
    run.steps.push(step("Mandates", inBudget ? "Checked against your budget" : "Checked your approval", "The amount, the item and the card match what you approved.", [["Amount", rupees(split.bMinor)]]));
    const at = now();
    const p = run.product!;
    const order: Order = {
      id: id("ord"), route: rt.kind, product: { name: p.name, store: p.store, kind: p.kind, coupon: p.coupon, deliveryMinor: p.deliveryMinor, booking: p.booking, bill: p.bill }, bank: rt.offer.bank, split,
      state: "HELD", attempts: [], slashedMinor: 0,
      deliverTo: { name: addr.name, city: addr.city, pincode: addr.pincode }, events: [], createdAtMs: at,
    };
    boughtUnder.set(order.id, allow.mandateId);
    if (rt.kind === "exchange") {
      const deal = run.deal!;
      order.auctionId = deal.auctionId;
      // every other sample order shows the failover: the winner's card is declined and the first backup buys
      const failover = orders.filter((o) => o.route === "exchange").length % 2 === 1 && deal.bids.length > 1;
      order.attempts = failover
        ? [{ nodeRef: deal.bids[0].nodeRef, responseCode: "51" }, { nodeRef: deal.bids[1].nodeRef, responseCode: "00" }]
        : [{ nodeRef: deal.bids[0].nodeRef, responseCode: "00" }];
      if (inBudget) {
        order.hold = holdOf(order);
        order.events.push({ state: "HELD", atMs: at, note: `${rupees(split.bMinor)} held on your ${bankCard(card.bank)}; your ${p.booking ? "name and phone number" : p.bill ? "number for this bill" : "address"} went to partner #${deal.bids[0].nodeRef} only` });
        run.steps.push(step("Escrow", "Card hold placed", `${rupees(split.bMinor)} held on your ${bankCard(card.bank)} ending ${card.last4}, charged when the shop takes payment.`));
      } else order.events.push({ state: "HELD", atMs: at, note: `You approved it on your phone. Next, your ${bankCard(card.bank)} approves the hold of ${rupees(split.bMinor)}` });
    } else {
      order.events.push({ state: "HELD", atMs: at, note: inBudget ? `Inside the budget you approved, so your agent pays with your ${bankCard(card.bank)}` : `Your agent asked your ${bankCard(card.bank)} to approve ${rupees(split.bMinor)} for this one order` });
    }
    if (inBudget) inBudgetOrders.add(order.id);
    orders.unshift(order);
    run.orderId = order.id;
    run.state = "DONE";
    notify(inBudget ? `Your agent is buying ${p.name} for ${rupees(split.bMinor)}, inside your budget.` : `Approved: your agent is getting your ${p.name}.`, at);
    return order;
  }

  /** Offers, own cards and the allowance: the routes the shopper can choose from, cheapest first. */
  function propose(run: Run, category: string, allow: Allowance) {
    const p = run.product!;
    const alone = p.booking && noPartner(p.booking, now());
    const offers = offersFor({ ...p, category }, catalog().offers, emi(), now()).filter((o) => discount(o, p.listMinor) > 0);
    run.steps.push(step("Catalogue", offers.length ? `${offers.length} bank offer${offers.length > 1 ? "s" : ""} on ${storeName(p.store)}` : `No bank offer applies on ${storeName(p.store)}`,
      `${p.name} at ${rupees(p.listMinor)} (${category}).`, offers.map((o): [string, string] => [o.bank, `saves ${rupees(discount(o, p.listMinor))}`]), offers.length > 0));
    if (!offers.length) {
      run.state = "NO_DEAL";
      run.note = p.example ? "No bank offer applies at this price, so there's nothing to save." : "No offer we can be sure of applies at this price today. You can still buy it at the store, or see the offers worth checking on the product's page.";
      return;
    }
    const routes: Route[] = [];
    // the agent pays itself only at a store that takes it, for a product the store's checkout knows (the service's rule)
    const st = STORES.find((s) => s.id === p.store);
    const listed = !!p.booking || !!p.bill || catalog().products.some((x) => x.store === p.store && x.name === p.name);
    const mine = listed && (st?.ucp || st?.agentPays) ? cards.filter((c) => offers.some((o) => o.bank === c.bank)) : [];
    for (const c of mine) {
      const o = bestOffer(offers.filter((x) => x.bank === c.bank), p.listMinor)!;
      const d = discount(o, p.listMinor);
      routes.push({ kind: "own-card", id: id("rt"), offer: o, card: c, discountMinor: d, feeMinor: 0, maxYieldMinor: 0, payAtMostMinor: due(p) - d, saveAtLeastMinor: d });
    }
    run.steps.push(step("Agent PSP", mine.length ? `Your ${mine.map((c) => c.bank).join(", ")} card can take an offer` : "None of your cards has these offers",
      mine.length ? "Your agent can pay with your own card after you approve with your passkey." : alone ? alone : "Buying partners who hold these cards can buy it for you."));
    const best = bestOffer(offers.filter((o) => !o.emi && !mine.some((c) => c.bank === o.bank)), p.listMinor);
    const bounds = best && exchangeBounds(best, p.listMinor);
    if (best && bounds && !alone) routes.push({ kind: "exchange", id: id("rt"), offer: best, ...bounds, payAtMostMinor: bounds.payAtMostMinor + (p.deliveryMinor ?? 0) });
    if (!routes.length) {
      run.state = "NO_DEAL";
      run.note = alone ? `${alone} Add a card with an offer here, or book it yourself at ${storeName(p.store)}.` : "The bank offers here save too little to share with a buying partner.";
      return;
    }
    const within = routes.filter((rt) => rt.payAtMostMinor <= allow.perOrderMaxMinor);
    run.steps.push(step("Mandates", within.length ? "Inside your limit" : "Over your limit",
      `Your agent may spend up to ${rupees(allow.perOrderMaxMinor)} an order.`, undefined, within.length > 0));
    if (!within.length) {
      run.state = "NEEDS_ALLOWANCE";
      run.note = `This costs more than your agent may spend on one order (${rupees(allow.perOrderMaxMinor)}). Raise your budget to go ahead.`;
      return;
    }
    within.sort((x, y) => x.payAtMostMinor - y.payAtMostMinor || (x.kind === "own-card" ? -1 : 0) - (y.kind === "own-card" ? -1 : 0));
    run.routes = within;
    run.recommended = within[0].id;
    run.state = "CHOOSE";
  }

  /** The half-second batch auction at the sample exchange: partners holding the offer's card bid a yield. */
  function auction(run: Run, rt: Route): Deal {
    const bids: Bid[] = PARTNERS.map((pt) => {
      const ask = Math.max(100, Math.round((rt.maxYieldMinor * pt.askShare) / 100) * 100);
      const score = WEIGHTS.price * (1 - ask / rt.maxYieldMinor) + WEIGHTS.reputation * pt.reputation + WEIGHTS.latency * (1 - pt.latencyMs / 500);
      return { nodeRef: pt.nodeRef, askMinor: ask, score: Math.round(score * 1000) / 1000, tier: pt.tier };
    }).filter((b) => b.askMinor <= rt.maxYieldMinor).sort((a, b) => b.score - a.score);
    const closedAtMs = auctionsAt.get(run.id)! + 500;
    if (!bids.length) return { auctionId: ++auctionSeq, closedAtMs, bids, award: null };
    const split = splitOf(due(run.product!), rt.discountMinor, bids[0].askMinor, rt.feeMinor);
    return { auctionId: ++auctionSeq, closedAtMs, bids, award: { winner: bids[0], split, collateralMinor: Math.ceil((split.aMinor * DEPOSIT_BPS) / 10_000 / 100) * 100 } };
  }

  function settleAuction(run: Run) {
    if (run.state !== "AUCTION" || now() - auctionsAt.get(run.id)! < AUCTION_MS) return;
    const rt = run.routes.find((x) => x.id === run.chosen) as Extract<Route, { kind: "exchange" }>;
    const deal = auction(run, rt);
    run.deal = deal;
    if (!deal.award) {
      run.state = "NO_DEAL";
      run.note = "No buying partner could take this order right now. Nothing was charged.";
      run.steps.push(step("Exchange", "No partner could take it", "Nobody offered a price inside your limit.", undefined, false, deal.closedAtMs));
      return;
    }
    const s = deal.award.split;
    run.steps.push(step("Exchange", `${deal.bids.length} partners made an offer, partner #${deal.award.winner.nodeRef} won`,
      `Chosen on price, track record and speed. You pay ${rupees(s.bMinor)} and save ${rupees(s.buyerSavesMinor)}.`,
      [["Decided in", "half a second"], ["Partner's deposit at stake", rupees(deal.award.collateralMinor)]], true, deal.closedAtMs));
    run.state = "APPROVE";
    buyInBudget(run);
  }

  // ── orders ───────────────────────────────────────────────────────────────────────────────────────────────────────

  const move = (o: Order, state: OrderState, note: string, at: number) => {
    o.state = state;
    o.events.push({ state, atMs: at, note });
  };

  /** The sample stores have no connection for agents, so an own-card purchase goes through the agent's browser. */
  function openCheckout(o: Order, at: number) {
    if (o.route !== "own-card" || STORES.find((s) => s.id === o.product.store)?.ucp) return;
    o.browserCheckout = true;
    o.events.push({ state: "BUYING", atMs: at, note: `${storeName(o.product.store)} has no connection for agents, so your agent fills in its checkout page. It pays only if the total there is ${rupees(o.split.bMinor)}.` });
  }

  /** Orders move on with the clock, as the exchange, the partner's agent and the store would move them. */
  function advanceOrders() {
    for (const o of orders) {
      for (;;) {
        const due = o.events[o.events.length - 1].atMs + STEP_MS;
        const partners = `Partner #${o.attempts[0]?.nodeRef}'s agent is buying it with its own ${bankCard(o.bank)}`;
        if (o.state === "HELD" && inBudgetOrders.has(o.id) && now() >= due) {
          move(o, "BUYING", o.route === "exchange" ? partners : `Your agent is checking out at ${storeName(o.product.store)}, inside your budget`, due);
          openCheckout(o, due);
        } else if (o.state === "HELD" && now() >= due) {
          o.cardApproval = { url: opts.interactive ? `sample:order:${o.id}` : "sample:card-approval", expiresAtMs: due + 15 * 60_000 };
          move(o, "CARD_APPROVAL", `Your ${o.route === "exchange" ? "" : `${o.bank} `}card's agent payment page is waiting for your passkey`, due);
        } else if (o.state === "CARD_APPROVAL" && now() >= due && (!opts.interactive || approved.has(o.id))) {
          // the sample stands in for the shopper approving on the card's page
          delete o.cardApproval;
          if (o.route === "exchange") o.hold = holdOf(o);
          move(o, "BUYING", o.route === "exchange" ? `Approved with your passkey; ${rupees(o.split.bMinor)} is held. ${partners}` : `Approved with your passkey; your agent is checking out at ${storeName(o.product.store)}`, opts.interactive ? now() : due);
          openCheckout(o, o.events[o.events.length - 1].atMs);
        } else if (o.state === "BUYING" && now() >= due && o.browserCheckout && ASKS_FOR_A_CODE.has(o.product.store)) {
          o.needsYou = "ONE_TIME_CODE";
          const why = `${storeName(o.product.store)} asked for a one-time code, which is only for you to type: your agent never reads or enters one. Nothing was charged; you can buy it there yourself.`;
          move(o, "FAILED", why, due);
          if (allowance && allowance.mandateId === boughtUnder.get(o.id)) allowance.spentMinor = Math.max(0, allowance.spentMinor - o.split.bMinor);
          notify(`Your purchase of ${o.product.name} didn't go through. ${why}`, due);
        } else if (o.state === "BUYING" && now() >= due) {
          if (o.route === "exchange") {
            const ok = o.attempts.find((a) => a.responseCode === "00")!;
            const declined = o.attempts.find((a) => a.responseCode !== "00");
            o.boughtBy = ok.nodeRef;
            if (declined) {
              o.slashedMinor = Math.round((o.split.aMinor * SLASH_ISO51_BPS) / 10_000);
              o.events.push({ state: "BUYING", atMs: due, note: `Partner #${declined.nodeRef}'s card was declined (${declined.responseCode}); partner #${ok.nodeRef} took over and #${declined.nodeRef} lost ${rupees(o.slashedMinor)} of its deposit` });
            }
          }
          if (o.route === "own-card" || o.product.booking || o.product.bill) o.storeOrderId = `OD${118_400_000 + Number(o.id.replace(/\D/g, "")) * 37}`;
          if (o.product.bill) {
            move(o, "PLACED", o.route === "exchange" ? `Paid on ${storeName(o.product.store)} by partner #${o.boughtBy}` : `Your agent paid it on ${storeName(o.product.store)} with your ${bankCard(o.bank)}`, due);
            notify(`${o.product.name} is paid.`, due);
          } else move(o, "PLACED", o.route === "exchange" ? `${o.product.booking ? "Booked" : "Bought"} on ${storeName(o.product.store)} by partner #${o.boughtBy}, ${o.product.booking ? "in your name" : "shipping to you"}` : `Your agent ${o.product.booking ? "booked" : "bought"} it on ${storeName(o.product.store)} with your ${bankCard(o.bank)}`, due);
          if (!o.product.bill) notify(o.product.booking ? `${o.product.name} is booked.` : `Your ${o.product.name} has been ordered.`, due);
        } else if (o.returning && !o.returning.disputedAtMs && now() >= o.returning.confirmByMs) {
          const lapsed = o.returning.confirmByMs;
          delete o.returning;
          move(o, "DELIVERED", "The store didn't confirm the return in time, so it is closed. Nothing was refunded.", lapsed);
          notify(`The store didn't confirm your return of ${o.product.name} in time.`, lapsed);
        } else if (o.state === "DELIVERED" && !o.returning && o.yieldReleaseAtMs && now() >= o.yieldReleaseAtMs) {
          if (o.hold) o.hold = { ...o.hold, releasedMinor: o.hold.heldMinor, state: "CAPTURED" };
          move(o, "SETTLED", `${o.product.bill ? "The day to report a problem is over" : "Return window closed"}${o.route === "exchange" ? "; escrow paid the partner" : ""}`, o.yieldReleaseAtMs);
        } else break;
      }
    }
  }

  // ── the buying partner's agent ───────────────────────────────────────────────────────────────────────────────────

  /** An order the partner's agent can take: an offer on its card's bank, inside its limits and its own rules. */
  function eligible(m: PartnerMandate, p: Product, city: string): { aMinor: number; yieldMinor: number } | null {
    if (m.areas && !m.areas.includes(areaOf(p))) return null;
    const o = bestOffer(OFFERS.filter((x) => x.store === p.store && x.bank === m.card.bank), p.listMinor);
    const b = o && exchangeBounds(o, p.listMinor);
    if (!b) return null;
    const aMinor = p.listMinor - b.discountMinor;
    const yieldMinor = Math.round((b.maxYieldMinor * 0.65) / 100) * 100;
    if (aMinor > m.maxPerOrderMinor || aMinor > m.budgetLeftMinor || (yieldMinor * 100) / aMinor < m.minYieldPct) return null;
    if (m.rules) {
      const c = decide(m.rules, { amount: aMinor / 100, yieldPct: (yieldMinor * 100) / aMinor, merchant: p.store, category: p.category.toLowerCase(), city: city.toLowerCase() });
      if (c.outcome?.action === "REJECT") return null;
    }
    return { aMinor, yieldMinor };
  }

  /** What happened to a mandate, for its own history and for the partner's list. */
  function did(m: PartnerMandate, atMs: number, text: string, yieldMinor?: number) {
    const e: MandateStep = { atMs, text, ...(yieldMinor !== undefined && { yieldMinor }) };
    m.history.push(e);
    partner.activity.unshift(e);
  }

  /** Awards since the last look (at most AWARDS_PER_DAY a day), budgets back as return windows close, the tier. */
  function advancePartner() {
    for (const m of partner.mandates) {
      if (m.asked && !m.asked.done && m.asked.purchase.expiresAtMs <= now()) giveUp(m, "Your time to buy an order ran out, so another partner was asked", true);
      // Sample: the partner approves the card mandate one step after asking (the real one waits for their passkey).
      if (m.status === "AWAITING_CARD" && now() >= m.createdAtMs + STEP_MS && (!opts.interactive || approved.has(`mandate-${m.mandateId}`))) {
        m.status = "ACTIVE";
        m.cardApproval = undefined;
        did(m, m.createdAtMs + STEP_MS, "Your card approved it: your agent is looking for orders");
      }
      for (const f of m.inflight) if (f.releaseAtMs <= now()) {
        m.budgetLeftMinor += f.aMinor;
        partner.verifiedDeliveries++;
      }
      m.inflight = m.inflight.filter((f) => f.releaseAtMs > now());
      const end = m.createdAtMs + m.validityDays * DAY;
      let t = m.nextAwardAtMs;
      let misses = 0;
      while (m.status === "ACTIVE" && t <= now() && t < end) {
        const day = istDay(t);
        if ((m.perDay[day] ?? 0) >= AWARDS_PER_DAY || misses >= SHELF.length) {
          t = nextIstDay(t) + AWARD_MS;
          misses = 0;
          continue;
        }
        const p = SHELF[m.seq % SHELF.length];
        const city = CITIES[m.seq % CITIES.length];
        m.seq++;
        const e = eligible(m, p, city);
        if (e) {
          misses = 0;
          m.budgetLeftMinor -= e.aMinor;
          if (opts.interactive && !m.asked && now() - t < ANSWER_MS) {
            m.asked = {
              purchase: { id: id("buy"), state: "WAITING", name: p.name, store: storeName(p.store), url: p.url, amountMinor: e.aMinor, card: m.card, expiresAtMs: t + ANSWER_MS },
              yieldMinor: e.yieldMinor, to: { name: "Sample Shopper", line: "12, Example Street", city, pincode: "100001", phone: "9000000001" },
            };
            m.perDay[day] = (m.perDay[day] ?? 0) + 1;
            did(m, t, `Won an order at ${storeName(p.store)} that needs you: ${p.name}`);
            t += AWARD_MS;
            continue;
          }
          m.inflight.push({ aMinor: e.aMinor, releaseAtMs: t + (p.bill ? BILL_WINDOW_MS : RETURN_WINDOW_MS) + 2 * STEP_MS });
          m.awards++;
          m.yieldEarnedMinor += e.yieldMinor;
          m.yieldByDay[day] = (m.yieldByDay[day] ?? 0) + e.yieldMinor;
          m.perDay[day] = (m.perDay[day] ?? 0) + 1;
          did(m, t, `Won an order at ${storeName(p.store)}: ${p.name}, to ${city}`, e.yieldMinor);
        } else {
          misses++; // not one its card can win: it looks at the next
          continue;
        }
        t += AWARD_MS;
      }
      m.nextAwardAtMs = t;
      if (m.status !== "REVOKED" && now() >= end) {
        m.status = "REVOKED";
        did(m, end, "Its time was up, so it ended");
      }
      m.ageDays = Math.floor((now() - m.createdAtMs) / DAY);
    }
    if (partner.verifiedDeliveries >= 5) {
      partner.tier = "ESTABLISHED";
      partner.reputation = Math.round((0.8 + Math.min(0.15, partner.verifiedDeliveries * 0.005)) * 100) / 100;
    }
  }

  /** The demo's purchase goes to the next partner; a card that was declined or an order dropped costs part of the deposit. */
  function giveUp(m: PartnerMandate, text: string, slashed: boolean) {
    if (!m.asked) return;
    m.asked.done = true;
    const a = m.asked.purchase.amountMinor;
    m.budgetLeftMinor += a;
    if (slashed) m.depositMinor = Math.max(0, m.depositMinor - Math.round((a * SLASH_BPS) / 10_000));
    did(m, now(), text);
  }
  const openPurchases = (): PartnerPurchase[] => {
    advancePartner();
    return copy(partner.mandates.flatMap((m) => (m.asked && !m.asked.done ? [m.asked.purchase] : [])));
  };
  const findPurchase = (pid: string) => {
    advancePartner();
    const m = partner.mandates.find((x) => x.asked?.purchase.id === pid);
    if (!m?.asked) throw new ApiError(404, "We couldn't find that order.");
    if (m.asked.done) throw new ApiError(409, "This order is closed or its time is over, so it isn't yours to buy any more.");
    return { m, asked: m.asked };
  };

  const mandateView = (m: PartnerMandate, from: string): Mandate => ({
    mandateId: m.mandateId, card: m.card, status: m.status, budgetTotalMinor: m.budgetTotalMinor, budgetLeftMinor: m.budgetLeftMinor,
    maxPerOrderMinor: m.maxPerOrderMinor, minYieldPct: m.minYieldPct, depositMinor: m.depositMinor,
    depositHeldMinor: m.status === "ACTIVE" || m.status === "PAUSED" ? m.depositMinor : 0, awards: m.awards, yieldEarnedMinor: m.yieldEarnedMinor,
    ageDays: m.ageDays, validityDays: m.validityDays, yieldByDay: Object.fromEntries(Object.entries(m.yieldByDay).filter(([d]) => d >= from)), history: m.history.slice(-50),
    ...(m.cardApproval && { cardApproval: { ...m.cardApproval } }),
  });
  const partnerView = (): Partner => {
    advancePartner();
    const from = istDay(now() - 29 * DAY);
    return copy({ ...partner, mandates: partner.mandates.map((m) => mandateView(m, from)), activity: partner.activity.slice(0, 30), notice: PARTNER_NOTICE });
  };
  const findMandate = (mid: number) => {
    const m = partner.mandates.find((x) => x.mandateId === mid);
    if (!m) throw new ApiError(404, "We couldn't find that card budget.");
    return m;
  };

  // ── household bills ──────────────────────────────────────────────────────────────────────────────────────────────

  const billView = ({ number: _, asked: __, ...b }: (typeof bills)[number]): Bill => copy(b);
  const findBill = (bid: string) => {
    const b = bills.find((x) => x.id === bid);
    if (!b) throw new ApiError(404, "We couldn't find that bill.");
    return b;
  };
  /** This month's bill for an account; the same however often it is read. */
  const readBill = (b: (typeof bills)[number]) => {
    const period = istDay(now()).slice(0, 7);
    if (b.due?.period === period) return;
    const h = [...`${b.number}/${period}`].reduce((x, c) => Math.imul(x ^ c.charCodeAt(0), 0x01000193) >>> 0, 0x811c9dc5);
    if (b.number.endsWith("00")) delete b.due;
    else b.due = { period, amountMinor: 100_00 + (h % 500_00), dueOn: `${period}-28`, state: "DUE" };
  };
  const payDue = (b: (typeof bills)[number]) => {
    readBill(b);
    if (b.permission === "ACTIVE" && b.validUntilMs! <= now()) b.permission = "ENDED";
    if (b.permission !== "ACTIVE" || b.due?.state !== "DUE") return;
    if (b.due.amountMinor > b.limitMinor!) { b.due.reason = "Above your monthly limit"; return; }
    b.due = { period: b.due.period, amountMinor: b.due.amountMinor, dueOn: b.due.dueOn, state: "PAID", receipt: `SIM-${digest(b.number + b.due.period).slice(0, 8).toUpperCase()}` };
    notify(`Your agent paid your ${b.billerName} bill of ${rupees(b.due.amountMinor)}.`);
  };

  const demo: NonNullable<OfferMateApi["demo"]> = {
    me: opts.me,
    cards: () => CARD_POOL.filter((c) => !cards.some((x) => x.last4 === c.last4)),
    async addCard(last4) {
      need();
      const c = CARD_POOL.find((x) => x.last4 === last4);
      if (!c || cards.some((x) => x.last4 === last4)) throw new ApiError(409, "That card is already added.");
      cards.push({ ...c, ref: id("card") });
    },
    async approve(url) {
      need();
      if (url === "sample:budget-card" && allowance?.budget) cardSaysYes(allowance);
      else if (url === "sample:card-mandate") partner.mandates.filter((m) => m.status === "AWAITING_CARD").forEach((m) => { approved.add(`mandate-${m.mandateId}`); m.createdAtMs = now() - STEP_MS; m.nextAwardAtMs = now() + AWARD_MS; });
      else if (url.startsWith("sample:bill:")) {
        const b = findBill(url.slice(12));
        if (b.asked) Object.assign(b, { permission: "ACTIVE", limitMinor: b.asked, validUntilMs: now() + 365 * DAY, asked: undefined });
        payDue(b);
      } else approved.add(url.replace("sample:order:", ""));
    },
    reset() { opts.storage?.removeItem(STORAGE_KEY); },
  };

  const api: OfferMateApi = {
    auth,
    demo,
    async me() { need(); return { ...profile }; },
    async updateMe(p) {
      need();
      const n = p.name.trim();
      if (n.length < 2 || n.length > 60) throw new ApiError(422, "Enter your name as on your bank account.");
      profile.name = n;
      return { ...profile };
    },
    async catalog(): Promise<Catalog> { return copy(catalog()); },
    async refer(what) {
      need();
      const p = "productId" in what ? catalog().products.find((x) => x.id === what.productId) : undefined;
      const l = "url" in what ? parseLink(what.url, STORES) : undefined;
      const store = STORES.find((x) => x.id === (p?.store ?? l?.store));
      if (!store) throw new ApiError(404, "That product isn't in the catalogue any more.");
      if (store.earns) visits.unshift({ store: store.id, item: p?.name ?? (l?.title || "Product from your link"), atMs: now(), ...(p && { listMinor: p.listMinor }) });
      return { url: p?.url ?? l?.url ?? `https://${store.hosts[0]}/`, tracked: !!store.earns };
    },
    async referrals() {
      need();
      return visits.map((v): Referral => ({ store: v.store, item: v.item, atMs: v.atMs, state: visitState(v) }));
    },
    /** A sample share: 3% of the price. */
    async cashback() {
      need();
      const entries = visits.filter((v) => v.listMinor && visitState(v) === "CONFIRMED")
        .map((v) => ({ store: v.store, item: v.item, kind: "EARNED" as const, amountMinor: Math.floor(v.listMinor! * 0.03), atMs: v.atMs + 20_000 }));
      const balanceMinor = entries.reduce((s, e) => s + e.amountMinor, 0) - withdrawals.reduce((s, w) => s + w.amountMinor, 0);
      return { balanceMinor, entries, canWithdraw: balanceMinor >= LIMITS.withdrawMin, minWithdrawMinor: LIMITS.withdrawMin, withdrawals: copy(withdrawals.slice(0, 10)), simulated: true };
    },
    async withdraw(upiId, amountMinor) {
      const { balanceMinor } = await this.cashback(), upi = upiId.trim().toLowerCase();
      if (/\d{12}/.test(upi.replace(/[._-]/g, ""))) throw new ApiError(422, "That looks like an identity number. Enter your UPI ID.");
      if (!/^[a-z0-9][a-z0-9._-]{1,63}@[a-z][a-z0-9]{1,31}$/.test(upi)) throw new ApiError(422, "Enter your UPI ID, like name@bank.");
      if (amountMinor < LIMITS.withdrawMin) throw new ApiError(422, `You can withdraw from ${rupees(LIMITS.withdrawMin)}.`);
      if (amountMinor > balanceMinor) throw new ApiError(409, "Your cashback is less than that now.");
      const to = `${upi.slice(0, 2)}••••${upi.slice(upi.indexOf("@"))}`;
      withdrawals.unshift({ id: id("wd"), amountMinor, to, state: "PAID", atMs: now() });
      notify(`Your cashback of ${rupees(amountMinor)} was sent to ${to} (simulated).`);
      return this.cashback();
    },

    async bills() {
      need();
      bills.forEach(payDue);
      return { available: true, billers: BILLERS.map(({ matches: _, ...b }) => b), bills: bills.map(billView), simulated: true };
    },
    async addBill(billerId, account) {
      need();
      const b = BILLERS.find((x) => x.id === billerId), number = account.trim();
      if (!b) throw new ApiError(404, "We couldn't find that biller.");
      if (/\d{12}/.test(number.replaceAll("-", ""))) throw new ApiError(422, "That looks like an identity number. Enter the account number printed on your bill.");
      if (!b.matches.test(number)) throw new ApiError(422, `${b.name} has no such account. Its numbers look like this: ${b.accountFormat}.`);
      if (bills.some((x) => x.billerId === b.id && x.number === number)) throw new ApiError(409, "You already added this account.");
      if (bills.length >= 8) throw new ApiError(409, "You can keep up to 8 accounts. Remove one first.");
      const kept: (typeof bills)[number] = { id: id("bill"), billerId: b.id, billerName: b.name, category: b.category, account: `•••• ${number.slice(-4)}`, permission: "NONE", simulated: true, number };
      readBill(kept);
      bills.push(kept);
      return billView(kept);
    },
    async limitBill(bid, monthlyMaxMinor) {
      need();
      const b = findBill(bid);
      if (!b.due) throw new ApiError(409, "Nothing is due on this account yet. Set the limit when the first bill is in.");
      if (monthlyMaxMinor < LIMITS.bill.min || monthlyMaxMinor > LIMITS.bill.max) throw new ApiError(422, "Choose a monthly limit from ₹100 to ₹1,00,000.");
      b.asked = monthlyMaxMinor;
      return { approvalUrl: `sample:bill:${bid}`, expiresAtMs: now() + 300_000 };
    },
    async finishBill() { need(); throw new ApiError(404, "That approval isn't yours or has ended. Set the limit again."); },
    async payBill(bid) {
      need();
      const b = findBill(bid);
      payDue(b);
      return billView(b);
    },
    async removeBill(bid) { need(); bills.splice(bills.indexOf(findBill(bid)), 1); },

    async ask(a) {
      need();
      const maxPay = "link" in a ? undefined : a.maxPayMinor;
      if (maxPay !== undefined && (!Number.isSafeInteger(maxPay) || maxPay < LIMITS.waitMin || maxPay > LIMITS.priceMax)) throw new ApiError(422, "Wait for a price between ₹1 and ₹10,00,000.");
      const u = understand(a);
      const askText = "text" in a ? a.text.trim() : "product" in u ? `${u.product.booking ? "Book" : u.product.bill ? "Pay" : "Buy the"} ${u.product.name}` : "Buy this";
      const run: Run = { id: id("run"), ask: askText, state: "THINKING", steps: [], routes: [] };
      runs.unshift(run);
      if ("other" in u) {
        run.steps.push(step("Front door", `That's ${u.other.toLowerCase()}`, "Not a product purchase. OfferMate's agent buys products for now.", undefined, false));
        run.state = "UNSUPPORTED";
        run.note = `${u.other} are coming to OfferMate. For now your agents buy products from the stores here.`;
        return copy(run);
      }
      if ("none" in u) {
        run.steps.push(step("Front door", "Which product?", "I need a little more to find it.", undefined, false));
        run.state = "NO_DEAL";
        run.note = u.none;
        return copy(run);
      }
      const allow = activeAllowance();
      run.product = u.product;
      const pid = u.product.booking?.productId ?? u.product.bill?.productId;
      found.set(run.id, { category: u.category, rating: catalog().products.find((p) => (pid ? p.id === pid : p.name === u.product.name && p.store === u.product.store))?.rating });
      run.steps.push(step("Front door", `Found it on ${storeName(u.product.store)}`, `${u.product.name}, ${rupees(u.product.listMinor)}.`, undefined, !!allow));
      if (!allow) {
        run.state = "NEEDS_ALLOWANCE";
        run.note = paused() ? "Your budget is paused. Resume it, then ask again." : "Set a budget first: how much your agents may spend. You confirm it once, on your phone.";
        return copy(run);
      }
      if (maxPay !== undefined) run.watch = { maxPayMinor: maxPay, untilMs: Math.min(now() + 30 * DAY, allow.expiresAtMs), checkedAtMs: now() };
      plan(run, u.category, allow);
      return copy(run);
    },
    async stop(rid) {
      need();
      const run = findRun(rid);
      settleWait(run);
      settleAuction(run);
      if (!["WAITING", "CHOOSE", "AUCTION", "APPROVE"].includes(run.state)) throw new ApiError(409, "That request has moved on. Please refresh.");
      waiting.delete(rid);
      autoRuns.delete(rid);
      delete run.goesAtMs;
      Object.assign(run, { state: "NO_DEAL", watch: undefined, note: "You stopped this. Nothing was bought." });
      run.steps.push(step("Agent", "Stopped", "You stopped this request."));
      return copy(run);
    },
    async run(rid) {
      need();
      const run = findRun(rid);
      settleWait(run);
      settleChoice(run);
      settleAuction(run);
      return copy(run);
    },
    async runs() {
      need();
      runs.forEach((x) => { settleWait(x); settleChoice(x); settleAuction(x); });
      return copy(runs.slice(0, 20));
    },
    async choose(rid, routeId) {
      need();
      const run = findRun(rid);
      if (run.state !== "CHOOSE") throw new ApiError(409, "That request has moved on. Please refresh.");
      const rt = run.routes.find((x) => x.id === routeId);
      if (!rt) throw new ApiError(404, "That option isn't available any more.");
      // picked while the agent held back: bought like its own pick if the budget covers it, else the shopper's to approve
      const allow = run.goesAtMs ? activeAllowance() : undefined;
      delete run.goesAtMs;
      if (allow && whyNot(run, allow, rt) === null) goInBudget(run, rt);
      else take(run, rt);
      return copy(run);
    },
    async draftApproval(rid, addressId, cardRef) {
      need();
      const run = findRun(rid);
      settleAuction(run);
      if (run.state !== "APPROVE") throw new ApiError(409, "That request has moved on. Please refresh.");
      if (!addresses.some((a) => a.id === addressId)) throw new ApiError(422, "Choose where it should be delivered.");
      if (!cards.some((c) => c.ref === cardRef)) throw new ApiError(422, "Choose a card for the payment.");
      const rt = run.routes.find((x) => x.id === run.chosen)!;
      if (rt.kind === "own-card" && rt.card!.ref !== cardRef) throw new ApiError(422, `This offer needs your ${bankCard(rt.card!.bank)}.`);
      const split = rt.kind === "exchange" ? run.deal!.award!.split : splitOf(due(run.product!), rt.discountMinor, 0, 0);
      const allow = activeAllowance();
      if (!allow) throw ended();
      if (split.bMinor > allow.perOrderMaxMinor || allow.spentMinor + split.bMinor > allow.monthlyMaxMinor) throw new ApiError(403, "This would go over your budget.");
      const d = digest(`${run.id}|${addressId}|${cardRef}|${split.bMinor}|${++seq}`);
      prepared.set(run.id, { addressId, cardRef, digest: d, expiresAtMs: now() + 10 * 60_000 });
      return { mandateId: allow.mandateId, closedMandateId: `cm-${d.slice(0, 12)}`, digest: d, amountMinor: split.bMinor };
    },
    async approve(rid, proof) {
      need();
      const run = findRun(rid);
      settleAuction(run);
      if (run.state !== "APPROVE") throw new ApiError(409, "That request has moved on. Please refresh.");
      const prep = prepared.get(run.id);
      if (!prep || prep.expiresAtMs <= now()) throw new ApiError(409, "That approval has timed out. Please approve again.");
      const allow = activeAllowance();
      if (!allow) throw ended();
      requireProof(proof, "approve", allow.mandateId);
      prepared.delete(run.id);
      return copy(place(run, prep.addressId, prep.cardRef, false));
    },

    async allowance() {
      need();
      // the sample stands in for the shopper approving the budget on the card's page
      if (!opts.interactive && allowance?.budget?.cardStatus === "WAITING") cardSaysYes(allowance);
      return copy(allowance && allowance.expiresAtMs > now() ? allowance : null);
    },
    async allowances() {
      need();
      advanceOrders();
      return signed.map((s): AllowanceRecord => {
        const a = s.allowance.mandateId === allowance?.mandateId ? allowance : s.allowance;
        const over = a.status !== "REVOKED" && a.expiresAtMs <= now();
        const under = orders.filter((o) => boughtUnder.get(o.id) === a.mandateId);
        return copy({
          allowance: over ? { ...a, status: "EXPIRED" } : a, signedAtMs: s.signedAtMs, totalMaxMinor: s.totalMaxMinor,
          totalUsedMinor: under.filter((o) => o.state !== "FAILED" && o.state !== "RETURNED").reduce((n, o) => n + o.split.bMinor, 0),
          events: over ? [...s.events, { atMs: a.expiresAtMs, kind: "EXPIRED" as const }] : s.events,
          purchases: under.map((o) => ({ orderId: o.id, name: o.product.name, store: o.product.store, state: o.state, amountMinor: o.split.bMinor, atMs: o.createdAtMs })).sort((x, y) => y.atMs - x.atMs),
        });
      }).reverse();
    },
    async pauseAllowance(mandateId, proof) { return pauseTo("PAUSED", mandateId, proof); },
    async resumeAllowance(mandateId, proof) { return pauseTo("ACTIVE", mandateId, proof); },
    async draftAllowance(a) {
      need();
      if (activeAllowance() || paused()) throw new ApiError(409, "You already have a budget. End it first to set a new one.");
      const problems: string[] = [];
      if (!a.holder || typeof a.holder.iss !== "string" || !a.holder.jwk) problems.push("This phone's key is missing");
      if (!Number.isSafeInteger(a.perOrderMaxMinor) || a.perOrderMaxMinor < LIMITS.allowance.perOrderMin) problems.push("Per order: at least ₹500");
      if (!Number.isSafeInteger(a.monthlyMaxMinor) || a.monthlyMaxMinor < a.perOrderMaxMinor) problems.push("Per month: at least the per-order amount");
      if (a.monthlyMaxMinor > LIMITS.allowance.max) problems.push("Per month: at most ₹5,00,000");
      if (!Number.isInteger(a.validDays) || a.validDays < 1 || a.validDays > LIMITS.allowance.daysMax) problems.push("Valid for 1 to 365 days");
      const b = a.budget;
      if (b) {
        if (!Number.isSafeInteger(b.minSaveMinor) || b.minSaveMinor < 0 || b.minSaveMinor >= a.perOrderMaxMinor) problems.push("Least saving: less than the per-order amount");
        if (!addresses.some((x) => x.id === b.addressId)) problems.push("Choose where it should be delivered");
        if (!cards.some((x) => x.ref === b.cardRef)) problems.push("Choose the card to pay with");
        if (b.rules) problems.push(...ruleProblems(b.rules, a.perOrderMaxMinor, now() + a.validDays * DAY).map((x) => x.replace(/\.$/, "")));
      }
      if (problems.length) throw new ApiError(422, "Please check: " + problems.join(", ") + ".", problems);
      const mandateId = `om-${digest(`${now()}|${++seq}`).slice(0, 12)}`;
      const expiresAtMs = now() + a.validDays * DAY;
      drafts.set(mandateId, { perOrderMaxMinor: a.perOrderMaxMinor, monthlyMaxMinor: a.monthlyMaxMinor, expiresAtMs,
        ...(b && { budget: { ...b, cardStatus: "WAITING" as const, approvalUrl: "sample:budget-card" } }) });
      return {
        mandateId,
        mandate: { mandate_id: mandateId, kind: "open", purpose: "fr01-buy", payee: "offermate", currency: "INR", max_per_txn_minor: a.perOrderMaxMinor,
          max_per_month_minor: a.monthlyMaxMinor, expires_at: new Date(expiresAtMs).toISOString(), agent_may_buy: !!b, ...(b?.rules && { rules: b.rules }) },
      };
    },
    async registerAllowance(mandateId, jws, proof) {
      need();
      const d = drafts.get(mandateId);
      if (!d) throw new ApiError(404, "That budget has expired. Please start again.");
      if (!jws) throw new ApiError(422, "The budget wasn't signed.");
      requireProof(proof, "register", mandateId);
      drafts.delete(mandateId);
      allowance = { mandateId, status: "ACTIVE", spentMinor: 0, ...d };
      signed.push({ allowance, signedAtMs: now(), totalMaxMinor: total(d.monthlyMaxMinor, daysLeft(d.expiresAtMs, now())), events: [] });
      event("SIGNED");
      notify(`Your agent may now spend up to ${rupees(d.perOrderMaxMinor)} an order.`);
      return copy(allowance);
    },
    async revokeAllowance(mandateId, proof) {
      need();
      if (!allowance || allowance.mandateId !== mandateId) throw new ApiError(404, "We couldn't find that budget.");
      requireProof(proof, "revoke", mandateId);
      if (allowance.status !== "REVOKED") event("REVOKED");
      allowance.status = "REVOKED";
      signed[signed.length - 1]!.allowance = copy(allowance);
      return copy(allowance);
    },

    async orders() { need(); advanceOrders(); return copy(orders); },
    async order(oid) { need(); advanceOrders(); return copy(findOrder(oid)); },
    async evidence(oid) {
      need();
      advanceOrders();
      const o = findOrder(oid);
      const rows: [string, string][] = [];
      if (o.route === "exchange") {
        rows.push(["intent.opened", "your agent"], ["auction.awarded", "exchange"], ["card.hold", "escrow"]);
        for (const a of o.state === "HELD" ? [] : o.attempts) rows.push([a.responseCode === "00" ? "execute.approved" : `execute.declined.${a.responseCode}`, `partner #${a.nodeRef}`]);
      } else rows.push(["credential.issued", "agent PSP"], ["payment.approved", "issuer"]);
      for (const e of o.events) {
        if (e.state === "PLACED") rows.push(["order.placed", "store"]);
        if (e.state === "DELIVERED") rows.push(["delivery.proved", "carrier"]);
        if (e.state === "SETTLED") rows.push([o.route === "exchange" ? "hold.captured" : "window.closed", "escrow"]);
        if (e.state === "RETURNED") rows.push(["return.refunded", "store"]);
      }
      let prev = "0".repeat(32);
      const artifacts: Evidence["artifacts"] = rows.map(([type, signal], i) => {
        const hash = digest(`${o.id}|${i}|${type}|${prev}`);
        const a = { seq: i + 1, type, signal, hash, prevHash: prev, postSeal: false };
        prev = hash;
        return a;
      });
      const sealed = o.state === "SETTLED" || o.state === "RETURNED";
      return {
        chain: o.auctionId ? `auction-${o.auctionId}` : `order-${o.id}`, sealed, artifacts,
        verdict: { hashes: true, links: true, seal: sealed, witnesses: sealed, notes: ["Demo record: made in this app, not signed by anyone."] },
      };
    },
    async simulateDelivery(oid) {
      need();
      advanceOrders();
      if (!profile.devCluster) throw new ApiError(403, "This order is delivered by the store.");
      const o = findOrder(oid);
      if (o.route === "own-card") throw new ApiError(409, "The store delivers orders bought with your own card.");
      if (o.state !== "PLACED") throw new ApiError(409, "It can be delivered once it has been ordered.");
      const at = now();
      o.yieldReleaseAtMs = at + (o.product.bill ? BILL_WINDOW_MS : RETURN_WINDOW_MS);
      move(o, "DELIVERED", o.product.bill ? "The biller confirmed it; its receipt was checked" : o.product.booking ? "It took place as booked; the site confirmed it" : "Delivered; the carrier's signed proof was checked", at);
      notify(o.product.booking || o.product.bill ? `${o.product.name}: all done. Tell us within ${o.product.bill ? "a day" : "7 days"} if something was wrong.` : `Your ${o.product.name} was delivered.`, at);
      return copy(o);
    },
    async returnOrder(oid, fractionBps) {
      need();
      advanceOrders();
      const o = findOrder(oid);
      if (o.route === "own-card") throw new ApiError(409, "Return it through the store you bought it from.");
      if (!Number.isInteger(fractionBps) || fractionBps < 1 || fractionBps > 10_000) throw new ApiError(422, "Choose how much you're returning.");
      if (o.state !== "DELIVERED") throw new ApiError(409, o.state === "SETTLED" ? "The return window has closed." : "You can return it once it's delivered.");
      if (o.returning) throw new ApiError(409, "A return is already open for this order.");
      o.returning = { fractionBps, openedAtMs: now(), confirmByMs: now() + RETURN_CONFIRM_MS };
      move(o, "DELIVERED", "Return requested. Send it back through the store; your money comes back once the store confirms.", now());
      return copy(o);
    },
    async keepOrder(oid) {
      need();
      advanceOrders();
      const o = findOrder(oid);
      if (!o.returning) throw new ApiError(409, "No return is open for this order.");
      delete o.returning;
      move(o, "DELIVERED", "Return cancelled. You're keeping it.", now());
      return copy(o);
    },
    async disputeReturn(oid, carrier, trackingRef) {
      need();
      advanceOrders();
      const o = findOrder(oid);
      const by = carrier.trim(), ref = trackingRef.trim();
      const problems: string[] = [];
      if (!/^[A-Za-z0-9][A-Za-z0-9 .&-]{1,39}$/.test(by)) problems.push("Courier's name");
      if (!/^[A-Za-z0-9-]{6,40}$/.test(ref)) problems.push("Tracking number from the courier's receipt");
      if (problems.length) throw new ApiError(422, "Tell us how you sent it back.", problems);
      if (!o.returning) throw new ApiError(409, "No return is open for this order.");
      if (o.returning.disputedAtMs) throw new ApiError(409, "We're already looking into this return.");
      o.returning.disputedAtMs = now();
      move(o, "DELIVERED", `You sent it back with ${by} and the store hasn't confirmed. We're looking into it; the money stays held.`, now());
      return copy(o);
    },
    async simulateReturn(oid) {
      need();
      advanceOrders();
      if (!profile.devCluster) throw new ApiError(404, "The store confirms this return itself.");
      const o = findOrder(oid);
      if (!o.returning) throw new ApiError(409, "No return is open for this order.");
      const { fractionBps } = o.returning;
      const part = (v: number) => Math.round((v * fractionBps) / 10_000);
      const s = o.split;
      const a = part(s.aMinor), y = part(s.yieldMinor), f = part(s.feeMinor);
      o.refund = { fractionBps, merchantRefundMinor: a, yieldVoidedMinor: y, feeReversedMinor: f, partnerClawbackMinor: 0, buyerRefundMinor: a + y + f };
      if (o.hold) o.hold = { ...o.hold, refundedMinor: a + y + f, releasedMinor: o.hold.heldMinor - (a + y + f), state: fractionBps === 10_000 ? "VOIDED" : "CAPTURED" };
      delete o.returning;
      move(o, "RETURNED", `The store confirmed your return${fractionBps === 10_000 ? "" : " in part"}; ${rupees(a + y + f)} back to your card`, now());
      notify(`${rupees(a + y + f)} is on its way back to you for ${o.product.name}.`, now());
      return copy(o);
    },

    async addresses() { need(); return copy(addresses); },
    async addAddress(a) {
      need();
      const problems: string[] = [];
      if (a.name.trim().length < 2) problems.push("Name for delivery");
      if (a.line.trim().length < 6) problems.push("House, street and area");
      if (a.city.trim().length < 2) problems.push("City");
      if (!/^[1-9]\d{5}$/.test(a.pincode)) problems.push("6-digit PIN code");
      if (!/^[6-9]\d{9}$/.test(a.phone)) problems.push("10-digit mobile number");
      if (problems.length) throw new ApiError(422, "Please check: " + problems.join(", ") + ".", problems);
      if (addresses.length >= LIMITS.addresses) throw new ApiError(409, `You can keep up to ${LIMITS.addresses} addresses. Remove one first.`);
      const addr: Address = { ...a, name: a.name.trim(), line: a.line.trim(), city: a.city.trim(), id: id("a"), isDefault: addresses.length === 0 };
      addresses.push(addr);
      return copy(addr);
    },
    async removeAddress(aid) {
      need();
      const i = addresses.findIndex((a) => a.id === aid);
      if (i < 0) throw new ApiError(404, "We couldn't find that address.");
      const [gone] = addresses.splice(i, 1);
      if (gone.isDefault && addresses[0]) addresses[0].isDefault = true;
    },
    async makeDefault(aid) {
      need();
      if (!addresses.some((a) => a.id === aid)) throw new ApiError(404, "We couldn't find that address.");
      for (const a of addresses) a.isDefault = a.id === aid;
      return copy(addresses);
    },

    async cards() { need(); return copy(cards); },
    async enrolCard() {
      need();
      const next = CARD_POOL.find((c) => !cards.some((x) => x.last4 === c.last4));
      if (!next) throw new ApiError(409, "All the sample cards are already added.");
      // the sample PSP's consent page "completes" at once; the real one comes back when the passkey is made
      cards.push({ ...next, ref: id("card") });
      return { consentUrl: "sample:" + next.last4, expiresAtMs: now() + 15 * 60_000 };
    },
    async removeCard(ref) {
      need();
      if (partner.mandates.some((m) => m.card.ref === ref && m.status !== "REVOKED")) throw new ApiError(409, "You earn with this card now. End that first.");
      const i = cards.findIndex((c) => c.ref === ref);
      if (i < 0) throw new ApiError(404, "We couldn't find that card.");
      cards.splice(i, 1);
    },

    async partner() { need(); return partnerView(); },
    async startKyc() {
      need();
      const requestId = id("kyc");
      kycRequests.add(requestId);
      return { requestId, link: `openid4vp://?client_id=decentralized_identifier%3Adid%3Aweb%3Avc.difme.local&request_uri=https%3A%2F%2Fvc.difme.local%2Foid4vp%2Frequest%2F${requestId}` };
    },
    async kycResult(rid) {
      need();
      if (!kycRequests.delete(rid)) throw new ApiError(404, "That verification has expired. Please start again.");
      partner.kyc = { verified: true, claims: ["AgeAbove18", "MaskedUID"] };
      partner.nodeRef = 58;
      partner.activity.unshift({ atMs: now(), text: "Verified from your wallet: an adult, with a masked ID" });
      return partnerView();
    },
    async checkRules(table, order) {
      need();
      return decide(table, order);
    },
    async createMandate(m) {
      need();
      if (!partner.kyc.verified) throw new ApiError(403, "Verify yourself with your wallet first.");
      const card = cards.find((c) => c.ref === m.cardRef);
      const problems: string[] = [];
      if (!card) problems.push("A card you've added");
      if (!Number.isSafeInteger(m.limitMinor) || m.limitMinor < LIMITS.mandate.budgetMin || m.limitMinor > LIMITS.mandate.budgetMax) problems.push("Budget: ₹1,000 to ₹2,00,000");
      if (!Number.isSafeInteger(m.maxPerOrderMinor) || m.maxPerOrderMinor < LIMITS.mandate.perOrderMin || m.maxPerOrderMinor > Math.min(m.limitMinor, LIMITS.mandate.perOrderMax)) problems.push("Per order: ₹100 up to the budget and ₹25,000");
      if (!(m.minYieldPct >= LIMITS.mandate.yieldMin && m.minYieldPct <= LIMITS.mandate.yieldMax)) problems.push("Least earning: 2% to 50%");
      if (!Number.isInteger(m.validityDays) || m.validityDays < 1 || m.validityDays > LIMITS.mandate.daysMax) problems.push("Valid for 1 to 7 days");
      if (m.noticeVersion !== PARTNER_NOTICE.version) problems.push("The notice on buying for others, read and accepted");
      if (partner.mandates.some((x) => x.status !== "REVOKED")) throw new ApiError(409, "You already have a card budget running. End it first.");
      if (m.areas && (!m.areas.length || new Set(m.areas).size !== m.areas.length || m.areas.some((x) => !AREAS.some((k) => k.id === x)))) problems.push("At least one area to earn in");
      if (m.customRules) {
        const c = decide(m.customRules, { amount: 1, yieldPct: 1, merchant: "", category: "", city: "" });
        if (!c.ok) problems.push(...(c.problems ?? []));
      }
      if (problems.length || !card) throw new ApiError(422, "Please check: " + problems.join(", ") + ".", problems);
      const at = now();
      const mandate: PartnerMandate = {
        mandateId: 901 + partner.mandates.length, card, status: "AWAITING_CARD", budgetTotalMinor: m.limitMinor, budgetLeftMinor: m.limitMinor,
        maxPerOrderMinor: m.maxPerOrderMinor, minYieldPct: m.minYieldPct, depositMinor: Math.ceil((m.limitMinor * DEPOSIT_BPS) / 10_000), depositHeldMinor: 0, awards: 0,
        yieldEarnedMinor: 0, ageDays: 0, validityDays: m.validityDays, ...(m.areas && { areas: [...m.areas] }), yieldByDay: {}, history: [],
        cardApproval: { url: "sample:card-mandate", expiresAtMs: at + 15 * 60_000 },
        createdAtMs: at, nextAwardAtMs: at + STEP_MS + AWARD_MS, inflight: [], perDay: {}, seq: 0, rules: m.customRules && copy(m.customRules),
      };
      partner.mandates.unshift(mandate);
      did(mandate, at, `${rupees(m.limitMinor)} set on your ${bankCard(card.bank)}, waiting for you to confirm the card`);
      return copy(mandateView(mandate, istDay(at - 29 * DAY)));
    },
    async setMandateStatus(mid, status) {
      need();
      advancePartner();
      const m = findMandate(mid);
      if (m.status === "REVOKED") throw new ApiError(409, "That card budget has ended.");
      if (m.status === "AWAITING_CARD" && status !== "REVOKED") throw new ApiError(409, "Confirm the card first, or end this one.");
      if (status === "ACTIVE" && m.status === "PAUSED") m.nextAwardAtMs = now() + AWARD_MS;
      m.status = status;
      did(m, now(), `You ${status === "ACTIVE" ? "resumed" : status === "PAUSED" ? "paused" : "ended"} your agent`);
      return copy(mandateView(m, istDay(now() - 29 * DAY)));
    },

    async purchases() { need(); return openPurchases(); },
    async startPurchase(pid) {
      need();
      const { asked } = findPurchase(pid);
      if (asked.purchase.state === "WAITING") Object.assign(asked.purchase, { state: "STARTED", expiresAtMs: Math.max(asked.purchase.expiresAtMs, now() + BUY_MS), address: asked.to });
      return copy(asked.purchase);
    },
    async purchasePlaced(pid, storeOrderId) {
      need();
      const { m, asked } = findPurchase(pid);
      if (asked.purchase.state !== "STARTED") throw new ApiError(409, "Start the order first.");
      if (!/^[A-Za-z0-9#/_-]{3,64}$/.test(storeOrderId)) throw new ApiError(422, "Enter the order number the store gave you.");
      asked.done = true;
      const day = istDay(now());
      m.inflight.push({ aMinor: asked.purchase.amountMinor, releaseAtMs: now() + RETURN_WINDOW_MS + 2 * STEP_MS });
      m.awards++;
      m.yieldEarnedMinor += asked.yieldMinor;
      m.yieldByDay[day] = (m.yieldByDay[day] ?? 0) + asked.yieldMinor;
      did(m, now(), `You bought ${asked.purchase.name} at ${asked.purchase.store}`, asked.yieldMinor);
      return openPurchases();
    },
    async declinePurchase(pid, reason) {
      need();
      const { m } = findPurchase(pid);
      giveUp(m, reason === "STORE" ? "You passed on an order because the store changed it." : "You passed on an order you won.", reason !== "STORE");
      return openPurchases();
    },

    async notices() { need(); advanceOrders(); return copy(notices.slice(0, 30)); },
    async readNotices() { need(); for (const n of notices) n.read = true; },
  };
  if (!opts.storage) return api;

  // ── what the demo app remembers between starts ───────────────────────────────────────────────────────────────────

  const lists = { addresses, cards, runs, orders, notices, visits, bills, withdrawals };
  const save = () => {
    const kept = {
      v: 1, seq, auctionSeq, session, profile, allowance, partner, lists,
      sets: { approved: [...approved], inBudgetOrders: [...inBudgetOrders] }, auctionsAt: [...auctionsAt], waiting: [...waiting],
      signed, boughtUnder: [...boughtUnder], found: [...found],
    };
    try {
      opts.storage!.setItem(STORAGE_KEY, JSON.stringify(kept));
    } catch { /* storage is full or off: the demo goes on, it only forgets */ }
  };
  try {
    const k = JSON.parse(opts.storage.getItem(STORAGE_KEY) ?? "null");
    if (k?.v === 1) {
      ({ seq, auctionSeq, session, profile, allowance } = k);
      Object.assign(partner, k.partner);
      for (const m of partner.mandates) m.history ??= [];     // from an older version of the demo
      for (const [name, list] of Object.entries(lists)) (list as unknown[]).push(...(k.lists[name] ?? []));
      k.sets.approved.forEach((x: string) => approved.add(x));
      k.sets.inBudgetOrders.forEach((x: string) => inBudgetOrders.add(x));
      k.auctionsAt.forEach(([a, b]: [string, number]) => auctionsAt.set(a, b));
      k.waiting.forEach(([a, b]: [string, { category: string; since: number }]) => waiting.set(a, b));
      signed.push(...(k.signed ?? []));
      // a budget set by an older version of the demo gets its history from here on
      if (allowance && !signed.length) signed.push({ allowance, signedAtMs: now(), totalMaxMinor: total(allowance.monthlyMaxMinor, daysLeft(allowance.expiresAtMs, now())), events: [{ atMs: now(), kind: "SIGNED" }] });
      (k.boughtUnder ?? []).forEach(([a, b]: [string, string]) => boughtUnder.set(a, b));
      (k.found ?? []).forEach(([a, b]: [string, { category: string; rating?: number }]) => found.set(a, b));
      // the app was closed while the shopper could still step in: nothing is bought until they say so
      for (const run of runs) delete run.goesAtMs;
    }
  } catch {
    opts.storage.removeItem(STORAGE_KEY);
  }
  return remembering(api, save);
}

const STORAGE_KEY = "offermate.demo";

/** The same service, saving after every call that went through. */
function remembering(api: OfferMateApi, save: () => void): OfferMateApi {
  const wrap = <T extends object>(o: T): T => new Proxy(o, {
    get(target, key) {
      const v = Reflect.get(target, key) as unknown;
      if (key === "auth" || key === "demo") return wrap(v as object);
      if (typeof v !== "function") return v;
      return (...args: unknown[]) => {
        const out = (v as (...a: unknown[]) => unknown).apply(target, args);
        if (out instanceof Promise) void out.then(save, () => undefined);
        return out;
      };
    },
  });
  return wrap(api);
}
