<script setup lang="ts">
import { ref } from "vue";
import { simulatedBank, type BankApi } from "./bank";
import { api as walletDefault, type WalletApi } from "./api";
import HomeView from "./views/HomeView.vue";
import PayView from "./views/PayView.vue";
import AskView from "./views/AskView.vue";
import MandatesView from "./views/MandatesView.vue";
import WalletView from "./views/WalletView.vue";
import CredentialsView from "./views/CredentialsView.vue";
import InvestView from "./views/InvestView.vue";
import { credentials as credentialsDefault, type CredentialApi } from "./credentials";
import { simulatedInvest, type InvestApi } from "./invest";
import type { Confirm } from "./trusted";

/** signIn: given when the app talks to the real bank (the shell holds the token); until it succeeds, the sign-in form shows. */
const props = defineProps<{ bank?: BankApi; wallet?: WalletApi; credentials?: CredentialApi; confirm?: Confirm; invest?: InvestApi; signIn?: (user: string, password: string) => Promise<unknown> }>();
const bank = props.bank ?? simulatedBank();
const wallet = props.wallet ?? walletDefault;
const credentials = props.credentials ?? credentialsDefault;
const invest = props.invest ?? simulatedInvest();
const walletPart = ref<"credentials" | "cash">("credentials");
const walletLink = ref<string | undefined>();
const signedIn = ref(!props.signIn);
const user = ref("");
const password = ref("");
const signInError = ref("");

async function doSignIn() {
  signInError.value = "";
  try {
    await props.signIn!(user.value, password.value);
    signedIn.value = true;
  } catch (e) {
    signInError.value = e instanceof Error ? e.message : String(e);
  } finally {
    password.value = "";
  }
}

/** A credential offer from a bank flow (folio, SIP mandate): the wallet takes it with the code the customer types. */
function takeOffer(link: string) {
  walletLink.value = link;
  walletPart.value = "credentials";
  tab.value = "wallet";
}

type Tab = "home" | "pay" | "ask" | "mandates" | "wallet" | "invest";
const tab = ref<Tab>("home");
const focusMandate = ref<string | null>(null);

const TABS: { id: Tab; label: string; icon: string }[] = [
  { id: "home", label: "Home", icon: "M3 11 12 3l9 8v9a1 1 0 0 1-1 1h-5v-6H9v6H4a1 1 0 0 1-1-1z" },
  { id: "pay", label: "Pay", icon: "M4 7h13l-3-3M20 17H7l3 3" },
  { id: "ask", label: "Ask DIFME", icon: "M12 3a9 9 0 1 0 4.5 16.8L21 21l-1.2-4.5A9 9 0 0 0 12 3zM8 12h.01M12 12h.01M16 12h.01" },
  { id: "mandates", label: "Mandates", icon: "M7 3h7l5 5v13H7zM14 3v5h5M10 14l2 2 4-4" },
  { id: "wallet", label: "Wallet", icon: "M3 7h16a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2zM3 7l3-4h11M16 13h.01" },
];

function openMandate(id: string) {
  focusMandate.value = id;
  tab.value = "mandates";
}
</script>

<template>
  <div v-if="!signedIn" class="app">
    <section class="view">
      <h1>Sign in to DIFME Bank</h1>
      <form data-test="sign-in" @submit.prevent="doSignIn">
        <label for="si-user">Username</label>
        <input id="si-user" v-model="user" name="username" autocomplete="username" />
        <label for="si-pass">Password</label>
        <input id="si-pass" v-model="password" name="password" type="password" autocomplete="current-password" />
        <button class="primary" type="submit">Sign in</button>
      </form>
      <p v-if="signInError" class="error" role="alert">{{ signInError }}</p>
    </section>
  </div>
  <div v-else class="app">
    <HomeView v-if="tab === 'home'" :bank="bank" :credentials="credentials" @go="(t: Tab) => (tab = t)" />
    <InvestView v-else-if="tab === 'invest'" :invest="invest" @back="tab = 'home'" @offer="takeOffer" />
    <PayView v-else-if="tab === 'pay'" :bank="bank" />
    <AskView v-else-if="tab === 'ask'" :bank="bank" :confirm="confirm" @review="openMandate" />
    <MandatesView v-else-if="tab === 'mandates'" :bank="bank" :confirm="confirm" :focus="focusMandate" @close="focusMandate = null" />
    <template v-else>
      <div class="chips" role="tablist" aria-label="wallet" style="padding-top: 14px">
        <button type="button" role="tab" data-test="wallet-credentials" :aria-selected="walletPart === 'credentials'" @click="walletPart = 'credentials'">Credentials</button>
        <button type="button" role="tab" data-test="wallet-cash" :aria-selected="walletPart === 'cash'" @click="walletPart = 'cash'">Offline pay</button>
      </div>
      <CredentialsView v-if="walletPart === 'credentials'" :api="credentials" :link="walletLink" />
      <WalletView v-else :api="wallet" />
    </template>
  </div>
  <footer v-if="signedIn" class="tabs">
    <nav aria-label="main">
      <button v-for="t in TABS" :key="t.id" type="button" :data-test="`tab-${t.id}`" :aria-current="tab === t.id ? 'page' : undefined" @click="tab = t.id; focusMandate = null">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path :d="t.icon" /></svg>
        {{ t.label }}
      </button>
    </nav>
  </footer>
</template>
