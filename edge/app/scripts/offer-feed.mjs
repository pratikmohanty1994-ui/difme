// The offer feed (ADR-045): reads the banks' public offer pages once a day with the app's own reader, and serves what it
// found to offermate-svc as JSON. It keeps nothing about anyone: no shopper, product or search ever reaches it.
//   OFFER_BANKS  comma-separated banks to read, by name (empty: none, the default)
//   PORT         8096
// Bundled by deploy/images/offer-feed/Dockerfile.
import { createServer } from "node:http";
import { collect, SOURCES } from "../src/offermate/offers.ts";
import { politeReader } from "../src/offermate/robots.ts";
import { STORES } from "../src/offermate/stores.ts";

const HOUR = 3_600_000;
const names = (process.env.OFFER_BANKS ?? "").split(",").map((s) => s.trim()).filter(Boolean);
const unknown = names.filter((n) => !SOURCES.some((s) => s.bank === n));
if (unknown.length) {
  console.error(`OFFER_BANKS: no reader for ${unknown.join(", ")}; there is one for ${SOURCES.map((s) => s.bank).join(", ")}`);
  process.exit(1);
}
const sources = SOURCES.filter((s) => names.includes(s.bank));
let feed = { atMs: 0, offers: [], sources: [] };

async function round() {
  const read = politeReader(sources.map((s) => new URL(s.url).hostname), "OfferMate/1.0 (reads public offer pages once a day)");
  feed = await collect(read, STORES, feed, Date.now(), sources);
  for (const s of feed.sources) console.log(`${s.bank}: ${s.offers} offers${s.error ? ` (kept from before: ${s.error})` : ""}`);
  // a bank that couldn't be read is tried again sooner, but never in a tight loop; the time varies so installs don't line up
  setTimeout(round, (feed.sources.some((s) => s.error) ? 6 : 24) * HOUR + Math.random() * HOUR);
}

const server = createServer((req, res) => {
  const path = req.method === "GET" ? req.url : "";
  if (path === "/healthz") return res.writeHead(200).end("ok");
  if (path !== "/v1/offers") return res.writeHead(404).end();
  res.writeHead(200, { "Content-Type": "application/json", "Cache-Control": "no-store" }).end(JSON.stringify(feed));
});
server.listen(Number(process.env.PORT ?? 8096), () => console.log(names.length ? `reading ${names.join(", ")}` : "OFFER_BANKS is empty: no bank is read"));
for (const s of ["SIGTERM", "SIGINT"]) process.on(s, () => process.exit(0));      // nothing to save
if (sources.length) await round();
