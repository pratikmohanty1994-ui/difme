import { defineConfig } from "vitest/config";
import vue from "@vitejs/plugin-vue";

// Tauri serves the built UI from dist/ and uses this dev server during `tauri dev` (src-tauri/tauri.conf.json).
// Three pages: index.html is the bank app (with its embedded wallet), wallet.html the standalone holder wallet (ADR-039),
// offermate.html the OfferMate app (ADR-042).
export default defineConfig({
  plugins: [vue()],
  clearScreen: false,
  // the dev server may read the packs' static files (verticals/*/forms, the account-open catalogue) outside edge/app
  server: { port: 1420, strictPort: true, fs: { allow: [".", "../../verticals"] } },
  // fonts are never inlined as data: URLs, which the apps' CSPs (font-src 'self') refuse
  build: { assetsInlineLimit: (file) => (/\.woff2?$/.test(file) ? false : undefined), rollupOptions: { input: { main: "index.html", wallet: "wallet.html", offermate: "offermate.html" } } },
  test: { environment: "happy-dom" },
});
