<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { api as defaultApi, linked, money, ROLE_APPS, type Attestation, type RoleApp, type WalletApi, type WalletStatus } from "../api";
import { at, markSeen, type Phone, type PhonesApi } from "../phones";

const props = defineProps<{ api?: WalletApi; phones?: PhonesApi }>();
const api = props.api ?? defaultApi;

const status = ref<WalletStatus | null>(null);
const attestation = ref<Attestation | null>(null);
// the demonstration wallet has a first payment filled in; a linked phone never has
const payee = ref("");
const amount = ref("");
/** Those apps open in windows of their own, which a phone doesn't have. */
const onPhone = "DifmeShell" in window;
const message = ref("");
const error = ref("");
const busy = ref(false);

/** Null until the bank has said which phones may pay. */
const phones = ref<Phone[] | null>(null);
const phonesError = ref("");
const removing = ref("");
const offline = ref("");
/** Removed phones that still hold money for payments they signed before. */
const leaving = ref<Phone[]>([]);
const isLinked = computed(() => !!status.value && linked(status.value));
const thisPhone = computed(() => phones.value?.find((p) => p.id === status.value?.deviceId));
/** A phone that was removed keeps its wallet, and can be linked again. */
const unlinked = computed(() => !!status.value && (!linked(status.value) || (phones.value !== null && !thisPhone.value)));

/** The last three this phone paid. */
const before = computed(() => [...new Set((status.value?.payments ?? []).map((p) => p.payee))].slice(-3).reverse());

async function refresh() {
  status.value = await api.status();
}

