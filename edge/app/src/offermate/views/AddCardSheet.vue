<script setup lang="ts">
// Add a card to earn with. The card number, expiry and CVV are typed into the payment partner's hosted card form
// (wired in O5): it vaults the card and returns a token, the bank, the network and the last 4. OfferMate never sees the
// number. The sample stands in for that form's answer only, and says so.
import { computed, ref } from "vue";
import { Lock } from "@lucide/vue";
import { useAction, useApp } from "../context";
import { parseRupees } from "../money";
import type { Card, EarnSummary } from "../model";
import Sheet from "../ui/Sheet.vue";

const emit = defineEmits<{ close: []; added: [s: EarnSummary] }>();
const app = useApp();
const { busy, error, run } = useAction();
const banks = computed(() => [...new Set(app.catalog.value?.offers.map((o) => o.bank) ?? [])].sort());
const bank = ref(banks.value[0] ?? "");
const network = ref<Card["network"]>("Visa");
const last4 = ref("");
const limit = ref("50000");
const sample = app.api.auth.kind === "sample";

async function add() {
  const s = await run(() => app.api.addCard({ bank: bank.value, network: network.value, last4: last4.value, monthlyLimitMinor: parseRupees(limit.value) ?? 0 }));
  if (s) emit("added", s);
}
</script>

<template>
  <Sheet label="Add a card" @close="emit('close')">
    <h2 class="om-h2">Add a card</h2>
    <p class="om-small om-muted mt-6 mb-16">Your agent uses it only within the limits you set, and you can pause or remove it any time.</p>
    <div class="om-field">
      <label for="om-cbank">Bank</label>
      <select id="om-cbank" v-model="bank" class="om-input"><option v-for="b in banks" :key="b">{{ b }}</option></select>
    </div>
    <div class="om-card flat tint dashed mb-14">
      <div class="om-row gap-8 mb-10"><Lock :size="16" class="u-good" /><b class="om-small">Secure card form</b></div>
      <p class="om-small om-muted mt-0 mb-12">Card number, expiry and CVV go straight to our payment partner's vault. OfferMate only gets a token.</p>
      <template v-if="sample">
        <div class="om-grid2">
          <div class="om-field m-0"><label for="om-cnet">Network</label>
            <select id="om-cnet" v-model="network" class="om-input"><option v-for="n in ['Visa', 'Mastercard', 'RuPay', 'Amex']" :key="n">{{ n }}</option></select></div>
          <div class="om-field m-0"><label for="om-c4">Last 4 digits</label>
            <input id="om-c4" v-model="last4" class="om-input om-num" inputmode="numeric" maxlength="4" /></div>
        </div>
        <p class="om-sample mb-0">Sample: stands in for the secure form's answer. Never enter a full card number.</p>
      </template>
    </div>
    <div class="om-field">
      <label for="om-climit">Monthly limit for OfferMate orders (₹)</label>
      <input id="om-climit" v-model="limit" class="om-input om-num" inputmode="numeric" />
    </div>
    <p v-if="error" class="om-error" role="alert">{{ error }}</p>
    <button class="om-btn" type="button" :disabled="busy || !/^\d{4}$/.test(last4)" @click="add">Add card</button>
  </Sheet>
</template>
