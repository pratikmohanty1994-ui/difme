<script setup lang="ts">
// A purchase the budget does not cover: the shopper approves it on the trusted surface. Nothing before this tap charges a card or shows the
// address to anyone; the agent prepared the deal but cannot approve it. The phone signs the approval with the key in
// its TEE (surface_confirm), the service checks it against the allowance as a closed mandate, the card's holder approves
// the hold (or the payment) with the card's passkey, and only then does the address go to the winning partner.
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { Fingerprint, Lock, ReceiptText, MapPin, Plus, ShieldCheck } from "@lucide/vue";
import { startCardEnrolment, useAction, useApp } from "../context";
import type { Address, CardRef, Order, Run } from "../model";
import { rupees } from "../money";
import Sheet from "../ui/Sheet.vue";
import AddressForm from "../ui/AddressForm.vue";

const props = defineProps<{ run: Run }>();
const emit = defineEmits<{ close: []; approved: [order: Order] }>();
const app = useApp();
const { busy, error, run: act } = useAction();

const addresses = ref<Address[] | null>(null);
const cards = ref<CardRef[] | null>(null);
const addressId = ref<string>();
const cardRef = ref<string>();
const adding = ref(false);

const route = computed(() => props.run.routes.find((r) => r.id === props.run.chosen)!);
const exchange = computed(() => route.value.kind === "exchange");
const amount = computed(() => {
  const r = route.value;
  return r.kind === "own-card" ? r.payAtMostMinor : props.run.deal?.award?.split.bMinor ?? r.payAtMostMinor;
});
const winner = computed(() => props.run.deal?.award?.winner.nodeRef);
const usable = computed(() => {
  const r = route.value;
  return r.kind === "own-card" ? (cards.value ?? []).filter((c) => c.ref === r.card?.ref) : cards.value ?? [];
});
const allowance = computed(() => app.allowance.value);
const monthLeft = computed(() => (allowance.value ? allowance.value.monthlyMaxMinor - allowance.value.spentMinor : 0));
const within = computed(() => !!allowance.value && allowance.value.status === "ACTIVE" && amount.value <= allowance.value.perOrderMaxMinor && amount.value <= monthLeft.value);
const ready = computed(() => !!addressId.value && !!cardRef.value && within.value && app.device.kind !== "none");

async function load() {
  const [a, c] = await Promise.all([app.api.addresses(), app.api.cards()]);
  addresses.value = a;
  cards.value = c;
  addressId.value ??= (a.find((x) => x.isDefault) ?? a[0])?.id;
  if (!usable.value.some((x) => x.ref === cardRef.value)) cardRef.value = usable.value[0]?.ref;
}
const onFocus = () => void load().catch(() => undefined);
onMounted(async () => {
  await act(load);
  window.addEventListener("focus", onFocus);
});
onBeforeUnmount(() => window.removeEventListener("focus", onFocus));

function saved(a: Address) {
  adding.value = false;
  addresses.value = [...(addresses.value ?? []), a];
  addressId.value = a.id;
}

async function addCard() {
  const done = await act(() => startCardEnrolment(app));
  if (done) await act(load);
  else if (done === false) app.toast("Finish adding the card on the page that opened, then come back.");
}

async function approve() {
  const order = await act(async () => {
    const d = await app.api.draftApproval(props.run.id, addressId.value!, cardRef.value!);
    const proof = await app.device.confirm("approve", d.mandateId, d.digest);
    const o = await app.api.approve(props.run.id, proof);
    app.allowance.value = await app.api.allowance().catch(() => app.allowance.value);
    return o;
  });
  if (order) emit("approved", order);
}
</script>

