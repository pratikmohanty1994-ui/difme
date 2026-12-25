// OfferMate's contract with offermate-svc (/v1/offermate/, ADR-042): the consumer face of DiscountAI, the FR-01
// "Buy It For Me" exchange. A shopper's agent finds the deal and, when the best offer needs a card the shopper does
// not hold, opens an intent on the exchange; buying partners' agents bid in the half-second batch auction and the winner
// buys with its own card and ships to the shopper. Money is in paise (integers) everywhere but the screen.
//
// Settlement identity (verticals/fr01-buy/vertical.yaml): A = P − d·P (the partner's card pays the store),
// B = A + Y + F (the shopper pays, held as a card pre-authorisation), S = P − B (the shopper saves), payout = A + Y.

/** A store id from the operator catalogue (the sample one has amazon, flipkart, myntra, meesho and difme-shop). */
export type StoreId = string;

export interface Store {
  id: StoreId;
  name: string;
  /** Product links are recognised against these hosts only. */
  hosts: string[];
  /** The store's UCP endpoint: the agent can buy there with the shopper's own card. */
  ucp?: string;
  /** No agent protocol, but the agent can pay on the store's card form with the shopper's own card. */
  agentPays?: boolean;
  /** Only its cardholder can pay there: a buying partner buys on their own phone. */
  phoneCheckout?: boolean;
  /** The store may pay OfferMate for sales it sends (ADR-046); shown to the shopper, never used to rank. */
  earns?: boolean;
  /** The shopper gets a share of that as cashback, once the store confirms the order. */
  cashback?: boolean;
}

/** A visit to a store where the shopper buys by themselves; OPENED until the store reports an order. */
export interface Referral {
  store: StoreId;
  item: string;
  state: "OPENED" | "PENDING" | "CONFIRMED" | "REJECTED";
  atMs: number;
}

/** The shopper's share of the commissions their purchases brought: an entry when the store confirms, another when it goes back. */
export interface Cashback {
  balanceMinor: number;
  entries: { store: StoreId; item: string; kind: "EARNED" | "ADJUSTED" | "REVERSED"; amountMinor: number; atMs: number }[];
  /** It can be paid out here, the balance is large enough and nothing is on its way. */
  canWithdraw: boolean;
  minWithdrawMinor: number;
  /** to: the UPI ID, masked. REFUSED: the money is back in the balance. */
  withdrawals: { id: string; amountMinor: number; to: string; state: "PAYING" | "PAID" | "REFUSED"; atMs: number }[];
  simulated: boolean;
}

/** A card offer a store runs with a bank: pct off, at most capMinor, on orders of at least minOrderMinor. */
export interface Offer {
  id: string;
  store: StoreId;
  bank: string;
  /** 0: capMinor comes off flat. */
  pct: number;
  capMinor: number;
  minOrderMinor: number;
  /** Further amounts that add up, each from its own least order. */
  bonus?: { offMinor: number; minOrderMinor: number }[];
  /** Categories it is only for, or not for, in the bank's words. */
  only?: string[];
  except?: string[];
  /** Only when the card pays in instalments. */
  emi?: boolean;
  /** Why it may not apply: such an offer is shown, never counted. */
  needs?: string;
  code?: string;
  untilMs?: number;
  /** The bank's or the store's own words. */
  text?: string;
  /** Shown by the store on this product's page, so it is for that product. */
  page?: string;
  /** Where it was read and when; absent for examples and an operator's own catalogue. */
  source?: { url: string; seenAtMs: number };
  /** Belongs to the demo's example products only. */
  example?: boolean;
}

export type ProductKind = "phone" | "laptop" | "washer" | "headphones" | "tv" | "shoe" | "watch" | "tablet" | "kurta" | "home" | "grocery" | "plane" | "train" | "bus" | "bed" | "film" | "dining" | "cab" | "medicine" | "bill" | "other";

