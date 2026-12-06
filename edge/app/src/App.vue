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
import type { CredentialApi } from "./credentials";
import type { Confirm } from "./trusted";

const props = defineProps<{ bank?: BankApi; wallet?: WalletApi; credentials?: CredentialApi; confirm?: Confirm }>();
const bank = props.bank ?? simulatedBank();
const wallet = props.wallet ?? walletDefault;
const walletPart = ref<"credentials" | "cash">("credentials");

type Tab = "home" | "pay" | "ask" | "mandates" | "wallet";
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
  <div class="app">
    <HomeView v-if="tab === 'home'" :bank="bank" @go="(t: Tab) => (tab = t)" />
    <PayView v-else-if="tab === 'pay'" :bank="bank" />
    <AskView v-else-if="tab === 'ask'" :bank="bank" :confirm="confirm" @review="openMandate" />
    <MandatesView v-else-if="tab === 'mandates'" :bank="bank" :confirm="confirm" :focus="focusMandate" @close="focusMandate = null" />
    <template v-else>
      <div class="chips" role="tablist" aria-label="wallet" style="padding-top: 14px">
        <button type="button" role="tab" data-test="wallet-credentials" :aria-selected="walletPart === 'credentials'" @click="walletPart = 'credentials'">Credentials</button>
        <button type="button" role="tab" data-test="wallet-cash" :aria-selected="walletPart === 'cash'" @click="walletPart = 'cash'">Offline pay</button>
      </div>
      <CredentialsView v-if="walletPart === 'credentials'" :api="credentials" />
      <WalletView v-else :api="wallet" />
    </template>
  </div>
  <footer class="tabs">
    <nav aria-label="main">
      <button v-for="t in TABS" :key="t.id" type="button" :data-test="`tab-${t.id}`" :aria-current="tab === t.id ? 'page' : undefined" @click="tab = t.id; focusMandate = null">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path :d="t.icon" /></svg>
        {{ t.label }}
      </button>
    </nav>
  </footer>
</template>
