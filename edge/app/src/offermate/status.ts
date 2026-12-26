// How an order's state reads to a shopper, and the steps its timeline shows.
import type { Order, OrderState } from "./model";

const LABEL: Record<OrderState, string> = {
  HELD: "Preparing",
  CARD_APPROVAL: "Approve on your card",
  BUYING: "Buying",
  PLACED: "On the way",
  DELIVERED: "Delivered",
  SETTLED: "Completed",
  RETURNED: "Returned",
  FAILED: "Not bought",
};

export const TONE: Record<OrderState, "" | "brand" | "good" | "warn" | "bad"> = {
  HELD: "brand",
  CARD_APPROVAL: "warn",
  BUYING: "brand",
  PLACED: "brand",
  DELIVERED: "good",
  SETTLED: "good",
  RETURNED: "",
  FAILED: "bad",
};

const STEP_TEXT: Record<OrderState, string> = {
  HELD: "Order placed with your agents",
  CARD_APPROVAL: "Approved with your card's passkey",
  BUYING: "A partner's agent is buying it",
  PLACED: "Ordered, on the way",
  DELIVERED: "Delivered, proof checked",
  SETTLED: "Return window closed",
  RETURNED: "Returned",
  FAILED: "Not bought, hold released",
};

/** Own card: no hold and no partner; the agent asks the card's agent payment service, then buys at the store. */
const OWN_CARD: Partial<Record<OrderState, [label: string, step: string]>> = {
  BUYING: ["Buying", "Your agent is buying it with your card"],
  PLACED: ["Ordered", "Ordered; the store delivers"],
  FAILED: ["Not bought", "Not bought, nothing charged"],
};

/** A booking (ADR-047): nothing is shipped, it takes place. */
const BOOKED: Partial<Record<OrderState, [label: string, step: string]>> = {
  BUYING: ["Booking", "Being booked"],
  PLACED: ["Booked", "Booked, in your name"],
  DELIVERED: ["Done", "It took place"],
  SETTLED: ["Completed", "7 days over, partner paid"],
  FAILED: ["Not booked", "Not booked, nothing charged"],
};

const PAID: typeof BOOKED = {
  BUYING: ["Paying", "Being paid"],
  PLACED: ["Paid", "Paid at the site"],
  DELIVERED: ["Confirmed", "The biller has it"],
  SETTLED: ["Completed", "Partner paid, a day after the biller confirmed"],
  FAILED: ["Not paid", "Not paid, nothing charged"],
};
type Named = Pick<Order, "route"> & { product?: Pick<Order["product"], "booking" | "bill"> };
const words = (o: Named) => (o.product?.booking ? BOOKED : o.product?.bill ? PAID : {});
export function label(o: Named & Pick<Order, "state">): string {
  return words(o)[o.state]?.[0] || (o.route === "own-card" && OWN_CARD[o.state]?.[0]) || LABEL[o.state];
}

export function stepText(o: Named, s: OrderState): string {
  return words(o)[s]?.[1] || (o.route === "own-card" && OWN_CARD[s]?.[1]) || STEP_TEXT[s];
}

/** The happy path of an order bought through the exchange or with the shopper's own card, in order. */
export function path(o: Pick<Order, "route" | "state" | "events">): OrderState[] {
  // inside a budget the card approved once, so an order goes past CARD_APPROVAL unless the card's service asks again
  const card = o.events.some((e) => e.state === "CARD_APPROVAL");
  if (o.state === "FAILED") return [...new Set(o.events.map((e) => e.state))];
  return ["HELD", ...(card ? (["CARD_APPROVAL"] as const) : []), "BUYING", "PLACED", ...(o.route === "exchange" ? (["DELIVERED", "SETTLED"] as const) : [])];
}

/** 0..1 along the happy path (for the progress bar on order cards). */
export function progress(o: Pick<Order, "route" | "state" | "events">): number {
  const p = path(o);
  const i = p.indexOf(o.state);
  return i < 0 ? 1 : (i + 1) / p.length;
}