export interface Product {
  id: string;
  name: string;
  category: string;
  store: StoreId;
  listMinor: number;
  kind: ProductKind;
  /** The same thing at different stores has the same model. */
  model?: string;
  /** Out of 5, and how many people gave one. */
  rating?: number;
  ratings?: number;
  /** What the store charges to deliver it, on top; 0 is free, undefined when its page doesn't say. */
  deliveryMinor?: number;
  /** The store's page of it, for a product the shopper opened there. */
  url?: string;
  /** The demo's: its price is made up, and only the example offers apply. */
  example?: boolean;
  /** It is booked for a day, not delivered: `listMinor` is then for one person, a room for a night, or the ride. */
  booking?: Booking;
  bill?: Payable;
}

export type BillSort = "mobile" | "dth" | "broadband" | "electricity" | "gas" | "water";
/** A recharge plan, or a biller whose bill can be paid (ADR-047). */
export interface Payable {
  sort: BillSort;
  /** What the number is called, in the shopper's words, and what it looks like. */
  account: string;
  min: number;
  max: number;
  digits?: boolean;
  /** The amount is the one on the bill, not listMinor. */
  open?: boolean;
  detail?: string;
}
/** Only the number's last four characters are kept with the purchase. */
export type Billed = Payable & { ending: string; productId: string };
export type AreaId = "shopping" | "quick" | "travel" | "stay" | "outing" | "ride" | "recharge" | "bill";

export type BookingSort = "flight" | "train" | "bus" | "stay" | "movie" | "dining" | "ride";
/** A departure, room, show, table or ride a site sells every day (ADR-047). */
export interface Booking {
  sort: BookingSort;
  from?: string;
  to?: string;
  /** The city, for what doesn't travel. */
  place?: string;
  /** HH:mm at the place, and how long it takes. */
  time?: string;
  minutes?: number;
  detail?: string;
  /** What the site says about cancelling. */
  refund?: string;
}
/** What the shopper adds: the day (yyyy-MM-dd), how many people, and nights for a stay. */
export interface When { date: string; people: number; nights?: number }
export type Booked = Booking & When & { /** The catalogue's product. */ productId: string };

/** A code the store takes off the price: pct up to capMinor, or capMinor flat. */
export interface Coupon {
  id: string;
  store: StoreId;
  code: string;
  pct?: number;
  capMinor: number;
  minOrderMinor: number;
  category?: string;
  example?: boolean;
  /** Whether the store takes it together with a bank offer. */
  withBankOffer: boolean;
}

/** The code a purchase uses and what it takes off. */
export interface CouponUse { code: string; offMinor: number }

/** The operator's catalogue. `sample` while it is seeded with samples rather than kept by an operator. */
export interface Catalog {
  stores: Store[];
  offers: Offer[];
  products: Product[];
  coupons?: Coupon[];
  /** Which bank issues the cards of a BIN: the service matches offers to enrolled cards with it. */
  issuers?: { bin: string; bank: string }[];
  /** The shopper would pay in card instalments, so offers that need it count. */
  emi?: boolean;
  sample: boolean;
}

// ── The shopper's agent ──────────────────────────────────────────────────────────────────────────────────────────

/** What the shopper asked for: words, a catalogue product, or a pasted store link with the price they see. */
export type Ask =
  | { text: string; maxPayMinor?: number }                     // buy only when they pay at most this; the agent waits for it
  | ({ productId: string; maxPayMinor?: number; /** A recharge or bill: the number it is for. */ account?: string; /** The amount on an open bill. */ amountMinor?: number } & Partial<When>)    // a booking comes with its day and people
  | { link: string; title: string; listMinor: number; deliveryMinor?: number };

/** One thing the agent did, shown as a card: which service it asked and what came back. */
export interface AgentStep {
  id: string;
  /** The service the step called (front door, catalogue, agent PSP, exchange, vc-mandate-svc …). */
  service: string;
  title: string;
  detail: string;
  ok: boolean;
  atMs: number;
  /** A few facts worth showing (shown as key/value rows). */
  facts?: [string, string][];
}

/** A way to buy, with what it costs the shopper. The agent recommends one; the shopper picks. */
export interface Route {
  kind: "exchange" | "own-card";
  id: string;
  offer: Offer;
  discountMinor: number;
  feeMinor: number;
  maxYieldMinor: number;
  payAtMostMinor: number;
  saveAtLeastMinor: number;
  /** own-card: the shopper's enrolled card the offer needs. */
  card?: CardRef;
}

