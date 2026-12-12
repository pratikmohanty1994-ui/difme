// The sample stand-in for offermate-svc: the same contract and rules, in memory, with OfferMate's original sample
// products, offers and shopper requests. Orders move on by the clock (paid → placed by a cardholder's agent → shipped →
// delivered) so the screens can be seen working; nothing here moves money, and every screen it feeds says "sample".
import {
  ApiError,
  type Address, type AddressIn, type Card, type Catalog, type Claim, type EarnRules, type EarnSummary, type Earnings, type ManualRequest,
  type Notice, type Offer, type Order, type OrderState, type PayMethod, type Product, type Profile, type ProofIn, type Quote, type Store,
} from "./model";
import { split } from "./money";
import type { Auth, OfferMateApi } from "./api";
import { storeName } from "./stores";

export const STORES: Store[] = [
  { id: "amazon", name: "Amazon", hosts: ["amazon.in", "amzn.in"], home: "https://www.amazon.in/" },
  { id: "flipkart", name: "Flipkart", hosts: ["flipkart.com", "fkrt.it"], home: "https://www.flipkart.com/" },
  { id: "myntra", name: "Myntra", hosts: ["myntra.com"], home: "https://www.myntra.com/" },
  { id: "meesho", name: "Meesho", hosts: ["meesho.com"], home: "https://www.meesho.com/" },
];

const r = (rupees: number) => rupees * 100;

export const OFFERS: Offer[] = [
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
];

export const PRODUCTS: Product[] = [
  { id: "p1", name: "Smartphone, 256 GB", category: "Mobiles", store: "flipkart", listMinor: r(69999), kind: "phone" },
  { id: "p2", name: "14-inch thin laptop", category: "Laptops", store: "amazon", listMinor: r(82990), kind: "laptop" },
  { id: "p3", name: "Front-load washing machine, 8 kg", category: "Appliances", store: "flipkart", listMinor: r(32490), kind: "washer" },
  { id: "p4", name: "Noise-cancelling headphones", category: "Audio", store: "amazon", listMinor: r(24990), kind: "headphones" },
  { id: "p5", name: "55-inch 4K smart TV", category: "Appliances", store: "flipkart", listMinor: r(46990), kind: "tv" },
  { id: "p6", name: "Running shoes", category: "Fashion", store: "myntra", listMinor: r(8999), kind: "shoe" },
  { id: "p7", name: "Smartwatch with GPS", category: "Wearables", store: "amazon", listMinor: r(18999), kind: "watch" },
  { id: "p8", name: "11-inch tablet", category: "Mobiles", store: "flipkart", listMinor: r(34999), kind: "tablet" },
  { id: "p9", name: "Cotton kurta set, pack of 3", category: "Fashion", store: "meesho", listMinor: r(2499), kind: "kurta" },
  { id: "p10", name: "King-size bedsheet set", category: "Home", store: "meesho", listMinor: r(1899), kind: "home" },
];

/** Requests from other (sample) shoppers; only the city is shown until one is claimed. */
const REQUESTS: (ManualRequest & { deliverTo: Claim["deliverTo"]; storeUrl: string })[] = [
  { id: "r1", product: "Noise-cancelling headphones", store: "amazon", bank: "SBI Card", orderMinor: r(24990), earnMinor: r(450), city: "Bengaluru", claimMinutes: 30,
    deliverTo: { name: "Meera K", line: "21 Church Street", city: "Bengaluru", pincode: "560001", phone: "+91 98•••••210" }, storeUrl: "https://www.amazon.in/s?k=noise+cancelling+headphones" },
  { id: "r2", product: "Front-load washing machine, 8 kg", store: "flipkart", bank: "ICICI Bank", orderMinor: r(32490), earnMinor: r(975), city: "Pune", claimMinutes: 30,
    deliverTo: { name: "Vikram P", line: "14 MG Road, Camp", city: "Pune", pincode: "411001", phone: "+91 97•••••118" }, storeUrl: "https://www.flipkart.com/search?q=front+load+washing+machine+8+kg" },
  { id: "r3", product: "55-inch 4K smart TV", store: "flipkart", bank: "HDFC Bank", orderMinor: r(46990), earnMinor: r(1410), city: "Hyderabad", claimMinutes: 30,
    deliverTo: { name: "Sana R", line: "Road No. 12, Banjara Hills", city: "Hyderabad", pincode: "500034", phone: "+91 99•••••407" }, storeUrl: "https://www.flipkart.com/search?q=55+inch+4k+smart+tv" },
  { id: "r4", product: "Running shoes", store: "myntra", bank: "HDFC Bank", orderMinor: r(8999), earnMinor: r(225), city: "Chennai", claimMinutes: 20,
    deliverTo: { name: "Arjun M", line: "5 Besant Avenue, Adyar", city: "Chennai", pincode: "600020", phone: "+91 90•••••655" }, storeUrl: "https://www.myntra.com/running-shoes" },
];

