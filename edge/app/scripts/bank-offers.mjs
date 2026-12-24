// Reads the banks' public offer pages once, with the app's own reader (src/offermate/offers.ts), so a new install has
// live offers before the phone reads them itself. Run before `vite build`; the file is never committed.
// A bank that can't be read is left out; the build goes on without it.
import { mkdir, writeFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { createServer } from "vite";

const root = fileURLToPath(new URL("..", import.meta.url));
const vite = await createServer({ root, configFile: false, appType: "custom", logLevel: "error", server: { middlewareMode: true, hmr: false, ws: false } });
try {
  const { collect } = await vite.ssrLoadModule("/src/offermate/offers.ts");
  const { STORES } = await vite.ssrLoadModule("/src/offermate/stores.ts");
  const read = async (url) => {
    const r = await fetch(url, { headers: { "User-Agent": "OfferMate/build (reads public offer pages once)", Accept: "text/html" }, signal: AbortSignal.timeout(30_000) });
    if (!r.ok) throw new Error(`HTTP ${r.status}`);
    return r.text();
  };
  const feed = await collect(read, STORES, null);
  for (const s of feed.sources) console.log(`${s.bank}: ${s.error ?? `${s.offers} offers`}`);
  await mkdir(new URL("../src/offermate/generated/", import.meta.url), { recursive: true });
  await writeFile(new URL("../src/offermate/generated/bank-offers.json", import.meta.url), JSON.stringify(feed));
} finally {
  await vite.close();
}