async function loadPhones() {
  if (!props.phones) return;
  phonesError.value = "";
  try {
    const all = await props.phones.list();
    phones.value = all.filter((p) => !p.removedAt);
    leaving.value = all.filter((p) => p.removedAt && p.offlineMinor > 0);
  } catch (e) {
    phones.value = null;
    phonesError.value = e instanceof Error ? e.message : String(e);
  }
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

const cur = () => status.value!.currency;
function amountOf(text: string): number {
  const minor = Math.round(Number(text) * 100);
  if (!Number.isSafeInteger(minor) || minor <= 0) throw new Error("Enter an amount.");
  return minor;
}

function setAside() {
  return run(async () => {
    const minor = amountOf(offline.value);
    const done = await props.phones!.setAside(thisPhone.value!.id, minor);
    offline.value = "";
    if (!done) return `${money(minor, cur())} is being set aside. Sync a little later to use it.`;
    const s = await api.sync().catch(() => null);
    await loadPhones();
    return s?.lastSync && !s.lastSync.lastError && !s.lastSync.catchUpError
      ? `${money(minor, cur())} is set aside; this phone can pay it without a network.`
      : `${money(minor, cur())} is set aside. This phone can pay it after its next sync.`;
  });
}

function giveBack() {
  return run(async () => {
    const minor = amountOf(offline.value);
    const s = await api.giveBack(minor);
    offline.value = "";
    await loadPhones();
    return s.lastSync && !s.lastSync.lastError && !s.lastSync.catchUpError
      ? `${money(minor, cur())} goes back to your account.`
      : `This phone gave up ${money(minor, cur())}. It goes back to your account at the next sync.`;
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
    return (await asked()) ? "This phone may now pay from your account." : "";
  });
}

/** Asks again in the background. A bank that doesn't answer is asked at the next turn. */
async function poll() {
  if (busy.value) return;
  try {
    if (await asked()) message.value = "Approved: this phone may now pay from your account.";
  } catch { /* the next turn */ }
}

/** Only this phone stops asking; the request ends by itself. */
function stopWaiting() {
  clearInterval(timer);
  waiting.value = null;
}

/** This phone waits for the word of one that is linked already; asking again tells what became of it. */
const waiting = ref<{ code: string; freeAt: string | null } | null>(null);
let timer: ReturnType<typeof setInterval> | undefined;
async function asked(): Promise<boolean> {
  const before = waiting.value, l = await api.link();
  clearInterval(timer);
  if (l.state === "WAITING") {
    waiting.value = { code: l.code, freeAt: l.freeAt };
    // another code is another request: the first one was declined, or ended
    if (before && before.code !== l.code) error.value = "Your other phone declined, or didn't answer in time. This phone asked again.";
    timer = setInterval(() => void poll(), 10_000);
    return false;
  }
  waiting.value = null;
  await refresh();
  await loadPhones();
  if (thisPhone.value) markSeen(thisPhone.value);
  return true;
}

function remove(p: Phone) {
  return run(async () => {
    await props.phones!.remove(p.id);
    markSeen(p);
    removing.value = "";
    await loadPhones();
    return `${p.id} can no longer pay from your account.`;
  });
}

const ended: Record<string, string> = { PENDING: "waiting for the bank", SETTLED: "paid", REFUSED: "refused by the bank, not paid" };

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

onMounted(async () => {
  await Promise.all([refresh(), loadPhones()]);
  if (!isLinked.value && !status.value?.payments.length && !payee.value) [payee.value, amount.value] = ["Corner tea stall", "50"];
});
onBeforeUnmount(() => clearInterval(timer));
</script>

<template>
  <section class="view">
    <h1>Offline wallet</h1>
    <section v-if="status" aria-label="balance">
      <div class="card">
        <span class="muted">You can pay without a network</span>
        <div class="row"><strong class="big" data-test="rights">{{ money(status.rightsAvailable, status.currency) }}</strong><span v-if="!isLinked" class="badge">simulated</span></div>
        <div class="row muted"><span>Balance</span><span class="num" data-test="balance">{{ money(status.ledgerBalance, status.currency) }}</span></div>
        <p data-test="pending" class="muted" style="margin: 8px 0 0">{{ status.pendingCount }} {{ status.pendingCount === 1 ? "payment" : "payments" }} waiting to reach the bank</p>
      </div>
      <p v-if="isLinked" class="muted">As the bank last told this phone. What can be paid offline is not part of the balance.</p>
    </section>

    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" role="alert" class="error">{{ error }}</p>

    <form class="card" aria-label="pay offline" @submit.prevent="pay">
      <h2 style="margin-top: 0">Pay offline</h2>
      <label>To <input v-model="payee" name="payee" required /></label>
      <div v-if="before.length" class="chips" aria-label="paid before"><button v-for="b in before" :key="b" type="button" @click="payee = b">{{ b }}</button></div>
      <label>Amount (₹) <input v-model="amount" name="amount" inputmode="decimal" required /></label>
      <div class="chips" aria-label="amounts"><button v-for="a in [50, 100, 200, 500]" :key="a" type="button" @click="amount = String(a)">₹{{ a }}</button></div>
      <button type="submit" class="primary" :disabled="busy">Pay</button>
    </form>

    <section v-if="status?.payments.length" aria-label="payments">
      <h2>Payments</h2>
      <div class="card"><ul class="plain">
        <li v-for="p in status.payments" :key="p.id" class="row"><span>{{ p.payee }}<br /><span class="muted">{{ ended[p.status] ?? p.status }}</span></span><span class="num">{{ money(p.amountMinor, p.currency) }}</span></li>
      </ul></div>
    </section>

    <section v-if="unlinked" class="card" aria-label="link this phone">
      <p v-if="status && linked(status)">This phone may not pay from your account: it was removed. Link it to use it again.</p>
      <p v-else>This wallet is a demonstration until you link this phone to your bank account. Sign in to your bank first.</p>
      <div v-if="waiting" data-test="link-waits" role="status">
        <p>Open the bank app on a phone that is linked already and approve this one. Both must show this code: <strong>{{ waiting.code }}</strong></p>
        <p v-if="waiting.freeAt" class="muted">No phone is linked now, and one was removed a short time ago. To protect your account this phone can be linked from {{ at(waiting.freeAt) }}.</p>
        <button type="button" data-test="link-stop" @click="stopWaiting">Stop waiting</button>
      </div>
      <button v-else type="button" class="primary" data-test="link" :disabled="busy" @click="link">Link this phone</button>
    </section>

    <section v-if="phones?.length || phonesError" aria-label="linked phones">
      <h2>Phones that can pay from your account</h2>
      <p v-if="phonesError" class="error">{{ phonesError }}</p>
      <div v-for="p in phones ?? []" :key="p.id" class="card" data-test="phone">
        <div class="row"><span>{{ p.id }}<br /><span class="muted">Linked on {{ at(p.linkedAt) }}</span></span><span v-if="p.id === status?.deviceId" class="badge ok">This phone</span></div>
        <p v-if="p.offlineMinor">Set aside for offline payments: {{ money(p.offlineMinor, status?.currency ?? "INR") }}</p>
        <template v-if="removing === p.id">
          <p>What it pays from then on is refused. What is set aside for it goes back to your account after a waiting time, in which payments it made before may still arrive.</p>
          <button type="button" class="danger" data-test="phone-remove-confirm" :disabled="busy" @click="remove(p)">Remove this phone</button>
          <button type="button" class="link" @click="removing = ''">Keep it</button>
        </template>
        <button v-else type="button" class="link" data-test="phone-remove" @click="removing = p.id">Remove</button>
      </div>
    </section>

    <section v-if="leaving.length" aria-label="removed phones">
      <p v-for="p in leaving" :key="p.id" class="muted" data-test="phone-leaving">
        {{ money(p.offlineMinor, status?.currency ?? "INR") }} is still set aside for {{ p.id }}, which was removed: payments it made before may still arrive.<template v-if="p.releasedAt"> It goes back to your account on {{ at(p.releasedAt) }}.</template>
      </p>
    </section>

    <form v-if="isLinked && thisPhone && status?.hubConfigured" aria-label="set aside for offline payments" @submit.prevent="setAside">
      <h2>Money for offline payments</h2>
      <p>Set money of your account aside, and this phone can pay it without a network. What you don't need goes back when you say so.</p>
      <label>Amount <input v-model="offline" name="offline-amount" inputmode="decimal" required /></label>
      <button type="submit" data-test="set-aside" :disabled="busy">Set aside</button>
      <button type="button" data-test="give-back" :disabled="busy || !status?.rightsAvailable" @click="giveBack">Give back</button>
    </form>

    <div class="stack">
      <button v-if="status?.hubConfigured" type="button" :disabled="busy" @click="sync">Sync with the bank now</button>
      <button type="button" @click="attest">Check this phone's attestation</button>
    </div>

    <section v-if="!onPhone" aria-label="shopping apps">
      <h2>Shop and earn</h2>
      <button v-for="a in ROLE_APPS" :key="a.name" type="button" :data-test="`open-${a.name}`" @click="openApp(a.name)">{{ a.title }}</button>
    </section>

    <section v-if="attestation" class="card" aria-label="attestation">
      <h2 style="margin-top: 0">This phone</h2>
      <p>Key store: {{ attestation.securityLevel }}, token profile {{ attestation.eatProfile }}</p>
      <p data-test="selfcheck">Self-check {{ attestation.selfCheck ? "passed" : "not passed" }}</p>
      <ul><li v-for="c in attestation.caveats" :key="c">{{ c }}</li></ul>
    </section>
  </section>
</template>
