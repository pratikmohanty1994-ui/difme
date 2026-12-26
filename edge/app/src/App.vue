<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from "vue";
import { simulatedBank, type BankApi } from "./bank";
import { api as walletDefault, keepSynced, type WalletApi } from "./api";
import CrestMark from "./components/CrestMark.vue";
import HomeView from "./views/HomeView.vue";
import PayView from "./views/PayView.vue";
import AskView from "./views/AskView.vue";
import type { Delegation } from "./delegation";
import MandatesView from "./views/MandatesView.vue";
import ConsentsView from "./views/ConsentsView.vue";
import PermissionsView from "./views/PermissionsView.vue";
import { simulatedConsents, type ConsentsApi } from "./consents";
import { approvalLinks, simulatedPermissions, type ApprovalLinks, type PermissionsApi } from "./permissions";
import WalletView from "./views/WalletView.vue";
import BankCards from "./components/BankCards.vue";
import { simulatedCards, type CardsApi } from "./cards";
import PhoneNotice from "./components/PhoneNotice.vue";
import type { PhonesApi } from "./phones";
import CredentialsView from "./views/CredentialsView.vue";
import InvestView from "./views/InvestView.vue";
import ApplyView from "./views/ApplyView.vue";
import { credentials as credentialsDefault, type CredentialApi } from "./credentials";
import { simulatedInvest, type InvestApi } from "./invest";
import { simulatedApply, type ApplyApi } from "./apply";
import type { Confirm } from "./trusted";
import { startAtTop } from "./scroll";

/** signIn: given when the app talks to the real bank. The shell opens the identity provider in the system browser
 * (authorization code + PKCE) and keeps the token; the page never sees a password or a token. sessionEnded: how the app
 * learns that the bank no longer knows the sign-in; it then asks for a new one. */
const props = defineProps<{ bank?: BankApi; cards?: CardsApi; wallet?: WalletApi; credentials?: CredentialApi; confirm?: Confirm; invest?: InvestApi; apply?: ApplyApi; signIn?: () => Promise<unknown>; signOut?: () => Promise<unknown>; sessionEnded?: (tell: () => void) => void; delegation?: Delegation; permissions?: PermissionsApi; consents?: ConsentsApi; approvals?: ApprovalLinks; phones?: PhonesApi }>();
const bank = props.bank ?? simulatedBank();
const wallet = props.wallet ?? walletDefault;
const credentials = props.credentials ?? credentialsDefault;
const invest = props.invest ?? simulatedInvest();
const apply = props.apply ?? simulatedApply();
const cards = props.cards ?? simulatedCards();
const permissions = props.permissions ?? simulatedPermissions();
const consents = props.consents ?? simulatedConsents();
const approvals = props.approvals ?? approvalLinks;
const mandatePart = ref<"mandates" | "apps" | "data">("mandates");
const walletPart = ref<"credentials" | "cash">("credentials");
const walletLink = ref<string | undefined>();
const signedIn = ref(!props.signIn);
const signInError = ref("");
const signingIn = ref(false);

async function doSignIn() {
  signInError.value = "";
  signingIn.value = true;
  try {
    await props.signIn!();
    signedIn.value = true;
  } catch (e) {
    signInError.value = e instanceof Error ? e.message : String(e);
  } finally {
    signingIn.value = false;
  }
}

// expired: back to the sign-in page; an agent's request still waiting is shown again after it
props.sessionEnded?.(() => {
  if (signedIn.value) signInError.value = "Your sign-in has ended. Sign in again to go on.";
  signedIn.value = false;
});

/** The customer leaves: the page forgets first, whatever the network does. The next person starts at Home. */
async function doSignOut() {
  signedIn.value = false;
  signInError.value = "";
  approval.value = focusMandate.value = null;
  walletLink.value = undefined;
  mandatePart.value = "mandates";
  tab.value = "home";
  await props.signOut!();
}

/** A credential offer from a bank flow (folio, SIP mandate): the wallet takes it with the code the customer types. */
function takeOffer(link: string) {
  walletLink.value = link;
  walletPart.value = "credentials";
  tab.value = "wallet";
}

type Tab = "home" | "pay" | "ask" | "mandates" | "wallet" | "invest" | "apply";
const tab = ref<Tab>("home");
const focusMandate = ref<string | null>(null);
/** An account is open on Home: only it is shown. */
const inAccount = ref(false);
startAtTop(tab, mandatePart, walletPart);

