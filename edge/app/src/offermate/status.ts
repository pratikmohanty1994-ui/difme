// How an order's state reads to a shopper, and the steps its timeline shows.
import type { Order, OrderState } from "./model";

export const LABEL: Record<OrderState, string> = {
  HELD: "Payment held",
  BUYING: "Buying",
  PLACED: "On the way",
  DELIVERED: "Delivered",
  SETTLED: "Completed",
  RETURNED: "Returned",
  FAILED: "Not bought",
};

export const TONE: Record<OrderState, "" | "brand" | "good" | "warn" | "bad"> = {
  HELD: "brand",
  BUYING: "brand",
  PLACED: "brand",
  DELIVERED: "good",
  SETTLED: "good",
  RETURNED: "",
  FAILED: "bad",
};

/** The happy path of an order bought through the exchange or with the shopper's own card, in order. */
export function path(o: Pick<Order, "route">): OrderState[] {
  return o.route === "exchange" ? ["HELD", "BUYING", "PLACED", "DELIVERED", "SETTLED"] : ["BUYING", "PLACED", "DELIVERED", "SETTLED"];
}

export const STEP_TEXT: Record<OrderState, string> = {
  HELD: "Payment held on your card",
  BUYING: "A partner's agent is buying it",
  PLACED: "Ordered, on the way",
  DELIVERED: "Delivered, proof checked",
  SETTLED: "Return window closed",
  RETURNED: "Returned",
  FAILED: "Not bought, hold released",
};

/** 0..1 along the happy path (for the progress bar on order cards). */
export function progress(o: Pick<Order, "route" | "state">): number {
  const p = path(o);
  const i = p.indexOf(o.state);
  return i < 0 ? 1 : (i + 1) / p.length;
}