/** A buying partner's bid in the batch auction (score = price, reputation and latency, the pack's weights). */
export interface Bid {
  nodeRef: number;
  askMinor: number;
  score: number;
  tier: "COLD_START" | "ESTABLISHED" | "ENTERPRISE";
}

export interface Split {
  listMinor: number;
  discountMinor: number;
  /** A: what the partner's card pays the store. */
  aMinor: number;
  yieldMinor: number;
  feeMinor: number;
  /** B: what the shopper pays. */
  bMinor: number;
  buyerSavesMinor: number;
}

/** The auction's result: ranked bids and the award (null when no partner qualified). */
export interface Deal {
  auctionId: number;
  closedAtMs: number;
  bids: Bid[];
  award: { winner: Bid; split: Split; collateralMinor: number } | null;
}

export type RunState =
  | "THINKING" // the agent is working
  | "WAITING" // the shopper wants to pay less than it costs now; the agent looks again by itself
  | "CHOOSE" // routes found; the shopper picks one (inside a budget the agent does)
  | "AUCTION" // the exchange intent is open
  | "APPROVE" // a deal is ready; the budget doesn't cover it, so it waits for the shopper's own approval
  | "DONE" // being bought; see the order
  | "NEEDS_ALLOWANCE" // the front door needs the shopper's open mandate (their agent's allowance) first
  | "NO_DEAL" // nothing saves money, or no partner qualified
  | "UNSUPPORTED"; // the front door routed it to a pack OfferMate does not serve yet

/** One request to the shopper's agent, from ask to approval. */
export interface Run {
  id: string;
  ask: string;
  product?: { name: string; store: StoreId; kind: ProductKind; listMinor: number; url?: string; example?: boolean; /** Already taken off listMinor. */ coupon?: CouponUse; /** On top of listMinor. */ deliveryMinor?: number; booking?: Booked; bill?: Billed };
  state: RunState;
  steps: AgentStep[];
  routes: Route[];
  recommended?: string;
  chosen?: string;
  deal?: Deal;
  orderId?: string;
  /** Why it stopped, in a sentence, for NEEDS_ALLOWANCE, NO_DEAL and UNSUPPORTED. */
  note?: string;
  /** Inside the budget the agent takes `recommended` at this time unless the shopper picks another way or stops it. */
  goesAtMs?: number;
  /** The price the shopper waits for, until when, and when the agent last looked. */
  watch?: { maxPayMinor: number; untilMs: number; checkedAtMs: number };
}

// ── Approvals on the trusted surface ─────────────────────────────────────────────────────────────────────────────

/** A confirmation the device signed (ADR-034 §5): the key is in the device's TEE; agents cannot make one. */
export interface SurfaceProof {
  action: "approve" | "register" | "revoke" | "pause" | "resume";
  subject: string;
  eventJws: string;
  deviceEat: string;
  /** True only in the browser sample, where no device key exists. */
  simulated: boolean;
}

/** The shopper's open mandate for their agent (vc-mandate-svc): every purchase is checked against it first. */
export interface Allowance {
  mandateId: string;
  status: "ACTIVE" | "PAUSED" | "REVOKED" | "EXPIRED";
  perOrderMaxMinor: number;
  monthlyMaxMinor: number;
  spentMinor: number;
  expiresAtMs: number;
  /** What the agent buys on its own; without one, the shopper approves every purchase. */
  budget?: Budget | null;
}

/** One allowance from its signing to its end: what it allowed in all, what was bought under it and what happened to it. */
export interface AllowanceRecord {
  allowance: Allowance;
  signedAtMs: number;
  totalMaxMinor: number;
  totalUsedMinor: number;
  /** Oldest first. */
  events: AllowanceEvent[];
  /** Newest first. */
  purchases: Bought[];
}
export interface AllowanceEvent {
  atMs: number;
  kind: "SIGNED" | "CARD_APPROVED" | "CARD_ENDED" | "PAUSED" | "RESUMED" | "REMINDED" | "REVOKED" | "EXPIRED";
}
export interface Bought {
  orderId: string;
  name: string;
  store: StoreId;
  state: string;
  amountMinor: number;
  atMs: number;
}

