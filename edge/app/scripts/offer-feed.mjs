// The offer feed (ADR-045): reads the banks' public offer pages once a day with the app's own reader, and serves what it
// found to offermate-svc as JSON. It keeps nothing about anyone: no shopper, product or search ever reaches it.
//   OFFER_BANKS    comma-separated banks to read, by name (empty: none, the default)
//   OFFER_SAMPLES  the simulated banks and stores instead, at "http://{host}.sample-market.svc:8080" (profile offermate-sim);
//                  they change often, so they are read every OFFER_EVERY_S seconds (60). Never together with OFFER_BANKS.
//   PORT           8096
// Bundled by deploy/images/offer-feed/Dockerfile.
import { createServer } from "node:http";
import { collect, SOURCES } from "../src/offermate/offers.ts";
import { politeReader } from "../src/offermate/robots.ts";
import { STORES } from "../src/offermate/stores.ts";
import { inCluster, SAMPLE_BANKS, SAMPLE_FEEDS, SAMPLE_STORES } from "./sample-sources.ts";
import { collectStores } from "./store-feeds.ts";

const HOUR = 3_600_000;
const names = (process.env.OFFER_BANKS ?? "").split(",").map((s) => s.trim()).filter(Boolean), samples = process.env.OFFER_SAMPLES ?? "";
const every = Number(process.env.OFFER_EVERY_S ?? 60) * 1000;
const stop = (why) => { console.error(why); process.exit(1); };
const unknown = names.filter((n) => !SOURCES.some((s) => s.bank === n));
if (unknown.length) stop(`OFFER_BANKS: no reader for ${unknown.join(", ")}; there is one for ${SOURCES.map((s) => s.bank).join(", ")}`);
if (samples && names.length) stop("OFFER_SAMPLES and OFFER_BANKS: real offers never mix with simulated ones");
if (samples && !/^http:\/\/\{host\}\.[a-z0-9.-]+(:\d+)?$/.test(samples)) stop("OFFER_SAMPLES: http://{host}.<namespace>.svc:<port>");
if (samples && !(every >= 5_000)) stop("OFFER_EVERY_S: at least 5");
const sources = samples ? SAMPLE_BANKS : SOURCES.filter((s) => names.includes(s.bank));
const stores = samples ? SAMPLE_STORES : STORES, feeds = samples ? SAMPLE_FEEDS : [];
let feed = { atMs: 0, offers: [], sources: [] };

async function round() {
  const hosts = [...sources, ...feeds].map((s) => new URL(s.url).hostname);
  const read = politeReader(hosts, "OfferMate/1.0 (reads public offer pages once a day)", samples ? inCluster(samples) : fetch);
  const [offers, shops] = await Promise.all([collect(read, stores, feed, Date.now(), sources), collectStores(read, feeds, feed.stores)]);
  const said = JSON.stringify([feed.sources, feed.stores?.map((s) => s.error)]);
  feed = samples ? { ...offers, stores: shops, simulated: true } : offers;
  if (said !== JSON.stringify([feed.sources, feed.stores?.map((s) => s.error)])) {
    for (const s of feed.sources) console.log(`${s.bank}: ${s.offers} offers${s.error ? ` (kept from before: ${s.error})` : ""}`);
    for (const s of shops) console.log(`${s.store}: ${s.products.length} products, ${s.coupons.length} codes${s.error ? ` (kept from before: ${s.error})` : ""}`);
  }
  // a bank that couldn't be read is tried again sooner, but never in a tight loop; the time varies so installs don't line up
  setTimeout(round, samples ? every : (feed.sources.some((s) => s.error) ? 6 : 24) * HOUR + Math.random() * HOUR);
}

const server = createServer((req, res) => {
  const path = req.method === "GET" ? req.url : "";
  if (path === "/healthz") return res.writeHead(200).end("ok");
  if (path !== "/v1/offers") return res.writeHead(404).end();
  res.writeHead(200, { "Content-Type": "application/json", "Cache-Control": "no-store" }).end(JSON.stringify(feed));
});
const reads = samples ? "reading the simulated banks and stores" : names.length ? `reading ${names.join(", ")}` : "OFFER_BANKS is empty: no bank is read";
server.listen(Number(process.env.PORT ?? 8096), () => console.log(reads));
for (const s of ["SIGTERM", "SIGINT"]) process.on(s, () => process.exit(0));      // nothing to save
if (sources.length) await round();
