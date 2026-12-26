import { createApp } from "vue";
import "@fontsource-variable/inter";
import "../style.css";
import WalletApp from "./WalletApp.vue";
import { simulatedCredentials } from "../credentials";
import { insets } from "../shell";

insets();
// VITE_DIFME_DEMO=true (the demo APK): simulated issuers and verifiers, labelled as such on every screen
const demo = import.meta.env.VITE_DIFME_DEMO === "true";
createApp(WalletApp, demo ? { demo, api: simulatedCredentials(undefined, localStorage) } : {}).mount("#app");