/** Approved once, on the phone and with the card's passkey: inside it the agent buys without asking again. */
export interface BudgetIn {
  addressId: string;
  cardRef: string;
  minSaveMinor: number;
  rules?: BudgetRules | null;
}
/** What else the agent keeps to when it buys on its own; a limit left out isn't set. */
export interface BudgetRules {
  stores?: StoreId[];
  /** The catalogue's kinds of product. */
  categories?: string[];
  /** Words of which one phrase is in the product's name. */
  goods?: string[];
  minOrderMinor?: number;
  /** The least the store's customers rate it, out of 50. */
  minRatingTenths?: number;
  often?: { every: "DAY" | "WEEK" | "MONTH"; purchases: number };
  startsAtMs?: number;
}
export interface Budget extends BudgetIn {
  /** WAITING until the card's passkey approves the budget, on the page at approvalUrl. */
  cardStatus: "WAITING" | "ACTIVE" | "ENDED";
  approvalUrl?: string | null;
}

/** The phone's holder key (public) and its thumbprint URI: the human principal and issuer of the allowance. */
export interface Holder {
  jwk: Record<string, unknown>;
  iss: string;
}

export interface AllowanceIn {
  perOrderMaxMinor: number;
  monthlyMaxMinor: number;
  validDays: number;
  holder: Holder;
  budget?: BudgetIn;
}

/** What the phone confirms for one purchase: the closed mandate the agent prepared, by its digest, under the allowance. */
export interface ApprovalDraft {
  mandateId: string;
  closedMandateId: string;
  digest: string;
  amountMinor: number;
}

/** What the device signs to create an allowance: the mandate and its digest. */
export interface AllowanceDraft {
  mandateId: string;
  mandate: Record<string, unknown>;
}

// ── Orders ───────────────────────────────────────────────────────────────────────────────────────────────────────

export type OrderState =
  | "HELD" // exchange: the shopper's card pre-authorisation holds B; own card: the agent is asking for a one-purchase mandate
  | "CARD_APPROVAL" // waiting for the shopper's passkey on the card's agent payment page
  | "BUYING" // the winning partner's agent is buying (failover to backups if declined)
  | "PLACED" // bought from the store in the partner's name, shipping to the shopper
  | "DELIVERED" // proof of delivery verified; the return window runs
  | "SETTLED" // return window over; the partner's yield released, the shopper's hold captured
  | "RETURNED" // fully or partly returned; the store confirmed and it is refunded
  | "FAILED"; // no partner could buy; the hold was voided

export interface Attempt {
  nodeRef: number;
  responseCode: string;
}

export interface Hold {
  heldMinor: number;
  releasedMinor: number;
  refundedMinor: number;
  state: string;
}

export interface Refund {
  fractionBps: number;
  buyerRefundMinor: number;
  merchantRefundMinor: number;
  partnerClawbackMinor: number;
  yieldVoidedMinor: number;
  feeReversedMinor: number;
}

/** A return the store has yet to confirm. It lapses at confirmByMs, and the partner is then paid. */
export interface Returning {
  fractionBps: number;
  openedAtMs: number;
  confirmByMs: number;
  /** Set once the shopper said it was sent back: it no longer lapses, and OfferMate decides unless the store confirms. */
  disputedAtMs?: number;
}

export interface OrderEvent {
  state: OrderState;
  atMs: number;
  note: string;
}

export interface Order {
  id: string;
  auctionId?: number;
  route: "exchange" | "own-card";
  product: { name: string; store: StoreId; kind: ProductKind; coupon?: CouponUse; deliveryMinor?: number; booking?: Booked; bill?: Billed };
  bank: string;
  state: OrderState;
  split: Split;
  /** Who bought it: the winning partner's node (exchange); absent when the shopper's own card bought it. */
  boughtBy?: number;
  attempts: Attempt[];
  slashedMinor: number;
  /** What the shopper is paid out of the partners' deposits when none of them bought it. */
  compensationMinor?: number;
  hold?: Hold;
  deliverTo: { name: string; city: string; pincode: string };
  yieldReleaseAtMs?: number;
  returning?: Returning;
  refund?: Refund;
  /** CARD_APPROVAL: the page where the shopper approves with the card's passkey. */
  cardApproval?: { url: string; expiresAtMs: number };
  /** The store has no connection for agents: the agent's own browser fills in its checkout page. */
  browserCheckout?: boolean;
  /** FAILED: what only the shopper can do at the store or their bank. */
  needsYou?: "SIGN_IN" | "ONE_TIME_CODE" | "BANK";
  /** own card: the store's order id, once placed. */
  storeOrderId?: string;
  events: OrderEvent[];
  createdAtMs: number;
}

