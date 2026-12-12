// How an order's state reads to a shopper, and the steps its timeline shows.
import type { OrderState } from "./model";

export const LABEL: Record<OrderState, string> = {
  AWAITING_PAYMENT: "Waiting for payment",
  IN_ESCROW: "Finding a cardholder",
  PLACED: "Ordered",
  SHIPPED: "On the way",
  DELIVERED: "Delivered",
  COMPLETED: "Completed",
  CANCELLED: "Cancelled",
  REFUNDED: "Refunded",
  DISPUTED: "Problem reported",
};

export const TONE: Record<OrderState, "" | "brand" | "good" | "warn" | "bad"> = {
  AWAITING_PAYMENT: "warn",
  IN_ESCROW: "brand",
  PLACED: "brand",
  SHIPPED: "brand",
  DELIVERED: "good",
  COMPLETED: "good",
  CANCELLED: "",
  REFUNDED: "",
  DISPUTED: "bad",
};

/** The happy path, in order; the timeline marks each as done, now or to come. */
export const PATH: OrderState[] = ["IN_ESCROW", "PLACED", "SHIPPED", "DELIVERED", "COMPLETED"];

export const STEP_TEXT: Record<string, string> = {
  IN_ESCROW: "Paid into escrow",
  PLACED: "Ordered from the store",
  SHIPPED: "Shipped",
  DELIVERED: "Delivered",
  COMPLETED: "Payment released",
};

/** 0..1 along the happy path (for the progress bar on order cards). */
export function progress(state: OrderState): number {
  const i = PATH.indexOf(state);
  return i < 0 ? 0 : (i + 1) / PATH.length;
}
