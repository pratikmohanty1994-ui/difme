// The simulated banks and stores of the profile offermate-sim (ADR-045; services/scheme-sim/internal/samplemarket), read as
// real ones are: the same readers, the same robots.txt rules. All names are made up. Used only when OFFER_SAMPLES is set.
import { headed, linked, type Source } from "../src/offermate/offers";
import { csvFeed, jsonFeed, type StoreSource } from "./store-feeds";

const DOMAIN = "difme.local", at = (site: string, path: string) => `https://${site}-sim.${DOMAIN}${path}`;

export const SAMPLE_STORES = ["Maple", "Harbour", "Cedar", "Quartz"].map((n) => ({ id: n.toLowerCase(), name: `${n} Sample Store`, hosts: [`${n.toLowerCase()}-sim.${DOMAIN}`] }));

export const SAMPLE_BANKS: Source[] = [
  { bank: "Sample Bank North", url: at("north-bank", "/offers"), read: linked(/^\/offers\/[\w-]+-\d+$/, /^about the offer$/i, /^offer ends$/i) },
  { bank: "Sample Bank South", url: at("south-bank", "/offers"), read: headed() },
  { bank: "Sample Bank West", url: at("west-bank", "/offers"), read: headed() },      // its robots.txt allows nothing: never read
];

export const SAMPLE_FEEDS: StoreSource[] = [
  { store: "maple", url: at("maple", "/feed/products.json"), read: jsonFeed },
  { store: "harbour", url: at("harbour", "/feed/products.csv"), read: csvFeed },
  { store: "cedar", url: at("cedar", "/feed/products.json"), read: jsonFeed },        // refuses too
  { store: "quartz", url: at("quartz", "/feed/products.json"), read: jsonFeed },
];

/** Fetches a sample site where it runs in the cluster. `origin`: "http://{host}.sample-market.svc:8080"; no other host is changed. */
export const inCluster = (origin: string, get: typeof fetch = fetch): typeof fetch => (url, init) => {
  const u = new URL(String(url)), host = u.hostname.endsWith(`-sim.${DOMAIN}`) && u.hostname.slice(0, -DOMAIN.length - 1);
  if (!host) throw new Error("Not a sample site.");
  return get(new URL(u.pathname + u.search, origin.replace("{host}", host)), init);
};