export const ACTIVE: ReadonlySet<OrderState> = new Set(["HELD", "CARD_APPROVAL", "BUYING", "PLACED", "DELIVERED"]);

/** The signed proof chain of an order (exchange evidence): every step hashed and linked, sealed, witnessed. */
export interface Evidence {
  chain: string;
  sealed: boolean;
  artifacts: { seq: number; type: string; signal: string; hash: string; prevHash: string; postSeal: boolean }[];
  verdict: { hashes: boolean; links: boolean; seal: boolean; witnesses: boolean; notes: string[] };
}

// ── Cards, addresses, people ─────────────────────────────────────────────────────────────────────────────────────

/** A card enrolled with the agent PSP (its consent page takes the card; we hold a reference, never the number). */
export interface CardRef {
  ref: string;
  bank: string;
  network: "Visa" | "Mastercard" | "RuPay" | "Amex";
  last4: string;
}

/** The agent PSP's hosted page where the card is entered and the passkey made; the app opens it, never the number. */
export interface CardEnrolment {
  consentUrl: string;
  /** The page takes a card until then (single use). */
  expiresAtMs: number;
}

export interface Address {
  id: string;
  label: "Home" | "Work" | "Other";
  name: string;
  line: string;
  city: string;
  pincode: string;
  phone: string;
  isDefault: boolean;
}

export type AddressIn = Omit<Address, "id" | "isDefault">;

export interface Profile {
  name: string;
  /** Null when the sign-in carries no phone number. */
  phoneMasked: string | null;
  /** A development cluster: delivery can be simulated there (the store and carrier are simulators). */
  devCluster: boolean;
}

// ── The buying partner's agent ───────────────────────────────────────────────────────────────────────────────────

export type CustomAction = "APPROVE" | "REJECT" | "FLAG";

/** The partner's own rules (the exchange's custom DMN table): FEEL unary tests per field, first match wins. */
export interface CustomTable {
  fields: { key: string; label: string; type: "number" | "string" | "boolean"; expr: string }[];
  rules: { tests: Record<string, string>; action: CustomAction; message: string }[];
  defaultAction: CustomAction;
}

/**
 * The order attributes a rule can test (the exchange's built-ins and fr01-buy's default attributes): amount is the
 * card price in rupees, yieldPct the bid's yield as a share of it.
 */
export interface RuleOrder {
  amount: number;
  yieldPct: number;
  merchant: string;
  category: string;
  city: string;
}

export interface RuleCheck {
  ok: boolean;
  problems?: string[];
  outcome?: { action: CustomAction; message: string; rule: number };
}

export interface MandateIn {
  cardRef: string;
  limitMinor: number;
  maxPerOrderMinor: number;
  minYieldPct: number;
  validityDays: number;
  /** The version of the partner's notice they accepted; the service refuses any but the current one. */
  noticeVersion: string;
  /** What the card may earn in; all of it when left out. */
  areas?: AreaId[];
  customRules?: CustomTable;
}

export interface Mandate {
  mandateId: number;
  card: CardRef;
  /** AWAITING_CARD until the partner approves the card mandate their agent asked for (passkey, on the card's page). */
  status: "AWAITING_CARD" | "ACTIVE" | "PAUSED" | "REVOKED";
  budgetTotalMinor: number;
  budgetLeftMinor: number;
  maxPerOrderMinor: number;
  minYieldPct: number;
  /** The security deposit this mandate needs (a share of the budget, the pack's mandate_deposit_bps). */
  depositMinor: number;
  /** What is in escrow now: nothing before the card is approved, less after a declined order, nothing once returned. */
  depositHeldMinor: number;
  awards: number;
  yieldEarnedMinor: number;
  ageDays: number;
  validityDays: number;
  /** Net yield per IST day (yyyy-MM-dd → paise), last 30 days. */
  /** Left out: every area. */
  areas?: AreaId[];
  yieldByDay: Record<string, number>;
  /** What happened to it, oldest first; an order won adds what it earned. */
  history: MandateStep[];
  /** While AWAITING_CARD: the page where the partner approves the card mandate, and when that request lapses. */
  cardApproval?: { url: string; expiresAtMs: number };
}

