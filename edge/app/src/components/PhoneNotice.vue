<script setup lang="ts">
// Asks the customer about a phone that wants to pay from their account, and tells them of every linked phone they have not
// said they know. A push only makes it look sooner: what it shows comes from the bank.
import { onBeforeUnmount, onMounted, ref } from "vue";
import { api as defaultApi, type WalletApi } from "../api";
import { at, markSeen, unseen, type Asking, type Phone, type PhonesApi } from "../phones";
import { onPush } from "../push";

const props = defineProps<{ phones: PhonesApi; wallet?: WalletApi }>();
const wallet = props.wallet ?? defaultApi;
const news = ref<Phone[]>([]);
const asking = ref<Asking[]>([]);
const own = ref("");
const error = ref("");
const busy = ref(false);

async function load() {
  // no answer (no customer record yet, the bank is down): the next look asks again
  news.value = await props.phones.list().then(unseen, () => news.value);
  asking.value = await props.phones.asking().catch(() => asking.value);
}

function known(p: Phone) {
  markSeen(p);
  news.value = news.value.filter((x) => x !== p);
}

async function act(what: () => Promise<void>) {
  busy.value = true;
  error.value = "";
  try {
    await what();
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  } finally {
    busy.value = false;
  }
}

const remove = (p: Phone) => act(async () => { await props.phones.remove(p.id); known(p); });
const answer = (a: Asking, yes: boolean) => act(async () => {
  try {
    await wallet.answerPhone(a.request, a.code, yes);
  } finally {
    await load();
  }
  if (yes) news.value.filter((p) => p.id === a.id).forEach(known);
});

const looked = () => { if (!document.hidden) void load(); };
let stop = () => {};
onMounted(async () => {
  document.addEventListener("visibilitychange", looked);
  stop = onPush(looked);
  own.value = await wallet.status().then((s) => s.deviceId, () => "");
  await load();
});
onBeforeUnmount(() => {
  document.removeEventListener("visibilitychange", looked);
  stop();
});
</script>

<template>
  <div v-for="a in asking.filter((x) => x.id !== own)" :key="a.request" class="card" role="alertdialog" :aria-label="`Link the phone ${a.id}?`" data-test="phone-asks">
    <p>The phone {{ a.id }} asked on {{ at(a.askedAt) }} to pay from your account.</p>
    <p>It must show this code: <strong data-test="phone-code">{{ a.code }}</strong></p>
    <p>If you don't have that phone in your hand, decline and call the bank.</p>
    <div class="chips">
      <button type="button" data-test="phone-approve" :disabled="busy" @click="answer(a, true)">The code is the same, approve</button>
      <button type="button" class="danger" data-test="phone-decline" :disabled="busy" @click="answer(a, false)">Decline</button>
    </div>
  </div>
  <div v-for="p in news" :key="p.id" class="card" role="status" data-test="phone-notice">
    <p v-if="p.removedAt">The phone {{ p.id }} was linked to your account on {{ at(p.linkedAt) }} and removed on {{ at(p.removedAt) }}. If that wasn't you, check your transactions and call the bank.</p>
    <p v-else>The phone {{ p.id }} was linked on {{ at(p.linkedAt) }} and can pay from your account. If that wasn't you, remove it and call the bank.</p>
    <div class="chips">
      <button type="button" data-test="phone-known" @click="known(p)">{{ p.removedAt ? "OK" : "It was me" }}</button>
      <button v-if="!p.removedAt" type="button" data-test="phone-stop" :disabled="busy" @click="remove(p)">Remove it</button>
    </div>
  </div>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
</template>