const TABS: { id: Tab; label: string; icon: string }[] = [
  { id: "home", label: "Home", icon: "M3 11 12 3l9 8v9a1 1 0 0 1-1 1h-5v-6H9v6H4a1 1 0 0 1-1-1z" },
  { id: "pay", label: "Pay", icon: "M4 7h13l-3-3M20 17H7l3 3" },
  { id: "ask", label: "Ask DIFME", icon: "M12 3a9 9 0 1 0 4.5 16.8L21 21l-1.2-4.5A9 9 0 0 0 12 3zM8 12h.01M12 12h.01M16 12h.01" },
  { id: "mandates", label: "Mandates", icon: "M7 3h7l5 5v13H7zM14 3v5h5M10 14l2 2 4-4" },
  { id: "wallet", label: "Wallet", icon: "M3 7h16a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2zM3 7l3-4h11M16 13h.01" },
];

/** An agent's request for access (ADR-040): the app opens on it, after sign-in. */
const approval = ref<string | null>(null);
let stop: (() => void) | undefined;
function takeApproval(link: string | null) {
  if (!link) return;
  approval.value = link;
  mandatePart.value = "apps";
  tab.value = "mandates";
}
let stopSync: (() => void) | undefined;
onMounted(async () => {
  // Android's Back (android/bank): to Home first, then it leaves the app
  (window as unknown as { difmeBack?: () => boolean }).difmeBack = () => {
    if (!signedIn.value || tab.value === "home") return false;
    tab.value = "home";
    focusMandate.value = null;
    return true;
  };
  stopSync = keepSynced(wallet);
  stop = await approvals.watch(takeApproval);
  takeApproval(await approvals.initial());
});
onBeforeUnmount(() => { stop?.(); stopSync?.(); });

function openMandate(id: string) {
  mandatePart.value = "mandates";
  focusMandate.value = id;
  tab.value = "mandates";
}
</script>

<template>
  <div v-if="!signedIn" class="app">
    <section class="view welcome">
      <CrestMark />
      <h1>Sign in to CrestMate</h1>
      <p>You sign in on the bank's own page in your browser; this app never sees your password.</p>
      <button class="primary" type="button" data-test="sign-in" :disabled="signingIn" @click="doSignIn">
        {{ signingIn ? "Waiting for the browser…" : "Sign in" }}
      </button>
      <p v-if="signInError" class="error" role="alert">{{ signInError }}</p>
    </section>
  </div>
  <div v-else class="app">
    <template v-if="tab === 'home'">
      <PhoneNotice v-if="phones" :phones="phones" :wallet="wallet" />
      <HomeView :bank="bank" :credentials="credentials" @go="(t: Tab) => (tab = t)" @account="(o: boolean) => (inAccount = o)" />
      <BankCards v-if="!inAccount" :api="cards" />
      <button v-if="signOut && !inAccount" class="link" type="button" data-test="sign-out" @click="doSignOut">Sign out</button>
    </template>
    <InvestView v-else-if="tab === 'invest'" :invest="invest" @back="tab = 'home'" @offer="takeOffer" />
    <ApplyView v-else-if="tab === 'apply'" :apply="apply" :credentials="credentials" @back="tab = 'home'" />
    <PayView v-else-if="tab === 'pay'" :bank="bank" />
    <AskView v-else-if="tab === 'ask'" :bank="bank" :confirm="confirm" :delegation="delegation" @review="openMandate" />
    <template v-else-if="tab === 'mandates'">
      <div class="seg" role="tablist" aria-label="who may act for you">
        <button type="button" role="tab" data-test="part-mandates" :aria-selected="mandatePart === 'mandates'" @click="mandatePart = 'mandates'">Mandates</button>
        <button type="button" role="tab" data-test="part-apps" :aria-selected="mandatePart === 'apps'" @click="mandatePart = 'apps'">Connected apps</button>
        <button type="button" role="tab" data-test="part-data" :aria-selected="mandatePart === 'data'" @click="mandatePart = 'data'">Shared data</button>
      </div>
      <MandatesView v-if="mandatePart === 'mandates'" :bank="bank" :confirm="confirm" :focus="focusMandate" @close="focusMandate = null" />
      <ConsentsView v-else-if="mandatePart === 'data'" :api="consents" />
      <PermissionsView v-else :api="permissions" :link="approval" @answered="approval = null" />
    </template>
    <template v-else>
      <div class="seg" role="tablist" aria-label="wallet">
        <button type="button" role="tab" data-test="wallet-credentials" :aria-selected="walletPart === 'credentials'" @click="walletPart = 'credentials'">Credentials</button>
        <button type="button" role="tab" data-test="wallet-cash" :aria-selected="walletPart === 'cash'" @click="walletPart = 'cash'">Offline pay</button>
      </div>
      <CredentialsView v-if="walletPart === 'credentials'" :api="credentials" :link="walletLink" />
      <WalletView v-else :api="wallet" :phones="phones" />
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

<style scoped>
.welcome { min-height: 80dvh; display: flex; flex-direction: column; justify-content: center; }
.welcome svg { width: 72px; height: 72px; }
</style>
