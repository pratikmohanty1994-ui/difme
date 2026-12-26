// `node --test website/test.mjs` (Node 22.18+, which reads TypeScript): the default and another brand build, bad ones are
// refused, every inside link has a page, nothing loads from another site, and the savings rule is the app's.
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

const here = dirname(fileURLToPath(import.meta.url));
const base = JSON.parse(readFileSync(join(here, "brand.json"), "utf8"));
function build(change = {}) {
  const dir = mkdtempSync(join(tmpdir(), "site-"));
  writeFileSync(join(dir, "brand.json"), JSON.stringify({ ...base, ...change }));
  execFileSync(process.execPath, [join(here, "build.mjs"), join(dir, "brand.json"), join(dir, "out")], { stdio: "pipe" });
  return join(dir, "out");
}
const pages = (out) => readdirSync(out).filter((f) => f.endsWith(".html")).map((f) => [f, readFileSync(join(out, f), "utf8")]);

test("links lead somewhere and nothing loads from another site", () => {
  const out = build();
  for (const [file, html] of pages(out)) {
    for (const [, tag, url] of html.matchAll(/<(\w+)[^>]*?\s(?:href|src)="([^"]+)"/g)) {
      if (tag !== "a") assert.ok(!url.includes(":"), `${file} loads ${url}`);
      if (url.includes(":")) continue;
      const [path, id] = url.split("#");
      assert.ok(existsSync(join(out, path || file)), `${file}: ${url}`);
      if (id) assert.ok(readFileSync(join(out, path || file), "utf8").includes(`id="${id}"`), `${file}: ${url}`);
    }
  }
});

test("another company's name replaces ours everywhere but the platform credit", () => {
  const all = pages(build({ company: "Acme <Pay>", product: "AcmeBuy", growProduct: "AcmeGrow", agent: "Ace", links: {}, preview: "" }));
  for (const [file, html] of all) {
    assert.ok(html.includes("Acme &lt;Pay&gt;") && !html.includes("Acme <Pay>"), file);
    assert.ok(!/OfferMate|CrestMate|ShopBot|\{\{/.test(html), file);
    assert.equal(html.replace("the open source DIFME platform", "").includes("DIFME"), false, file);
  }
});

test("an unreadable colour, an unsafe link and a missing name stop the build", () => {
  assert.throws(() => build({ colors: { ...base.colors, primary: "#ffee88" } }), /hard to read/);
  assert.throws(() => build({ links: { app: "javascript:alert(1)" } }), /https or mailto/);
  assert.throws(() => build({ product: "" }), /product is missing/);
});

test("the savings example follows the app's rule", async () => {
  const { exchangeBounds } = await import("../edge/app/src/offermate/money.ts");
  const box = vm.createContext({ document: { getElementById: () => null, querySelectorAll: () => [] } });
  vm.runInContext(readFileSync(join(here, "assets/site.js"), "utf8"), box);
  for (const price of [2000, 2500, 10_000, 33_500, 100_000]) for (const pct of [5, 10, 17, 25]) {
    const app = exchangeBounds({ pct, capMinor: 1e12, minOrderMinor: 0 }, price * 100);
    const site = vm.runInContext(`split(${price}, ${pct})`, box);
    if (!app) { assert.ok(site.earns <= 0, `${price} at ${pct}%`); continue; }
    for (const [a, s] of [[app.feeMinor, site.fee], [app.saveAtLeastMinor, site.keep], [app.payAtMostMinor, site.pay], [app.maxYieldMinor, site.earns]])
      assert.ok(Math.abs(a - s * 100) <= 1, `${price} at ${pct}%: app ${a}, site ${s * 100}`);
  }
});
