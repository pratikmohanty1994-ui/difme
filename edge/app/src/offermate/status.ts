// How an order's state reads to a shopper, and the steps its timeline shows.
import type { Order, OrderState } from "./model";

const LABEL: Record<OrderState, string> = {
  HELD: "Payment held",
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
  HELD: "Payment held on your card",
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
  HELD: ["Preparing", "Order placed with your agents"],
  BUYING: ["Buying", "Your agent is buying it with your card"],
  PLACED: ["Ordered", "Ordered; the store delivers"],
  FAILED: ["Not bought", "Not bought, nothing charged"],
};

export function label(o: Pick<Order, "route" | "state">): string {
  return (o.route === "own-card" && OWN_CARD[o.state]?.[0]) || LABEL[o.state];
}

export function stepText(o: Pick<Order, "route">, s: OrderState): string {
  return (o.route === "own-card" && OWN_CARD[s]?.[1]) || STEP_TEXT[s];
}

/** The happy path of an order bought through the exchange or with the shopper's own card, in order. */
export function path(o: Pick<Order, "route">): OrderState[] {
  return o.route === "exchange" ? ["HELD", "BUYING", "PLACED", "DELIVERED", "SETTLED"] : ["HELD", "CARD_APPROVAL", "BUYING", "PLACED"];
}

/** 0..1 along the happy path (for the progress bar on order cards). */
export function progress(o: Pick<Order, "route" | "state">): number {
  const p = path(o);
  const i = p.indexOf(o.state);
  return i < 0 ? 1 : (i + 1) / p.length;
}