<template>
  <Sheet label="Approve the purchase" @close="emit('close')">
    <h2 class="om-h2">Approve the purchase</h2>
    <p class="om-hint mt-4 mb-16">{{ run.product?.name }}</p>

    <div class="om-card tint mb-16">
      <div class="om-kv total pt-0"><span>{{ exchange ? "Held on your card" : "You pay" }}</span><span>{{ rupees(amount) }}</span></div>
      <div class="om-trust mt-6"><Lock :size="16" />{{ exchange ? run.product?.bill ? "Charged when the biller takes payment, then kept in escrow until a day after the biller confirms it. Released if it isn't paid." : "Charged when the shop takes payment, then kept in escrow until delivery and the 7-day dispute window. Released if it isn't bought." : "Paid now, with one-time card details made for this order." }}</div>
      <div v-if="exchange && winner" class="om-trust mt-6"><MapPin :size="16" />Your {{ run.product?.booking ? "name and phone number go" : run.product?.bill ? "number for this bill goes" : "address goes" }} to partner #{{ winner }} only, and only after you approve.</div>
      <div v-if="exchange" class="om-trust mt-6"><ReceiptText :size="16" />{{ run.product?.booking ? "It is booked in your name with the partner's card. It can't be changed or cancelled afterwards. If it isn't as booked, ask for your money back within 7 days." : run.product?.bill ? "The partner's card pays the biller. If the biller doesn't confirm it, your money comes back. Tell us within a day if something is wrong." : "The shop's bill will be in the partner's name, not yours. That can affect warranty claims and GST credit. Returns go through OfferMate." }}</div>
      <div class="om-trust mt-6"><ShieldCheck :size="16" />
        <span v-if="allowance && within">Inside your limits: {{ rupees(allowance.perOrderMaxMinor) }} an order, {{ rupees(monthLeft) }} left this month.</span>
        <span v-else>This is over your budget. <button class="om-btn ghost small p-0" type="button" @click="app.openAllowance()">Change it</button></span>
      </div>
    </div>

    <h3 class="om-h3 mb-8">{{ run.product?.booking || run.product?.bill ? "In this name" : "Deliver to" }}</h3>
    <div v-if="addresses === null" class="om-skel h-72" />
    <template v-else>
      <div class="om-stack" role="radiogroup" aria-label="Deliver to">
        <button v-for="a in addresses" :key="a.id" type="button" class="om-option" role="radio" :aria-checked="addressId === a.id" @click="addressId = a.id">
          <span class="om-radio" />
          <span class="u-grow u-min0"><b>{{ a.label }}</b> · {{ a.name }}<br /><span class="om-small om-muted">{{ a.line }}, {{ a.city }} {{ a.pincode }}</span></span>
        </button>
      </div>
      <AddressForm v-if="adding" class="mt-12" @saved="saved" @cancel="adding = false" />
      <button v-else class="om-btn ghost mt-4" type="button" @click="adding = true"><Plus :size="18" />Add an address</button>
    </template>

    <h3 class="om-h3 mt-16 mb-8">{{ exchange ? "Card for the hold" : "Card" }}</h3>
    <div v-if="cards === null" class="om-skel h-72" />
    <template v-else>
      <div class="om-stack" role="radiogroup" aria-label="Card">
        <button v-for="c in usable" :key="c.ref" type="button" class="om-option" role="radio" :aria-checked="cardRef === c.ref" @click="cardRef = c.ref">
          <span class="om-radio" />
          <span class="u-grow">{{ c.bank }} · {{ c.network }} •• {{ c.last4 }}</span>
        </button>
      </div>
      <button v-if="exchange || !usable.length" class="om-btn ghost mt-4" type="button" :disabled="busy" @click="addCard"><Plus :size="18" />Add a card</button>
    </template>

    <p class="om-hint mt-12">After this, your card asks for its passkey for this one purchase.</p>
    <p v-if="error" class="om-error mt-12" role="alert">{{ error }}</p>
    <p v-if="app.device.kind === 'none'" class="om-sample">Approve this in the OfferMate app on your phone: its key confirms it's you.</p>
    <button class="om-btn mt-12" type="button" :disabled="!ready || busy" @click="approve"><Fingerprint :size="20" />Approve {{ rupees(amount) }}</button>
  </Sheet>
</template>
