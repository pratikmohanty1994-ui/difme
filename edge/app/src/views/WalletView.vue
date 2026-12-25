<script setup lang="ts">
import { onMounted, ref } from "vue";
import { api as defaultApi, linked, money, ROLE_APPS, type Attestation, type RoleApp, type WalletApi, type WalletStatus } from "../api";

const props = defineProps<{ api?: WalletApi }>();
const api = props.api ?? defaultApi;

const status = ref<WalletStatus | null>(null);
const attestation = ref<Attestation | null>(null);
const payee = ref("");
const amount = ref("");
const message = ref("");
const error = ref("");
const busy = ref(false);

async function refresh() {
  status.value = await api.status();
}

async function run(action: () => Promise<string>) {
  busy.value = true;
  error.value = message.value = "";
  try {
    message.value = await action();
    await refresh();
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  } finally {
    busy.value = false;
  }
}

function pay() {
  return run(async () => {
    const minor = Math.round(Number(amount.value) * 100);
    const p = await api.payOffline(payee.value, minor);
    payee.value = amount.value = "";
    return `Paid ${money(p.amountMinor, p.currency)} to ${p.payee} offline; it settles at the next sync.`;
  });
}

function sync() {
  return run(async () => {
    const s = await api.sync();
    const r = s.lastSync;
    if (r?.lastError) throw new Error(`${r.retryLater} payment(s) still waiting: ${r.lastError}`);
    if (!r) return "Synced.";
    return `Synced: ${r.accepted + r.duplicate} accepted, ${r.rejected} refused.`
      + (r.refusedLater ? ` ${r.refusedLater} payment(s) from before were refused by the bank and not paid.` : "")
      + (r.catchUpError ? ` What became of earlier payments is not known yet: ${r.catchUpError}.` : "");
  });
}

function link() {
  return run(async () => {
    await api.link();
    return "This phone may now pay from your account.";
  });
}

const ended: Record<string, string> = { SETTLED: "paid", REFUSED: "refused by the bank, not paid" };

async function attest() {
  error.value = "";
  try {
    attestation.value = await api.attestation();
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  }
}

async function openApp(name: RoleApp) {
  error.value = "";
  try {
    await api.openApp(name);
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  }
}

onMounted(refresh);
</script>

<template>
  <section class="view">
    <h1>Offline wallet</h1>
    <section v-if="status" aria-label="balance">
      <p>Balance <strong data-test="balance">{{ money(status.ledgerBalance, status.currency) }}</strong></p>
      <p>Offline spending rights <strong data-test="rights">{{ money(status.rightsAvailable, status.currency) }}</strong></p>
      <p data-test="pending">{{ status.pendingCount }} payment(s) waiting for sync</p>
      <p>The balance and the offline rights shown here are simulated.</p>
    </section>

    <section v-if="status && !linked(status)" aria-label="link this phone">
      <p>This wallet is a demonstration until you link this phone to your bank account. Sign in to your bank first.</p>
      <button type="button" data-test="link" :disabled="busy" @click="link">Link this phone</button>
    </section>

    <form aria-label="pay offline" @submit.prevent="pay">
      <h2>Pay offline</h2>
      <label>Payee <input v-model="payee" name="payee" required /></label>
      <label>Amount <input v-model="amount" name="amount" inputmode="decimal" required /></label>
      <button type="submit" :disabled="busy">Pay</button>
    </form>

    <p>
      <button type="button" :disabled="busy || !status?.hubConfigured" @click="sync">Sync with the hub</button>
      <button type="button" @click="attest">Check device attestation</button>
    </p>

    <section aria-label="shopping apps">
      <h2>Shop and earn</h2>
      <button v-for="a in ROLE_APPS" :key="a.name" type="button" :data-test="`open-${a.name}`" @click="openApp(a.name)">{{ a.title }}</button>
    </section>

    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" role="alert" class="error">{{ error }}</p>

    <section v-if="attestation" aria-label="attestation">
      <h2>Device attestation</h2>
      <p>Key store: {{ attestation.securityLevel }}, token profile {{ attestation.eatProfile }}</p>
      <p data-test="selfcheck">Self-check {{ attestation.selfCheck ? "passed" : "not passed" }}</p>
      <ul><li v-for="c in attestation.caveats" :key="c">{{ c }}</li></ul>
    </section>

    <section v-if="status?.payments.length" aria-label="payments">
      <h2>Payments</h2>
      <ul>
        <li v-for="p in status.payments" :key="p.id">{{ p.payee }}: {{ money(p.amountMinor, p.currency) }} ({{ ended[p.status] ?? p.status }})</li>
      </ul>
    </section>
  </section>
</template>
