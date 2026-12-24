import { defineConfig } from "@rsbuild/core";
import { pluginReact } from "@rsbuild/plugin-react";
import { pluginModuleFederation } from "@module-federation/rsbuild-plugin";

// Exchange OME operator view (ADR-020): auctions, ranked bids, mandates and partner state, read-only. The desk (ADR-042/043/046)
// is a part of its own: what a person of the ops group decides, and OfferMate's stores.
export default defineConfig({
  plugins: [
    pluginReact(),
    pluginModuleFederation({
      dts: false,
      name: "exchange",
      exposes: { "./App": "./src/App.tsx", "./desk": "./src/Desk.tsx" },
      shared: {
        react: { singleton: true, requiredVersion: "19.3.1" },
        "react-dom": { singleton: true, requiredVersion: "19.3.1" },
        "@difme/auth": { singleton: true },
        zustand: { singleton: true },
      },
    }),
  ],
  output: { assetPrefix: "/remotes/exchange/" },
  server: { port: 3006 },
});
