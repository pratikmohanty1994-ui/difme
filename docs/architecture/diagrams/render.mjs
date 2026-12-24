// Renders every *.mmd in this folder to a PNG next to it, so the diagrams show in any Markdown viewer
// (not only those that run Mermaid). Edit the .mmd, then run from the repository root:
//   NODE_PATH=$(npm root -g) node docs/architecture/diagrams/render.mjs
// Needs Playwright with Chromium. Mermaid is pinned; a parse error fails the run and names the file.
import { createRequire } from "node:module";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const MERMAID = "https://cdn.jsdelivr.net/npm/mermaid@11.4.1/dist/mermaid.min.js";
const dir = path.dirname(fileURLToPath(import.meta.url));
const { chromium } = createRequire(import.meta.url)("playwright");

const files = fs.readdirSync(dir).filter((f) => f.endsWith(".mmd")).sort();
const browser = await chromium.launch();
const page = await browser.newPage({ deviceScaleFactor: 2, viewport: { width: 1600, height: 1200 } });
await page.setContent('<html><body style="margin:0;background:#fff"><div id="d" style="display:inline-block;padding:16px"></div></body></html>');
await page.addScriptTag({ url: MERMAID });
await page.evaluate(() => mermaid.initialize({ startOnLoad: false, theme: "default", securityLevel: "strict" }));

let failed = 0;
for (const f of files) {
  const code = fs.readFileSync(path.join(dir, f), "utf8");
  const err = await page.evaluate(async (c) => {
    try {
      await mermaid.parse(c);
      const { svg } = await mermaid.render("g" + Math.random().toString(36).slice(2), c);
      document.getElementById("d").innerHTML = svg;
      // Mermaid sizes the drawing to its container (width 100%): give it its own width, or the text is too small to read
      const e = document.querySelector("#d svg"), { width, height } = e.viewBox.baseVal;
      e.style.maxWidth = "none";
      e.setAttribute("width", width);
      e.setAttribute("height", height);
      return null;
    } catch (e) {
      return String(e.message || e);
    }
  }, code);
  if (err) {
    failed++;
    console.error(`FAIL ${f}: ${err.split("\n").slice(0, 3).join(" ")}`);
    continue;
  }
  await page.locator("#d").screenshot({ path: path.join(dir, f.replace(/\.mmd$/, ".png")) });
  console.log(`ok   ${f}`);
}
await browser.close();
process.exit(failed ? 1 : 0);
