<script setup lang="ts">
// The shopper's allowance for their agent: an open mandate at vc-mandate-svc, signed on this phone (the holder key in
// the TEE) and confirmed on the trusted surface. Every purchase is checked against it as a closed mandate. It caps
// what the agent may prepare; it never lets the agent approve: each purchase still needs the shopper's own tap.
import { computed, ref } from "vue";
import { Fingerprint, ShieldCheck } from "@lucide/vue";
import { useAction, useApp } from "../context";
import { parseRupees, rupees } from "../money";
import Sheet from "../ui/Sheet.vue";

const emit = defineEmits<{ close: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const current = computed(() => (app.allowance.value?.status === "ACTIVE" ? app.allowance.value : null));
const editing = ref(!current.value);
const perOrder = ref(current.value ? String(current.value.perOrderMaxMinor / 100) : "25,000");
const perMonth = ref(current.value ? String(current.value.monthlyMaxMinor / 100) : "75,000");
const days = ref(90);
const DAYS = [30, 90, 180];

const perOrderMinor = computed(() => parseRupees(perOrder.value));
const perMonthMinor = computed(() => parseRupees(perMonth.value));
const ok = computed(() => !!perOrderMinor.value && !!perMonthMinor.value && perMonthMinor.value >= perOrderMinor.value && app.device.kind !== "none");
const spentShare = computed(() => (current.value ? { width: `${Math.min(100, Math.round((current.value.spentMinor / current.value.monthlyMaxMinor) * 100))}%` } : {}));

async function sign() {
  const a = await run(async () => {
    const draft = await app.api.draftAllowance({ perOrderMaxMinor: perOrderMinor.value!, monthlyMaxMinor: perMonthMinor.value!, validDays: days.value, holder: await app.device.holder() });
    const signed = await app.device.signMandate(draft.mandate);
    const proof = await app.device.confirm("register", draft.mandateId, signed.digest);
    return app.api.registerAllowance(draft.mandateId, signed.jws, proof);
  });
  if (!a) return;
  app.allowance.value = a;
  app.toast(`Your agent may spend up to ${rupees(a.perOrderMaxMinor)} an order.`);
  emit("close");
}

async function revoke() {
  const id = current.value!.mandateId;
  const a = await run(async () => app.api.revokeAllowance(id, await app.device.confirm("revoke", id)));
  if (!a) return;
  app.allowance.value = a;
  app.toast("Allowance revoked. Your agent can't buy anything now.");
  emit("close");
}
</script>

<template>
  <Sheet label="Your agent's allowance" @close="emit('close')">
    <div class="om-row mb-6"><span class="om-mark u-bg-brand"><ShieldCheck :size="20" /></span><h2 class="om-h2">Your agent's allowance</h2></div>
    <p class="om-hint mb-16">How much your agent may line up for you. It can never approve a payment: every purchase still needs your tap.</p>

    <div v-if="current && !editing" class="om-card tint">
      <div class="om-kv"><span>Per order</span><b>{{ rupees(current.perOrderMaxMinor) }}</b></div>
      <div class="om-kv"><span>Per month</span><b>{{ rupees(current.monthlyMaxMinor) }}</b></div>
      <div class="om-progress mt-8" role="img" :aria-label="`${rupees(current.spentMinor)} used this month`"><span :style="spentShare" /></div>
      <div class="om-small om-muted mt-6">{{ rupees(current.spentMinor) }} used · until {{ new Date(current.expiresAtMs).toLocaleDateString("en-IN", { day: "numeric", month: "short", year: "numeric" }) }}</div>
      <div class="om-small om-muted mt-6 om-mono">{{ current.mandateId }}</div>
      <div class="om-grid2 mt-16">
        <button class="om-btn small alt" type="button" @click="editing = true">Change</button>
        <button class="om-btn small danger" type="button" :disabled="busy || app.device.kind === 'none'" @click="revoke">Revoke</button>
      </div>
    </div>

    <form v-else @submit.prevent="sign">
      <div class="om-grid2">
        <div class="om-field">
          <label for="om-al-order">Per order (₹)</label>
          <input id="om-al-order" v-model="perOrder" class="om-input" inputmode="decimal" autocomplete="off" />
        </div>
        <div class="om-field">
          <label for="om-al-month">Per month (₹)</label>
          <input id="om-al-month" v-model="perMonth" class="om-input" inputmode="decimal" autocomplete="off" />
        </div>
      </div>
      <p class="om-label mb-6">Valid for</p>
      <div class="om-seg" role="tablist" aria-label="Valid for">
        <button v-for="d in DAYS" :key="d" type="button" role="tab" :aria-selected="days === d" @click="days = d">{{ d }} days</button>
      </div>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
      <p v-if="app.device.kind === 'none'" class="om-sample">Set your allowance in the OfferMate app on your phone: its key signs it.</p>
      <p v-else-if="app.device.kind === 'simulated'" class="om-sample">Sample: there is no device key here, so the signature is simulated.</p>
      <button class="om-btn" type="submit" :disabled="!ok || busy"><Fingerprint :size="20" />Sign on this phone</button>
      <button v-if="current" class="om-btn ghost mt-4" type="button" @click="editing = false">Keep the current one</button>
    </form>
  </Sheet>
</template>
