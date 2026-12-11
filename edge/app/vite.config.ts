import { defineConfig } from "vitest/config";
import vue from "@vitejs/plugin-vue";

// Tauri serves the built UI from dist/ and uses this dev server during `tauri dev` (src-tauri/tauri.conf.json).
// Two pages: index.html is the bank app (with its embedded wallet), wallet.html the standalone holder wallet (ADR-039).
export default defineConfig({
  plugins: [vue()],
  clearScreen: false,
  // the dev server may read the packs' static files (verticals/*/forms, the account-open catalogue) outside edge/app
  server: { port: 1420, strictPort: true, fs: { allow: [".", "../../verticals"] } },
  build: { rollupOptions: { input: { main: "index.html", wallet: "wallet.html" } } },
  test: { environment: "happy-dom" },
});
