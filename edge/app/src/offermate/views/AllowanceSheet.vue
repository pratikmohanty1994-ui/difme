<script setup lang="ts">
// The budget the shopper gives their agent: an open mandate at vc-mandate-svc, signed on this phone (the holder key in
// the TEE), and a standing card mandate approved once with the card's passkey. It says how much per order and per
// month, the least a purchase must save, the card, the address and until when. Inside it the agent buys without asking
// again, each purchase checked against it as a closed mandate; anything outside it waits for the shopper.
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { CreditCard, Fingerprint, Plus, ShieldCheck } from "@lucide/vue";
import { startCardEnrolment, useAction, useApp } from "../context";
import type { Address, CardRef } from "../model";
import { parseRupees, rupees } from "../money";
import { LIMITS } from "../limits";
import Sheet from "../ui/Sheet.vue";
import AddressForm from "../ui/AddressForm.vue";

const emit = defineEmits<{ close: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const current = computed(() => (app.allowance.value?.status === "ACTIVE" ? app.allowance.value : null));
const editing = ref(!current.value);
const perOrder = ref(current.value ? String(current.value.perOrderMaxMinor / 100) : "15,000");
const perMonth = ref(current.value ? String(current.value.monthlyMaxMinor / 100) : "75,000");
const days = ref(90);
const DAYS = [30, 90, 180];
const minSave = ref(current.value?.budget ? String(current.value.budget.minSaveMinor / 100) : "100");
const addresses = ref<Address[] | null>(null);
const cards = ref<CardRef[] | null>(null);
const addressId = ref(current.value?.budget?.addressId);
const cardRef = ref(current.value?.budget?.cardRef);
const adding = ref(false);

async function load() {
  const [a, c] = await Promise.all([app.api.addresses(), app.api.cards()]);
  addresses.value = a;
  cards.value = c;
  if (!a.some((x) => x.id === addressId.value)) addressId.value = (a.find((x) => x.isDefault) ?? a[0])?.id;
  if (!c.some((x) => x.ref === cardRef.value)) cardRef.value = c[0]?.ref;
}
async function refresh() {
  app.allowance.value = await app.api.allowance();
}
// back from the card's page: its card, or its approval of the budget, may be there now
const onFocus = () => void Promise.all([load(), refresh()]).catch(() => undefined);
onMounted(async () => {
  await run(load);
  window.addEventListener("focus", onFocus);
});
onBeforeUnmount(() => window.removeEventListener("focus", onFocus));

function saved(a: Address) {
  adding.value = false;
  addresses.value = [...(addresses.value ?? []), a];
  addressId.value = a.id;
}
async function addCard() {
  const done = await run(() => startCardEnrolment(app));
  if (done) await run(load);
  else if (done === false) app.toast("Finish adding the card on the page that opened, then come back.");
}

const perOrderMinor = computed(() => parseRupees(perOrder.value));
const perMonthMinor = computed(() => parseRupees(perMonth.value));
const minSaveMinor = computed(() => (minSave.value.trim() === "0" ? 0 : parseRupees(minSave.value)));
const budget = computed(() => current.value?.budget ?? null);
const payCard = computed(() => cards.value?.find((c) => c.ref === budget.value?.cardRef));
const sendTo = computed(() => addresses.value?.find((a) => a.id === budget.value?.addressId));
const L = LIMITS.allowance;
// checked before the budget in force is ended, so a new one is never refused after that
const ok = computed(() => !!perOrderMinor.value && !!perMonthMinor.value && perOrderMinor.value >= L.perOrderMin && perMonthMinor.value >= perOrderMinor.value && perMonthMinor.value <= L.max
  && minSaveMinor.value !== null && minSaveMinor.value < perOrderMinor.value && !!addressId.value && !!cardRef.value && app.device.kind !== "none");
const spentShare = computed(() => (current.value ? { width: `${Math.min(100, Math.round((current.value.spentMinor / current.value.monthlyMaxMinor) * 100))}%` } : {}));

async function sign() {
  const a = await run(async () => {
    // a new budget replaces the one in force, which the shopper ends with the same key
    if (current.value) app.allowance.value = await app.api.revokeAllowance(current.value.mandateId, await app.device.confirm("revoke", current.value.mandateId));
    const draft = await app.api.draftAllowance({ perOrderMaxMinor: perOrderMinor.value!, monthlyMaxMinor: perMonthMinor.value!, validDays: days.value, holder: await app.device.holder(),
      budget: { addressId: addressId.value!, cardRef: cardRef.value!, minSaveMinor: minSaveMinor.value! } });
    const signed = await app.device.signMandate(draft.mandate);
    const proof = await app.device.confirm("register", draft.mandateId, signed.digest);
    return app.api.registerAllowance(draft.mandateId, signed.jws, proof);
  });
  if (!a) return;
  app.allowance.value = a;
  editing.value = false;
  if (a.budget?.approvalUrl) await approveOnCard();
}

/** The card's own approval of the budget, once, on the agent PSP's page. */
async function approveOnCard() {
  const url = budget.value?.approvalUrl;
  if (!url) return;
  await run(() => app.device.open(url));
  await run(refresh);
  if (budget.value?.cardStatus !== "ACTIVE") return;
  app.toast("Your budget is on. Tell your agents what to buy.");
  emit("close");
}

async function revoke() {
  const id = current.value!.mandateId;
  const a = await run(async () => app.api.revokeAllowance(id, await app.device.confirm("revoke", id)));
  if (!a) return;
  app.allowance.value = a;
  app.toast("Budget ended. Your agents can't buy anything now.");
  emit("close");
}
</script>

<template>
  <Sheet label="Your budget" @close="emit('close')">
    <div class="om-row mb-6"><span class="om-mark u-bg-brand"><ShieldCheck :size="20" /></span><h2 class="om-h2">Your budget</h2></div>
    <p class="om-hint mb-16">Set it once. Your agents then buy what you ask for inside these limits, without asking again for each order. You can turn it off at any time.</p>

    <div v-if="current && !editing" class="om-card tint">
      <div class="om-kv"><span>Per order</span><b>{{ rupees(current.perOrderMaxMinor) }}</b></div>
      <div class="om-kv"><span>Per month</span><b>{{ rupees(current.monthlyMaxMinor) }}</b></div>
      <template v-if="budget">
        <div class="om-kv"><span>Buys only if it saves</span><b>{{ rupees(budget.minSaveMinor) }}</b></div>
        <div v-if="payCard" class="om-kv"><span>Pays with</span><b>{{ payCard.bank }} •• {{ payCard.last4 }}</b></div>
        <div v-if="sendTo" class="om-kv"><span>Sends to</span><b>{{ sendTo.label }}, {{ sendTo.city }}</b></div>
      </template>
      <div class="om-progress mt-8" role="img" :aria-label="`${rupees(current.spentMinor)} used this month`"><span :style="spentShare" /></div>
      <div class="om-small om-muted mt-6">{{ rupees(current.spentMinor) }} used · until {{ new Date(current.expiresAtMs).toLocaleDateString("en-IN", { day: "numeric", month: "short", year: "numeric" }) }}</div>
      <template v-if="budget?.cardStatus === 'WAITING'">
        <p class="om-hint mt-12 mb-0">Until your card approves this budget, your agents ask you about every purchase.</p>
        <button v-if="budget.approvalUrl" class="om-btn small mt-12" type="button" :disabled="busy" @click="approveOnCard"><CreditCard :size="18" />Approve with my card</button>
      </template>
      <p v-else-if="budget?.cardStatus === 'ENDED'" class="om-hint mt-12 mb-0">Your card's approval has ended. Change the budget to approve it again.</p>
      <div class="om-grid2 mt-16">
        <button class="om-btn small alt" type="button" @click="editing = true">Change</button>
        <button class="om-btn small danger" type="button" :disabled="busy || app.device.kind === 'none'" @click="revoke">Turn off</button>
      </div>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
    </div>

    <div v-else>
      <div class="om-grid2">
        <div class="om-field">
          <label for="om-al-order">One order, at most (₹)</label>
          <input id="om-al-order" v-model="perOrder" class="om-input" inputmode="decimal" autocomplete="off" />
        </div>
        <div class="om-field">
          <label for="om-al-month">One month, at most (₹)</label>
          <input id="om-al-month" v-model="perMonth" class="om-input" inputmode="decimal" autocomplete="off" />
        </div>
      </div>
      <p v-if="perOrderMinor && perOrderMinor < L.perOrderMin" class="om-error" role="alert">One order: at least {{ rupees(L.perOrderMin) }}.</p>
      <p v-else-if="perOrderMinor && perMonthMinor && perMonthMinor < perOrderMinor" class="om-error" role="alert">One month is at least the most for one order.</p>
      <p v-else-if="perMonthMinor && perMonthMinor > L.max" class="om-error" role="alert">One month: at most {{ rupees(L.max) }}.</p>
      <div class="om-field">
        <label for="om-al-save">Only buy if I save at least (₹)</label>
        <input id="om-al-save" v-model="minSave" class="om-input" inputmode="decimal" autocomplete="off" />
      </div>

      <p class="om-label mb-6">Pay with</p>
      <div v-if="cards === null" class="om-skel h-72" />
      <template v-else>
        <div class="om-stack" role="radiogroup" aria-label="Pay with">
          <button v-for="c in cards" :key="c.ref" type="button" class="om-option" role="radio" :aria-checked="cardRef === c.ref" @click="cardRef = c.ref">
            <span class="om-radio" /><span class="u-grow">{{ c.bank }} · {{ c.network }} •• {{ c.last4 }}</span>
          </button>
        </div>
        <button class="om-btn ghost mt-4" type="button" :disabled="busy" @click="addCard"><Plus :size="18" />Add a card</button>
      </template>

      <p class="om-label mt-12 mb-6">Deliver to</p>
      <div v-if="addresses === null" class="om-skel h-72" />
      <template v-else>
        <div class="om-stack" role="radiogroup" aria-label="Deliver to">
          <button v-for="a in addresses" :key="a.id" type="button" class="om-option" role="radio" :aria-checked="addressId === a.id" @click="addressId = a.id">
            <span class="om-radio" /><span class="u-grow u-min0"><b>{{ a.label }}</b> · {{ a.name }}<br /><span class="om-small om-muted">{{ a.line }}, {{ a.city }} {{ a.pincode }}</span></span>
          </button>
        </div>
        <AddressForm v-if="adding" class="mt-12" @saved="saved" @cancel="adding = false" />
        <button v-else class="om-btn ghost mt-4" type="button" @click="adding = true"><Plus :size="18" />Add an address</button>
      </template>

      <p class="om-label mt-12 mb-6">Keep it on for</p>
      <div class="om-seg" role="tablist" aria-label="Valid for">
        <button v-for="d in DAYS" :key="d" type="button" role="tab" :aria-selected="days === d" @click="days = d">{{ d }} days</button>
      </div>
      <ul class="om-hint">
        <li>With a partner's card, the shop's bill is in the partner's name, not yours.</li>
        <li>Your bank may still ask you to approve a payment, more often above ₹15,000.</li>
        <li>You get a notice of every purchase, and can turn this off at any time.</li>
      </ul>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
      <p v-if="app.device.kind === 'none'" class="om-sample">Set your budget in the OfferMate app on your phone: only your phone can confirm it.</p>
      <button class="om-btn" type="button" :disabled="!ok || busy" @click="sign"><Fingerprint :size="20" />Confirm my budget</button>
      <button v-if="current" class="om-btn ghost mt-4" type="button" @click="editing = false">Keep the current one</button>
    </div>
  </Sheet>
</template>
