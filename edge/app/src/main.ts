import { createApp } from "vue";
import { isTauri } from "@tauri-apps/api/core";
import "./style.css";
import App from "./App.vue";
import { simulatedBank } from "./bank";
import { bankSignIn, deviceSigner, gatewayBank, shellCall } from "./gateway";
import { gatewayDelegation } from "./delegation";
import { gatewayInvest } from "./invest";
import { gatewayApply } from "./apply";
import { gatewayPermissions } from "./permissions";
import { gatewayConsents } from "./consents";

// VITE_DIFME_BANK=gateway: inside the app, talk to the real bank through the shell after the customer signs in.
// Otherwise (default, browser, tests) the simulation answers and says so.
const live = isTauri() && import.meta.env.VITE_DIFME_BANK === "gateway";
const props = live ? { bank: gatewayBank(shellCall, simulatedBank()), invest: gatewayInvest(shellCall), apply: gatewayApply(shellCall, deviceSigner), permissions: gatewayPermissions(shellCall), consents: gatewayConsents(shellCall), signIn: bankSignIn, delegation: gatewayDelegation(shellCall, deviceSigner) } : {};

createApp(App, props).mount("#app");
