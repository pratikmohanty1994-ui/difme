<script setup lang="ts">
// A claimed request (manual mode): the address is shown only now and only for the claim's time; the earner places the
// order on the store with their own card, then submits the proof, which is checked against the request before it counts.
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { CircleCheck, Clock, Copy, ExternalLink, MapPin, TriangleAlert } from "@lucide/vue";
import { useAction, useApp } from "../context";
import { parseRupees, rupees } from "../money";
import type { Card, Claim } from "../model";
import Sheet from "../ui/Sheet.vue";
import { storeName } from "../stores";

const props = defineProps<{ claim: Claim; cards: Card[] }>();
const emit = defineEmits<{ close: []; changed: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const c = ref(props.claim);
const mine = computed(() => props.cards.filter((k) => k.bank === c.value.request.bank));
const orderId = ref("");
const amount = ref(String(c.value.request.orderMinor / 100));
const last4 = ref(mine.value[0]?.last4 ?? "");
const pin = ref("");
const problems = ref<string[]>([]);
const now = ref(Date.now());
let timer: ReturnType<typeof setInterval> | undefined;
onMounted(() => (timer = setInterval(() => (now.value = Date.now()), 1000)));
onBeforeUnmount(() => clearInterval(timer));

const left = computed(() => Math.max(0, c.value.expiresAtMs - now.value));
const leftText = computed(() => `${Math.floor(left.value / 60_000)}:${String(Math.floor((left.value % 60_000) / 1000)).padStart(2, "0")}`);
const address = computed(() => `${c.value.deliverTo.name}, ${c.value.deliverTo.line}, ${c.value.deliverTo.city} ${c.value.deliverTo.pincode}, ${c.value.deliverTo.phone}`);

async function copy() {
  try {
    await navigator.clipboard.writeText(address.value);
    app.toast("Address copied");
  } catch {
    app.toast("Couldn't copy. Select the address and copy it.");
  }
}
async function submit() {
  problems.value = [];
  const r = await run(() => app.api.submitProof(c.value.id, {
    storeOrderId: orderId.value.trim(), amountMinor: parseRupees(amount.value) ?? 0, cardLast4: last4.value, pincode: pin.value.trim(),
  }));
  if (!r) return;
  c.value = r.claim;
  problems.value = r.problems;
  if (r.ok) emit("changed");
}
async function giveBack() {
  const ok = await run(async () => {
    await app.api.releaseClaim(c.value.id);
    return true;
  });
  if (ok) {
    app.toast("Given back. Someone else can place it.");
    emit("changed");
    emit("close");
  }
}
</script>

<template>
  <Sheet label="Place this order" @close="emit('close')">
    <template v-if="c.state === 'CLAIMED'">
      <div class="om-row between">
        <h2 class="om-h2">Place this order</h2>
        <span class="om-pill" :class="left < 5 * 60_000 ? 'warn' : 'brand'"><Clock :size="12" /> <span class="om-num">{{ leftText }}</span></span>
      </div>
      <p class="om-small om-muted mt-6 mb-14">{{ c.request.product }} on {{ storeName(c.request.store) }} with your {{ c.request.bank }} card · you earn <b class="u-good">{{ rupees(c.request.earnMinor) }}</b></p>

      <div class="om-card flat tint">
        <div class="om-row u-top"><MapPin :size="18" class="u-brand mt-2" />
          <div class="u-grow"><b>Deliver to this address</b><div class="om-small mt-4">{{ address }}</div></div>
        </div>
        <div class="om-grid2 mt-12">
          <button class="om-btn alt small u-wfull" type="button" @click="copy"><Copy :size="16" /> Copy address</button>
          <a class="om-btn small u-wfull" :href="c.storeUrl" target="_blank" rel="noopener noreferrer">Open {{ storeName(c.request.store) }} <ExternalLink :size="14" /></a>
        </div>
      </div>
      <p class="om-hint mx-2 mt-10 mb-16">Order exactly this item, for {{ rupees(c.request.orderMinor) }} or less, paid with your {{ c.request.bank }} card.</p>

      <h3 class="om-h3 mb-10">Then tell us the order</h3>
      <div class="om-field"><label for="om-poid">Store order ID</label><input id="om-poid" v-model="orderId" class="om-input" autocapitalize="characters" spellcheck="false" maxlength="32" /></div>
      <div class="om-grid2">
        <div class="om-field"><label for="om-pamt">Amount paid (₹)</label><input id="om-pamt" v-model="amount" class="om-input om-num" inputmode="decimal" /></div>
        <div class="om-field"><label for="om-ppin">Delivery PIN code</label><input id="om-ppin" v-model="pin" class="om-input om-num" inputmode="numeric" maxlength="6" /></div>
      </div>
      <div class="om-field"><label for="om-pcard">Paid with</label>
        <select id="om-pcard" v-model="last4" class="om-input"><option v-for="k in mine" :key="k.id" :value="k.last4">{{ k.bank }} {{ k.network }} •••• {{ k.last4 }}</option></select>
      </div>
      <div v-if="problems.length" class="om-error" role="alert">
        <div class="om-row gap-6 u-bold"><TriangleAlert :size="16" /> Please check</div>
        <ul class="mt-6 mb-0 pl-20"><li v-for="p in problems" :key="p">{{ p }}</li></ul>
      </div>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
      <button class="om-btn" type="button" :disabled="busy || !orderId || !pin || left === 0" @click="submit">Submit order</button>
      <button class="om-btn ghost mt-6" type="button" :disabled="busy" @click="giveBack">I can't place it, give it back</button>
    </template>
    <div v-else class="u-center pt-16 pb-8">
      <div class="om-empty p-0">
        <span class="ring" :class="{ 'u-bg-good u-good': c.state === 'SUBMITTED' }">
          <CircleCheck v-if="c.state === 'SUBMITTED'" :size="30" /><Clock v-else :size="30" />
        </span>
      </div>
      <h2 class="om-h2 mt-14">{{ c.state === "SUBMITTED" ? "Order submitted" : "This claim has ended" }}</h2>
      <p class="om-small om-muted">{{ c.state === "SUBMITTED" ? `You'll get ${rupees(c.request.orderMinor)} back plus ${rupees(c.request.earnMinor)} after delivery.` : "The time to place it ran out, so it went back to the queue." }}</p>
      <button class="om-btn mt-14" type="button" @click="emit('close')">Done</button>
    </div>
  </Sheet>
</template>
