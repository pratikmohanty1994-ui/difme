// OfferMate's contract with offermate-svc (/v1/offermate/, ADR-042). Money is in paise (integers) on the wire and in
// the app; only the screens show rupees. Identifiers are opaque strings from the service.

export type StoreId = "amazon" | "flipkart" | "myntra" | "meesho";

export interface Store {
  id: StoreId;
  name: string;
  /** The store's own site; product links are recognised against these hosts only. */
  hosts: string[];
  home: string;
}

/** A card offer the store runs with a bank: pct off, at most capMinor, on orders of at least minOrderMinor. */
export interface Offer {
  id: string;
  store: StoreId;
  bank: string;
  pct: number;
  capMinor: number;
  minOrderMinor: number;
}

export interface Product {
  id: string;
  name: string;
  category: string;
  store: StoreId;
  listMinor: number;
  /** Which picture to draw (no store images are shipped). */
  kind: ProductKind;
}

export type ProductKind = "phone" | "laptop" | "washer" | "headphones" | "tv" | "shoe" | "watch" | "tablet" | "kurta" | "home" | "other";

export interface Catalog {
  stores: Store[];
  offers: Offer[];
  products: Product[];
  /** True while offers and products are samples, not a live feed; the screens say so. */
  sample: boolean;
}

/** A product named by a pasted link: the store is known; the title and price come from the shopper. */
export interface LinkedProduct {
  store: StoreId;
  url: string;
  title: string;
  listMinor: number;
}

export interface Quote {
  id: string;
  product: { name: string; store: StoreId; url?: string };
  offer: Offer;
  listMinor: number;
  discountMinor: number;
  feeMinor: number;
  /** The cardholder's earning on this order (shown to earners, part of the price the shopper pays). */
  earnMinor: number;
  payMinor: number;
  saveMinor: number;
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

export type PayMethod = "upi" | "card";

export type OrderState =
  | "AWAITING_PAYMENT" // created; the shopper has not approved the payment yet
  | "IN_ESCROW" // paid; held by the payment partner, waiting for a cardholder
  | "PLACED" // a cardholder's agent (or the cardholder) placed it with the store
  | "SHIPPED"
  | "DELIVERED" // delivered; money released after the shopper confirms (or the window passes)
  | "COMPLETED"
  | "CANCELLED"
  | "REFUNDED"
  | "DISPUTED";

export type Fulfilment = "agent" | "manual";

export interface OrderEvent {
  state: OrderState;
  atMs: number;
  note: string;
}

export interface Order {
  id: string;
  quote: Quote;
  state: OrderState;
  payMethod: PayMethod;
  deliverTo: { name: string; city: string; pincode: string };
  /** How it was placed, once it was: by a cardholder's agent (card on file) or by a cardholder (manual). */
  fulfilment?: Fulfilment;
  storeOrderId?: string;
  trackingUrl?: string;
  refundMinor: number;
  events: OrderEvent[];
  createdAtMs: number;
}

export const ACTIVE: ReadonlySet<OrderState> = new Set(["AWAITING_PAYMENT", "IN_ESCROW", "PLACED", "SHIPPED", "DELIVERED", "DISPUTED"]);

export interface Profile {
  name: string;
  phoneMasked: string;
  shopper: boolean;
  earner: boolean;
  upiId?: string;
  panMasked?: string;
  /** Payouts go only to a UPI ID in the earner's own verified name. */
  payoutVerified: boolean;
}

/** A card on file. The number is entered in the payment partner's secure form and vaulted there; we hold a token. */
export interface Card {
  id: string;
  bank: string;
  network: "Visa" | "Mastercard" | "RuPay" | "Amex";
  last4: string;
  monthlyLimitMinor: number;
  usedMinor: number;
}

export type MandateStatus = "ACTIVE" | "PAUSED" | "REVOKED";

/** What the earner's agent may do with their cards (an exchange mandate). */
export interface EarnRules {
  status: MandateStatus;
  perOrderMaxMinor: number;
  monthlyLimitMinor: number;
  minEarnPct: number;
  stores: StoreId[];
  /** Also show requests to place by hand when no agent can place them. */
  manual: boolean;
}

export interface EarnSummary {
  cards: Card[];
  rules: EarnRules | null;
  earnedMinor: number;
  onTheWayMinor: number;
  ordersPlaced: number;
}

/** A shopper's order waiting for a cardholder to place it by hand. Only the city is shown until it is claimed. */
export interface ManualRequest {
  id: string;
  product: string;
  store: StoreId;
  bank: string;
  orderMinor: number;
  earnMinor: number;
  city: string;
  /** How long a claim holds the request for you. */
  claimMinutes: number;
}

export interface Claim {
  id: string;
  request: ManualRequest;
  deliverTo: { name: string; line: string; city: string; pincode: string; phone: string };
  storeUrl: string;
  expiresAtMs: number;
  state: "CLAIMED" | "SUBMITTED" | "VERIFIED" | "RELEASED" | "EXPIRED";
}

export interface ProofIn {
  storeOrderId: string;
  amountMinor: number;
  cardLast4: string;
  pincode: string;
  trackingUrl?: string;
}

export interface ProofCheck {
  ok: boolean;
  problems: string[];
  claim: Claim;
}

export interface Payout {
  id: string;
  amountMinor: number;
  tdsMinor: number;
  atMs: number;
  upiId: string;
}

export interface Earning {
  orderId: string;
  product: string;
  earnMinor: number;
  state: "ON_THE_WAY" | "EARNED";
  atMs: number;
}

export interface Earnings {
  items: Earning[];
  payouts: Payout[];
}

export interface Notice {
  id: string;
  text: string;
  atMs: number;
  read: boolean;
}

export class ApiError extends Error {
  constructor(readonly status: number, message: string, readonly problems: string[] = []) {
    super(message);
  }
}
