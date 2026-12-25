// What OfferMate covers, in both directions: a shopper's agents find the best price in every area, and a buying partner
// picks the areas their card may earn in.
import type { Component } from "vue";
import { BedDouble, Car, Clapperboard, Plane, Receipt, ShoppingBag, ShoppingBasket, Smartphone } from "@lucide/vue";
import type { AreaId, Product } from "./model";
import { isRecharge } from "./bills";

export const AREAS: { id: AreaId; name: string; icon: Component }[] = [
  { id: "shopping", name: "Shopping", icon: ShoppingBag },
  { id: "quick", name: "Groceries, medicines", icon: ShoppingBasket },
  { id: "travel", name: "Flights, buses", icon: Plane },
  { id: "stay", name: "Hotels", icon: BedDouble },
  { id: "outing", name: "Movies, dining", icon: Clapperboard },
  { id: "ride", name: "Cabs", icon: Car },
  { id: "recharge", name: "Recharges", icon: Smartphone },
  { id: "bill", name: "Bills", icon: Receipt },
];
export const areaName = (id: AreaId): string => AREAS.find((a) => a.id === id)?.name ?? id;

/** The area a purchase belongs to; the service works it out the same way (agent/Areas.java). */
export function areaOf(p: Pick<Product, "kind"> & { booking?: { sort: string }; bill?: { sort: string } }): AreaId {
  const s = p.booking?.sort;
  if (s) return s === "stay" ? "stay" : s === "movie" || s === "dining" ? "outing" : s === "ride" ? "ride" : "travel";
  if (p.bill) return isRecharge(p.bill.sort as never) ? "recharge" : "bill";
  return p.kind === "grocery" || p.kind === "medicine" ? "quick" : "shopping";
}
