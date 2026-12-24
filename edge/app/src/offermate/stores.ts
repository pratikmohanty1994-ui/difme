// The stores OfferMate knows, and their display names for places without the catalogue at hand.
import type { Store } from "./model";

export const STORES: Store[] = [
  { id: "amazon", name: "Amazon", hosts: ["amazon.in", "amzn.in"] },
  { id: "flipkart", name: "Flipkart", hosts: ["flipkart.com", "fkrt.it"], earns: true },
  { id: "myntra", name: "Myntra", hosts: ["myntra.com"], earns: true },
  { id: "meesho", name: "Meesho", hosts: ["meesho.com"] },
  { id: "nykaa", name: "Nykaa", hosts: ["nykaa.com"] },
  { id: "croma", name: "Croma", hosts: ["croma.com"] },
  { id: "jiomart", name: "JioMart", hosts: ["jiomart.com"] },
  { id: "blinkit", name: "Blinkit", hosts: ["blinkit.com"] },
  { id: "zepto", name: "Zepto", hosts: ["zepto.com", "zeptonow.com"] },
  { id: "instamart", name: "Instamart", hosts: ["swiggy.com"] },
  { id: "bigbasket", name: "BigBasket", hosts: ["bigbasket.com"] },
];
const NAMES = new Map(STORES.map((s) => [s.id as string, s.name]));
/** Stores that deliver in minutes, shown apart from the others. */
export const QUICK = new Set(["blinkit", "zepto", "instamart", "bigbasket"]);

export function storeName(id: string): string {
  return NAMES.get(id) ?? id;
}