/** How long each step takes in the sample (ms): long enough to watch, short enough to wait for. */
export const STEP_MS = 6_000;

export interface SampleOptions {
  now?: () => number;
  /** Start signed in as this person (tests). */
  signedIn?: Partial<Profile>;
}

export function sampleApi(opts: SampleOptions = {}): OfferMateApi {
  const now = opts.now ?? Date.now;
  let seq = 100;
  const id = (p: string) => `${p}-${++seq}`;
  let session = !!opts.signedIn;
  let profile: Profile = { name: "", phoneMasked: "", shopper: true, earner: false, payoutVerified: false, ...opts.signedIn };
  const addresses: Address[] = [];
  const quotes = new Map<string, Quote>();
  const orders: Order[] = [];
  const cards: Card[] = [];
  let rules: EarnRules | null = null;
  const claims: (Claim & { requestId: string })[] = [];
  const taken = new Set<string>();
  const notices: Notice[] = [];
  const earnings: Earnings = { items: [], payouts: [] };

  const auth: Auth = {
    kind: "sample",
    session: async () => session,
    async signIn(phone?: string, code?: string) {
      if (!phone || !/^[6-9]\d{9}$/.test(phone)) throw new ApiError(422, "Enter a 10-digit Indian mobile number.");
      if (!code || !/^\d{6}$/.test(code)) throw new ApiError(422, "Enter the 6-digit code.");
      session = true;
      profile = { ...profile, phoneMasked: `+91 ${phone.slice(0, 2)}•••••${phone.slice(-3)}` };
    },
    signOut: async () => { session = false; },
  };

  const need = () => { if (!session) throw new ApiError(401, "Please sign in again."); };
  const notify = (text: string) => { notices.unshift({ id: id("n"), text, atMs: now(), read: false }); };
  const findOrder = (oid: string) => {
    const o = orders.find((x) => x.id === oid);
    if (!o) throw new ApiError(404, "We couldn't find that order.");
    return o;
  };
  const move = (o: Order, state: OrderState, note: string, at = now()) => {
    o.state = state;
    o.events.push({ state, atMs: at, note });
  };

  /** Orders move on with the clock, as the exchange and the store would move them. */
  function advance() {
    for (const o of orders) {
      const last = o.events[o.events.length - 1].atMs;
      if (o.state === "IN_ESCROW" && now() - last >= STEP_MS) {
        o.fulfilment = "agent";
        o.storeOrderId = `OD${String(400000000 + Number(o.id.split("-")[1]) * 7919).slice(0, 9)}`;
        move(o, "PLACED", `A cardholder's agent placed it on ${storeName(o.quote.product.store)} with ${o.quote.offer.bank}`, last + STEP_MS);
        notify(`Your ${o.quote.product.name} has been ordered.`);
      } else if (o.state === "PLACED" && now() - last >= STEP_MS) {
        o.trackingUrl = "https://tracking.example/" + o.storeOrderId;
        move(o, "SHIPPED", "Shipped by the store", last + STEP_MS);
      } else if (o.state === "SHIPPED" && now() - last >= STEP_MS) {
        move(o, "DELIVERED", "Delivered. Tell us it arrived to release the payment.", last + STEP_MS);
        notify(`Your ${o.quote.product.name} was delivered.`);
      } else continue;
      advance(); // a long gap may cover more than one step
      return;
    }
    for (const c of claims) if (c.state === "CLAIMED" && now() > c.expiresAtMs) {
      c.state = "EXPIRED";
      taken.delete(c.requestId);
    }
  }

  const summary = (): EarnSummary => ({
    cards: cards.map((c) => ({ ...c })),
    rules: rules && { ...rules, stores: [...rules.stores] },
    earnedMinor: earnings.items.filter((e) => e.state === "EARNED").reduce((s, e) => s + e.earnMinor, 0),
    onTheWayMinor: earnings.items.filter((e) => e.state === "ON_THE_WAY").reduce((s, e) => s + e.earnMinor, 0),
    ordersPlaced: earnings.items.length,
  });
  const copy = <T>(v: T): T => structuredClone(v);

  return {
    auth,
    async me() { need(); return { ...profile }; },
    async updateMe(p) {
      need();
      if (p.name !== undefined) {
        const n = p.name.trim();
        if (n.length < 2 || n.length > 60) throw new ApiError(422, "Enter your name as on your bank account.");
        profile.name = n;
      }
      if (p.shopper !== undefined) profile.shopper = p.shopper;
      if (p.earner !== undefined) profile.earner = p.earner;
      return { ...profile };
    },
    async setPayout(upiId) {
      need();
      if (!/^[a-z0-9._-]{2,64}@[a-z][a-z0-9]{1,31}$/i.test(upiId.trim())) throw new ApiError(422, "Enter a UPI ID like name@bank.");
      profile = { ...profile, upiId: upiId.trim().toLowerCase(), payoutVerified: true };
      return { ...profile };
    },
    async setPan(pan) {
      need();
      const p = pan.trim().toUpperCase();
      if (!/^[A-Z]{3}P[A-Z]\d{4}[A-Z]$/.test(p)) throw new ApiError(422, "Enter your PAN (10 characters, the 4th is P for a person).");
      profile = { ...profile, panMasked: `${p.slice(0, 2)}••••••${p.slice(-2)}` };
      return { ...profile };
    },
    async catalog(): Promise<Catalog> { return copy({ stores: STORES, offers: OFFERS, products: PRODUCTS, sample: true }); },
    async quote(input) {
      need();
      const offer = OFFERS.find((o) => o.id === input.offerId);
      const product = "productId" in input ? PRODUCTS.find((p) => p.id === input.productId) : undefined;
      const listMinor = product?.listMinor ?? ("linked" in input ? input.linked.listMinor : 0);
      const store = product?.store ?? ("linked" in input ? input.linked.store : undefined);
      if (!offer || !store || offer.store !== store) throw new ApiError(422, "That offer isn't available for this store.");
      const s = split(offer, listMinor);
      if (!s) throw new ApiError(422, "This order is below the offer's minimum.");
      const q: Quote = {
        id: id("q"),
        product: product ? { name: product.name, store } : { name: ("linked" in input ? input.linked.title : "") || "Product from your link", store, url: "linked" in input ? input.linked.url : undefined },
        offer, listMinor, discountMinor: s.discountMinor, feeMinor: s.feeMinor, earnMinor: s.earnMinor, payMinor: s.payMinor, saveMinor: s.saveMinor,
        expiresAtMs: now() + 15 * 60_000,
      };
      quotes.set(q.id, q);
      return copy(q);
    },
    async addresses() { need(); return copy(addresses); },
    async addAddress(a: AddressIn) {
      need();
      const problems: string[] = [];
      if (a.name.trim().length < 2) problems.push("Name for delivery");
      if (a.line.trim().length < 6) problems.push("House, street and area");
      if (a.city.trim().length < 2) problems.push("City");
      if (!/^[1-9]\d{5}$/.test(a.pincode)) problems.push("6-digit PIN code");
      if (!/^[6-9]\d{9}$/.test(a.phone.replace(/\D/g, "").slice(-10))) problems.push("10-digit mobile number");
      if (problems.length) throw new ApiError(422, "Please check: " + problems.join(", ") + ".", problems);
      const addr: Address = { ...a, id: id("a"), isDefault: addresses.length === 0 };
      addresses.push(addr);
      return { ...addr };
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
    async placeOrder(quoteId, addressId, pay: PayMethod, upiId) {
      need();
      const q = quotes.get(quoteId);
      if (!q) throw new ApiError(404, "That price has expired. Please choose the offer again.");
      if (q.expiresAtMs < now()) throw new ApiError(409, "That price has expired. Please choose the offer again.");
      const a = addresses.find((x) => x.id === addressId);
      if (!a) throw new ApiError(422, "Choose where to deliver.");
      if (pay === "upi" && !/^[a-z0-9._-]{2,64}@[a-z][a-z0-9]{1,31}$/i.test(upiId ?? "")) throw new ApiError(422, "Enter a UPI ID like name@bank.");
      quotes.delete(quoteId);
      const o: Order = {
        id: id("om"), quote: q, state: "AWAITING_PAYMENT", payMethod: pay, deliverTo: { name: a.name, city: a.city, pincode: a.pincode },
        refundMinor: 0, events: [{ state: "AWAITING_PAYMENT", atMs: now(), note: "Waiting for your payment" }], createdAtMs: now(),
      };
      orders.unshift(o);
      return copy(o);
    },
    async approvePayment(oid) {
      need();
      const o = findOrder(oid);
      if (o.state === "IN_ESCROW") return copy(o);
      if (o.state !== "AWAITING_PAYMENT") throw new ApiError(409, "This order is already paid.");
      move(o, "IN_ESCROW", "Paid. Held in escrow by our payment partner until you confirm delivery.");
      notify(`Payment received for ${o.quote.product.name}.`);
      return copy(o);
    },
    async orders() { need(); advance(); return copy(orders); },
    async order(oid) { need(); advance(); return copy(findOrder(oid)); },
    async confirmDelivery(oid) {
      need();
      advance();
      const o = findOrder(oid);
      if (o.state === "COMPLETED") return copy(o);
      if (o.state !== "DELIVERED" && o.state !== "SHIPPED") throw new ApiError(409, "You can confirm once it has shipped.");
      move(o, "COMPLETED", "You confirmed delivery. The cardholder has been paid.");
      return copy(o);
    },
    async cancel(oid) {
      need();
      advance();
      const o = findOrder(oid);
      if (o.state === "CANCELLED" || o.state === "REFUNDED") return copy(o);
      if (o.state === "AWAITING_PAYMENT") { move(o, "CANCELLED", "Cancelled before payment"); return copy(o); }
      if (o.state !== "IN_ESCROW") throw new ApiError(409, "It has already been ordered from the store. Report a problem instead.");
      o.refundMinor = o.quote.payMinor;
      move(o, "REFUNDED", "Cancelled. Your money is on its way back from escrow.");
      return copy(o);
    },
    async reportProblem(oid, reason, text) {
      need();
      const o = findOrder(oid);
      if (!reason || text.trim().length < 10) throw new ApiError(422, "Tell us what happened in a sentence or two.");
      if (!["PLACED", "SHIPPED", "DELIVERED"].includes(o.state)) throw new ApiError(409, "There's nothing to dispute on this order yet.");
      move(o, "DISPUTED", `Problem reported: ${reason}. The payment stays in escrow while we look into it.`);
      return copy(o);
    },
    async earn() { need(); return summary(); },
    async addCard(c) {
      need();
      if (!/^\d{4}$/.test(c.last4)) throw new ApiError(422, "The card form didn't return the card.");
      if (c.monthlyLimitMinor < r(1000)) throw new ApiError(422, "Set a monthly limit of at least ₹1,000.");
      cards.push({ ...c, id: id("c"), usedMinor: 0 });
      profile.earner = true;
      if (!rules) rules = { status: "ACTIVE", perOrderMaxMinor: r(50000), monthlyLimitMinor: c.monthlyLimitMinor, minEarnPct: 1, stores: STORES.map((s) => s.id), manual: true };
      return summary();
    },
    async removeCard(cid) {
      need();
      const i = cards.findIndex((c) => c.id === cid);
      if (i < 0) throw new ApiError(404, "We couldn't find that card.");
      cards.splice(i, 1);
      return summary();
    },
    async setRules(next) {
      need();
      if (!cards.length) throw new ApiError(409, "Add a card first.");
      if (next.perOrderMaxMinor < r(500) || next.monthlyLimitMinor < next.perOrderMaxMinor) throw new ApiError(422, "The monthly limit must be at least the per-order limit.");
      if (!next.stores.length) throw new ApiError(422, "Choose at least one store.");
      rules = { ...next, stores: [...next.stores] };
      return summary();
    },
    async requests() {
      need();
      advance();
      if (!rules?.manual || rules.status !== "ACTIVE") return [];
      const banks = new Set(cards.map((c) => c.bank));
      return REQUESTS.filter((q) => !taken.has(q.id) && banks.has(q.bank) && rules!.stores.includes(q.store)).map(({ deliverTo: _d, storeUrl: _u, ...q }) => q);
    },
    async claim(rid) {
      need();
      advance();
      const q = REQUESTS.find((x) => x.id === rid);
      if (!q || taken.has(rid)) throw new ApiError(409, "Someone else took this one.");
      if (!cards.some((c) => c.bank === q.bank)) throw new ApiError(403, `You need ${q.bank} card on file for this offer.`);
      if (claims.some((c) => c.state === "CLAIMED")) throw new ApiError(409, "Finish or give back your current order first.");
      taken.add(rid);
      const { deliverTo, storeUrl, ...request } = q;
      const c = { id: id("cl"), requestId: rid, request, deliverTo, storeUrl, expiresAtMs: now() + q.claimMinutes * 60_000, state: "CLAIMED" as const };
      claims.unshift(c);
      return copy(c);
    },
    async claims() { need(); advance(); return copy(claims); },
    async releaseClaim(cid) {
      need();
      const c = claims.find((x) => x.id === cid);
      if (!c) throw new ApiError(404, "We couldn't find that order.");
      if (c.state !== "CLAIMED") throw new ApiError(409, "It's already submitted.");
      c.state = "RELEASED";
      taken.delete(c.requestId);
    },
    async submitProof(cid, p: ProofIn) {
      need();
      advance();
      const c = claims.find((x) => x.id === cid);
      if (!c) throw new ApiError(404, "We couldn't find that order.");
      if (c.state !== "CLAIMED") throw new ApiError(409, c.state === "EXPIRED" ? "The time to place this order ran out." : "Already submitted.");
      const problems: string[] = [];
      if (!/^[A-Z0-9-]{6,32}$/i.test(p.storeOrderId.trim())) problems.push(`The order ID doesn't look like a ${storeName(c.request.store)} order ID.`);
      if (p.amountMinor > c.request.orderMinor) problems.push("You paid more than the shopper's order. Check the item and quantity.");
      if (!cards.some((k) => k.bank === c.request.bank && k.last4 === p.cardLast4)) problems.push(`Use one of your ${c.request.bank} cards for this offer.`);
      if (p.pincode !== c.deliverTo.pincode) problems.push("The delivery PIN code doesn't match the shopper's address.");
      if (problems.length) return { ok: false, problems, claim: copy(c) };
      c.state = "SUBMITTED";
      earnings.items.unshift({ orderId: c.id, product: c.request.product, earnMinor: c.request.earnMinor, state: "ON_THE_WAY", atMs: now() });
      notify(`Order placed for ${c.deliverTo.city}. You'll be paid after delivery.`);
      return { ok: true, problems: [], claim: copy(c) };
    },
    async earnings() { need(); return copy(earnings); },
    async notices() { need(); advance(); return copy(notices); },
    async readNotices() { need(); for (const n of notices) n.read = true; },
  };
}
