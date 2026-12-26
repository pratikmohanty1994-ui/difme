<script setup lang="ts">
// An order the partner won and has to buy themselves: start (the address shows then), buy at the store, enter its order
// number; or pass it on. The bank's code is entered on the bank's page, never here.
import { computed, onBeforeUnmount, ref } from "vue";
import { ExternalLink, Timer } from "@lucide/vue";
import { buyFor } from "../buying";
import { useAction, useApp } from "../context";
import type { DeclineReason, PartnerPurchase } from "../model";
import { rupees } from "../money";

const props = defineProps<{ purchase: PartnerPurchase }>();
const emit = defineEmits<{ changed: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const number = ref("");
const passing = ref(false);
const now = ref(Date.now());
const tick = setInterval(() => (now.value = Date.now()), 1000);
onBeforeUnmount(() => clearInterval(tick));

const left = computed(() => {
  const s = Math.max(0, Math.floor((props.purchase.expiresAtMs - now.value) / 1000));
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}`;
});
const REASONS: [DeclineReason, string][] = [["CARD", "My bank declined it"], ["STORE", "The price or stock changed"], ["OTHER", "I can't buy it"]];

async function start() {
  if (await run(() => app.api.startPurchase(props.purchase.id))) emit("changed");
}
async function placed() {
  const done = await run(() => app.api.purchasePlaced(props.purchase.id, number.value.trim()));
  if (!done) return;
  app.toast("Thank you. You're repaid once it is confirmed and the waiting time is over.");
  emit("changed");
}
async function pass(reason: DeclineReason) {
  if (await run(() => app.api.declinePurchase(props.purchase.id, reason))) emit("changed");
}
</script>

<template>
  <div class="om-card">
    <div class="om-row between">
      <b>{{ purchase.name }}</b>
      <span class="om-pill warn" :aria-label="`${left} left`"><Timer :size="14" />{{ left }}</span>
    </div>
    <p class="om-small om-muted mt-6 mb-0">{{ purchase.store }} needs the cardholder. Pay exactly <b>{{ rupees(purchase.amountMinor) }}</b><template v-if="purchase.card"> with {{ purchase.card.bank }} •• {{ purchase.card.last4 }}</template><template v-if="purchase.couponCode">, code <b>{{ purchase.couponCode }}</b></template>.</p>
    <p v-if="error" class="om-error" role="alert">{{ error }}</p>

    <button v-if="purchase.state === 'WAITING'" class="om-btn small mt-14" type="button" :disabled="busy" @click="start">Start buying</button>
    <template v-else>
      <div v-if="purchase.account" class="om-small mt-12"><span class="om-muted">Pay it for this number, for this order only</span><br /><b class="om-mono">{{ purchase.account }}</b></div>
      <div v-if="purchase.address" class="om-small mt-12">
        <span class="om-muted">{{ purchase.address.line ? "Ship it to" : "Book it in this name" }}, for this order only</span><br />
        <b>{{ purchase.address.name }}</b>,<template v-if="purchase.address.line"> {{ purchase.address.line }}, {{ purchase.address.city }} {{ purchase.address.pincode }},</template> {{ purchase.address.phone }}
      </div>
      <button class="om-btn small alt mt-12" type="button" :disabled="busy" @click="run(() => buyFor(app, purchase))"><ExternalLink :size="16" />Open {{ purchase.store }}</button>
      <form class="om-field mt-14 mb-0" @submit.prevent="placed">
        <label :for="`om-buy-${purchase.id}`">The store's order number</label>
        <input :id="`om-buy-${purchase.id}`" v-model="number" class="om-input" autocomplete="off" maxlength="64" required />
        <button class="om-btn small mt-12" type="submit" :disabled="busy || !number.trim()">I've bought it</button>
      </form>
    </template>

    <div v-if="!passing" class="mt-12"><button class="om-link" type="button" @click="passing = true">I can't buy this</button></div>
    <div v-else class="om-stack gap-8 mt-12">
      <span class="om-small om-muted">Another partner is asked. Part of your deposit goes to them, or to the shopper if nobody buys, unless the store changed the order.</span>
      <button v-for="[code, text] in REASONS" :key="code" class="om-btn small alt" type="button" :disabled="busy" @click="pass(code)">{{ text }}</button>
    </div>
  </div>
</template>
