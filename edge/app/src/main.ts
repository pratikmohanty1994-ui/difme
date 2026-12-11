import { createApp } from "vue";
import { isTauri } from "@tauri-apps/api/core";
import "./style.css";
import App from "./App.vue";
import { simulatedBank } from "./bank";
import { bankSignIn, gatewayBank, shellCall } from "./gateway";
import { gatewayInvest } from "./invest";
import { gatewayApply } from "./apply";

// VITE_DIFME_BANK=gateway: inside the app, talk to the real bank through the shell after the customer signs in.
// Otherwise (default, browser, tests) the simulation answers and says so.
const live = isTauri() && import.meta.env.VITE_DIFME_BANK === "gateway";
const props = live ? { bank: gatewayBank(shellCall, simulatedBank()), invest: gatewayInvest(shellCall), apply: gatewayApply(shellCall), signIn: bankSignIn } : {};

createApp(App, props).mount("#app");
