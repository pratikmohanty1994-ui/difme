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
  { id: "blinkit", name: "Blinkit", hosts: ["blinkit.com"], agentPays: true },
  { id: "zepto", name: "Zepto", hosts: ["zepto.com", "zeptonow.com"], agentPays: true },
  { id: "instamart", name: "Instamart", hosts: ["swiggy.com"], agentPays: true },
  { id: "bigbasket", name: "BigBasket", hosts: ["bigbasket.com"], agentPays: true },
  { id: "makemytrip", name: "MakeMyTrip", hosts: ["makemytrip.com"], agentPays: true, earns: true },
  { id: "goibibo", name: "Goibibo", hosts: ["goibibo.com"], agentPays: true, earns: true },
  { id: "skyscanner", name: "Skyscanner", hosts: ["skyscanner.co.in", "skyscanner.net"] },
  { id: "irctc", name: "IRCTC", hosts: ["irctc.co.in"] },
  { id: "redbus", name: "redBus", hosts: ["redbus.in"], agentPays: true, earns: true },
  { id: "bookmyshow", name: "BookMyShow", hosts: ["bookmyshow.com"], agentPays: true },
  { id: "district", name: "District by Zomato", hosts: ["district.in", "zomato.com"], agentPays: true },
  { id: "dineout", name: "Swiggy Dineout", hosts: ["dineout.co.in"], agentPays: true },
  { id: "paytm", name: "Paytm", hosts: ["paytm.com"], agentPays: true },
  { id: "mobikwik", name: "MobiKwik", hosts: ["mobikwik.com"], agentPays: true },
  { id: "freecharge", name: "Freecharge", hosts: ["freecharge.in"], agentPays: true },
  { id: "apollo", name: "Apollo 24x7", hosts: ["apollo247.com"], agentPays: true },
  { id: "pharmeasy", name: "PharmEasy", hosts: ["pharmeasy.in"], agentPays: true },
  { id: "onemg", name: "Tata 1mg", hosts: ["1mg.com"], agentPays: true },
  { id: "ondc", name: "ONDC rides", hosts: ["ondc.org"], agentPays: true },
];
const NAMES = shallowReactive(new Map(STORES.map((s) => [s.id as string, s.name])));
/** The operator's catalogue names its stores: those it has count, over the names above. */
export function learnStores(stores: Store[]) {
  for (const s of stores) NAMES.set(s.id, s.name);
}
/** Stores that deliver in minutes, shown apart from the others. */
export const QUICK = new Set(["blinkit", "zepto", "instamart", "bigbasket"]);

/** Pharmacies, and sites for recharges and bills. */
export const PHARMACIES = new Set(["apollo", "pharmeasy", "onemg"]);
export const PAY_SITES = new Set(["paytm", "mobikwik", "freecharge"]);
/** Sites that sell bookings (the concierge), shown apart from the shops. */
export const BOOKING_SITES = new Set(["makemytrip", "goibibo", "skyscanner", "irctc", "redbus", "bookmyshow", "district", "dineout", "ondc"]);

export function storeName(id: string): string {
  return NAMES.get(id) ?? id;
}
