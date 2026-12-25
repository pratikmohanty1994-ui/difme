// The stores OfferMate knows, and their display names for places without the catalogue at hand.
import { shallowReactive } from "vue";
import type { Store } from "./model";

export const STORES: Store[] = [
  { id: "amazon", name: "Amazon", hosts: ["amazon.in", "amzn.in"], agentPays: true },
  { id: "flipkart", name: "Flipkart", hosts: ["flipkart.com", "fkrt.it"], agentPays: true, earns: true },
  { id: "myntra", name: "Myntra", hosts: ["myntra.com"], agentPays: true, earns: true, cashback: true },
  { id: "meesho", name: "Meesho", hosts: ["meesho.com"], agentPays: true },
  { id: "nykaa", name: "Nykaa", hosts: ["nykaa.com"], agentPays: true },
  { id: "croma", name: "Croma", hosts: ["croma.com"], agentPays: true },
  { id: "jiomart", name: "JioMart", hosts: ["jiomart.com"], agentPays: true },
  { id: "blinkit", name: "Blinkit", hosts: ["blinkit.com"] },
  { id: "zepto", name: "Zepto", hosts: ["zepto.com", "zeptonow.com"] },
  { id: "instamart", name: "Instamart", hosts: ["swiggy.com"] },
  { id: "bigbasket", name: "BigBasket", hosts: ["bigbasket.com"] },
];
const NAMES = shallowReactive(new Map(STORES.map((s) => [s.id as string, s.name])));
/** The operator's catalogue names its stores: those it has count, over the names above. */
export function learnStores(stores: Store[]) {
  for (const s of stores) NAMES.set(s.id, s.name);
}
/** Stores that deliver in minutes, shown apart from the others. */
export const QUICK = new Set(["blinkit", "zepto", "instamart", "bigbasket"]);

export function storeName(id: string): string {
  return NAMES.get(id) ?? id;
}
