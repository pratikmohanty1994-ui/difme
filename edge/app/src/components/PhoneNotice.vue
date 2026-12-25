<script setup lang="ts">
// Tells the customer of every phone linked to their account that they have not said they know.
import { onMounted, ref } from "vue";
import { at, markSeen, unseen, type Phone, type PhonesApi } from "../phones";

const props = defineProps<{ phones: PhonesApi }>();
const news = ref<Phone[]>([]);
const error = ref("");

async function load() {
  // no answer (no customer record yet, the bank is down): the next opening asks again
  news.value = await props.phones.list().then(unseen, () => []);
}

function known(p: Phone) {
  markSeen(p);
  news.value = news.value.filter((x) => x !== p);
}

async function remove(p: Phone) {
  error.value = "";
  try {
    await props.phones.remove(p.id);
    known(p);
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  }
}

onMounted(load);
</script>

<template>
  <div v-for="p in news" :key="p.id" class="card" role="status" data-test="phone-notice">
    <p v-if="p.removedAt">The phone {{ p.id }} was linked to your account on {{ at(p.linkedAt) }} and removed on {{ at(p.removedAt) }}. If that wasn't you, check your transactions and call the bank.</p>
    <p v-else>The phone {{ p.id }} was linked on {{ at(p.linkedAt) }} and can pay from your account. If that wasn't you, remove it and call the bank.</p>
    <div class="chips">
      <button type="button" data-test="phone-known" @click="known(p)">{{ p.removedAt ? "OK" : "It was me" }}</button>
      <button v-if="!p.removedAt" type="button" data-test="phone-stop" @click="remove(p)">Remove it</button>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </div>
</template>
