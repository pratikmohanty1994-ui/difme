#!/usr/bin/env node
// Copies what the Form.io renderer loads at runtime into <out> (usually public/formio-cdn), laid out the way
// vendor/formio/js/src/CDN.js builds URLs for a non-Form.io base: <base>/<lib>/<file>. Each library's LICENSE goes
// with its files. Only the files Form.io asks for are copied. Usage: formio-assets <out>
import { createRequire } from "node:module";
import { cpSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";

const out = process.argv[2];
if (!out) { console.error("usage: formio-assets <out>"); process.exit(2); }
const require = createRequire(import.meta.url);
const root = (pkg) => dirname(require.resolve(`${pkg}/package.json`));

// [package, files relative to the package, target lib folder]
const ace = ["ace.js", "theme-xcode.js",
  ...["javascript", "json", "html", "handlebars", "css", "xml"].map((m) => `mode-${m}.js`),
  ...["javascript", "json", "html", "css", "xml"].map((m) => `worker-${m}.js`)];
const plan = [
  ["quill", ["dist/quill.js", "dist/quill.snow.css", "dist/quill.bubble.css", "LICENSE"], "quill"],
  ["ace-builds", [...ace.map((f) => `src-min-noconflict/${f}`), "LICENSE"], "ace"],
  ["flatpickr-formio", ["dist/flatpickr.min.css", "LICENSE.md"], "flatpickr-formio"],
  ["shortcut-buttons-flatpickr", ["dist/shortcut-buttons-flatpickr.min.js", "dist/themes/light.min.css", "LICENSE"],
    "shortcut-buttons-flatpickr"],
  ["moment-timezone", ["data/packed/latest.json", "LICENSE"], "moment-timezone"],
];

rmSync(out, { recursive: true, force: true });
for (const [pkg, files, lib] of plan) {
  const from = root(pkg);
  for (const f of files) {
    // Keep data/... and themes/... sub-paths (the renderer asks for them); flatten dist/ and src-min-noconflict/.
    const rel = f.replace(/^(dist|src-min-noconflict)\//, "");
    const to = join(out, lib, rel);
    mkdirSync(dirname(to), { recursive: true });
    cpSync(join(from, f), to);
  }
}

// The builder's time-zone list (DateTime edit form: {{options.cdnUrl}}/timezones.json), generated from the
// moment-timezone data copied above instead of Form.io's hosted file.
const packed = JSON.parse(readFileSync(join(out, "moment-timezone/data/packed/latest.json"), "utf8"));
const names = new Set([
  ...packed.zones.map((z) => z.split("|")[0]),
  ...packed.links.map((l) => l.split("|")[1]),
]);
const zones = [...names].sort().map((name) => ({ name, label: name }));
writeFileSync(join(out, "timezones.json"), JSON.stringify(zones, null, 2) + "\n");
console.log(`formio-assets: ${out} (${zones.length} time zones)`);
