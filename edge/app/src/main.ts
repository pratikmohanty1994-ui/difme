import { createApp } from "vue";
import { isTauri } from "@tauri-apps/api/core";
import "@fontsource-variable/inter";
import "./style.css";
import App from "./App.vue";
import { simulatedBank } from "./bank";
import { bankLogout, bankSignIn, deviceSigner, gatewayBank, shellCall, watchSession } from "./gateway";
import { gatewayDelegation } from "./delegation";
import { gatewayInvest } from "./invest";
import { gatewayApply } from "./apply";
import { gatewayPermissions } from "./permissions";
import { gatewayConsents } from "./consents";
import { gatewayPhones } from "./phones";
import { gatewayCards } from "./cards";
import { insets } from "./shell";

// VITE_DIFME_BANK=gateway: inside the app, talk to the real bank through the shell after the customer signs in.
// Otherwise (default, browser, tests) the simulation answers and says so.
const live = isTauri() && import.meta.env.VITE_DIFME_BANK === "gateway";
const session = watchSession(shellCall);
const call = session.call;
const props = live
  ? {
      bank: gatewayBank(call, simulatedBank()), invest: gatewayInvest(call), apply: gatewayApply(call, deviceSigner), permissions: gatewayPermissions(call),
      consents: gatewayConsents(call), phones: gatewayPhones(call), cards: gatewayCards(call), delegation: gatewayDelegation(call, deviceSigner), signIn: bankSignIn, signOut: bankLogout, sessionEnded: session.ended,
    }
  : {};

insets();
createApp(App, props).mount("#app");
