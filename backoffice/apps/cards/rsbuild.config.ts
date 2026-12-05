import { defineConfig } from "@rsbuild/core";
import { pluginReact } from "@rsbuild/plugin-react";
import { pluginModuleFederation } from "@module-federation/rsbuild-plugin";

// Card operations (ADR-024): card detail (masked PAN only), block / unblock, issuer scripts, agent controls, open-to-buy, statements.
export default defineConfig({
  plugins: [
    pluginReact(),
    pluginModuleFederation({
      dts: false,
      name: "cards",
      exposes: { "./App": "./src/App.tsx" },
      shared: {
        react: { singleton: true, requiredVersion: "19.3.1" },
        "react-dom": { singleton: true, requiredVersion: "19.3.1" },
        "@difme/auth": { singleton: true },
        zustand: { singleton: true },
      },
    }),
  ],
  output: { assetPrefix: "/remotes/cards/" },
  server: { port: 3007 },
});