export interface MandateStep { atMs: number; text: string; yieldMinor?: number }

/**
 * An order the partner won at a store with no agent protocol whose checkout wants the cardholder: they buy it on their own
 * phone, inside the time given, or the next partner is asked.
 */
export interface PartnerPurchase {
  id: string;
  state: "WAITING" | "STARTED";
  name: string;
  /** The store's name. */
  store: string;
  url?: string;
  /** Exactly what to pay at the store. */
  amountMinor: number;
  couponCode?: string;
  card?: CardRef;
  expiresAtMs: number;
  /** Where the store ships it: only once started. */
  address?: { name: string; line: string; city: string; pincode: string; phone: string };
  /** A recharge or bill: the number to pay for, only once started. */
  account?: string;
}

/** CARD: the bank declined; STORE: the price or stock changed there (costs nothing); OTHER: the partner won't. */
export type DeclineReason = "CARD" | "STORE" | "OTHER";

/** What buying for others means for the partner and their card; accepted before each mandate. */
export interface PartnerNotice {
  version: string;
  points: string[];
}

/** The partner's standing at the exchange and what their agent has done. */
export interface Partner {
  /** Verified by presenting a KYC credential from the wallet (OpenID4VP): adult, a masked UID digest; no Aadhaar. */
  kyc: { verified: boolean; claims: ("AgeAbove18" | "MaskedUID")[] };
  nodeRef?: number;
  tier: "COLD_START" | "ESTABLISHED" | "ENTERPRISE";
  /** Absent until the partner has verified deliveries. */
  reputation?: number;
  verifiedDeliveries: number;
  mandates: Mandate[];
  activity: { atMs: number; text: string; yieldMinor?: number }[];
  notice: PartnerNotice;
}

export interface KycRequest {
  requestId: string;
  /** The openid4vp:// link the wallet opens. */
  link: string;
}

export interface Notice {
  id: string;
  text: string;
  atMs: number;
  read: boolean;
}

/** Household bills (ADR-043). `available`: they can be paid here now; `simulated`: no real biller or bank is behind them. */
export interface Billers {
  available: boolean;
  billers: Biller[];
  bills: Bill[];
  simulated: boolean;
}

export interface Biller {
  id: string;
  name: string;
  category: string;
  /** What an account number looks like there. */
  accountFormat: string;
}

/** An account with a biller, and the monthly limit the shopper agreed to once in their bank's app. */
export interface Bill {
  id: string;
  billerId: string;
  billerName: string;
  category: string;
  /** Masked. */
  account: string;
  /** ASKED: the bank's app has the question; ACTIVE: agents pay each month inside the limit. */
  permission: "NONE" | "ASKED" | "ACTIVE" | "ENDED";
  limitMinor?: number;
  validUntilMs?: number;
  /** This month's bill; absent when nothing is due. */
  due?: Due;
  simulated: boolean;
}

export interface Due {
  /** "2026-12" */
  period: string;
  amountMinor: number;
  dueOn: string;
  /** WAITING: the bank asks the shopper to confirm; REFUSED: the money goes back. */
  state: "DUE" | "WAITING" | "PAYING" | "PAID" | "REFUSED";
  receipt?: string;
  /** Why it is not paid. */
  reason?: string;
}

export interface BillApproval {
  /** Opens the bank's app. */
  approvalUrl: string;
  expiresAtMs: number;
}

/** What the bank's app sent the shopper back with; no code when they said no. */
export interface BillReturn {
  state: string;
  code?: string;
  iss: string;
}

export class ApiError extends Error {
  constructor(readonly status: number, message: string, readonly problems: string[] = []) {
    super(message);
  }
}
