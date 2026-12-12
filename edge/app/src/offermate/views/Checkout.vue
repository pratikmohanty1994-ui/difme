<script setup lang="ts">
// Checkout: where to deliver, how to pay, then the payment approval. The money goes into escrow and stays there until
// the shopper confirms delivery. Approving the payment is always the shopper's own tap: no agent approves it.
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { ChevronLeft, CircleCheck, CreditCard, Lock, MapPin, Plus, ShieldCheck, Smartphone } from "@lucide/vue";
import { useAction, useApp } from "../context";
import { rupees } from "../money";
import type { Address, Order, PayMethod, Quote } from "../model";
import StoreMark from "../ui/StoreMark.vue";
import AddressForm from "../ui/AddressForm.vue";

const props = defineProps<{ quote: Quote }>();
const emit = defineEmits<{ back: []; done: [orderId: string] }>();
const app = useApp();
const { busy, error, run } = useAction();

const addresses = ref<Address[] | null>(null);
const addressId = ref("");
const adding = ref(false);
const pay = ref<PayMethod>("upi");
const upiId = ref(app.profile.value?.upiId ?? "");
const order = ref<Order | null>(null);
const now = ref(Date.now());
let timer: ReturnType<typeof setInterval> | undefined;

const left = computed(() => Math.max(0, props.quote.expiresAtMs - now.value));
const leftText = computed(() => `${Math.floor(left.value / 60_000)}:${String(Math.floor((left.value % 60_000) / 1000)).padStart(2, "0")}`);
const upiOk = computed(() => /^[a-z0-9._-]{2,64}@[a-z][a-z0-9]{1,31}$/i.test(upiId.value.trim()));
const ready = computed(() => !!addressId.value && (pay.value === "card" || upiOk.value) && left.value > 0);

onMounted(async () => {
  timer = setInterval(() => (now.value = Date.now()), 1000);
  await run(async () => {
    addresses.value = await app.api.addresses();
    addressId.value = addresses.value.find((a) => a.isDefault)?.id ?? addresses.value[0]?.id ?? "";
    adding.value = addresses.value.length === 0;
  });
});
onBeforeUnmount(() => clearInterval(timer));

function added(a: Address) {
  addresses.value = [...(addresses.value ?? []), a];
  addressId.value = a.id;
  adding.value = false;
}

async function place() {
  const o = await run(() => app.api.placeOrder(props.quote.id, addressId.value, pay.value, pay.value === "upi" ? upiId.value.trim() : undefined));
  if (o) order.value = o;
}
async function approve() {
  const o = await run(() => app.api.approvePayment(order.value!.id));
  if (o) order.value = o;
}
</script>

<template>
  <main class="om-page bare">
    <button class="om-back" type="button" @click="order ? emit('done', order.id) : emit('back')"><ChevronLeft :size="18" /> {{ order ? "Done" : "Back" }}</button>

    <template v-if="!order">
      <h1 class="om-h1 u-f26 mt-8">Checkout</h1>
      <div class="om-card om-row mt-12">
        <StoreMark :store="quote.product.store" />
        <div class="u-grow u-min0">
          <div class="om-h3">{{ quote.product.name }}</div>
          <div class="om-small om-muted">{{ quote.offer.bank }} offer · price held for <span class="om-num">{{ leftText }}</span></div>
        </div>
      </div>

      <section class="om-section" aria-label="Deliver to">
        <div class="om-section-head"><h2 class="om-h2">Deliver to</h2>
          <button v-if="!adding && addresses?.length" class="om-btn ghost small" type="button" @click="adding = true"><Plus :size="16" /> New</button>
        </div>
        <div v-if="adding" class="om-card"><AddressForm @saved="added" @cancel="adding = false" /></div>
        <div v-else-if="addresses" class="om-stack" role="radiogroup" aria-label="Delivery address">
          <button v-for="a in addresses" :key="a.id" type="button" class="om-option" role="radio" :aria-checked="a.id === addressId" @click="addressId = a.id">
            <span class="om-radio" />
            <span class="u-grow u-min0">
              <span class="om-row gap-8"><b>{{ a.name }}</b><span class="om-pill">{{ a.label }}</span></span>
              <span class="om-small om-muted">{{ a.line }}, {{ a.city }} {{ a.pincode }}</span>
            </span>
            <MapPin :size="18" class="om-muted" />
          </button>
        </div>
        <div v-else class="om-skel h-72" />
      </section>

      <section class="om-section" aria-label="Pay with">
        <div class="om-section-head"><h2 class="om-h2">Pay with</h2></div>
        <div class="om-stack" role="radiogroup" aria-label="Payment method">
          <button type="button" class="om-option" role="radio" :aria-checked="pay === 'upi'" @click="pay = 'upi'">
            <span class="om-radio" />
            <span class="u-grow"><b>UPI</b><br /><span class="om-small om-muted">Approve in your UPI app</span></span>
            <Smartphone :size="20" class="om-muted" />
          </button>
          <div v-if="pay === 'upi'" class="om-field mt-0 mb-4">
            <label for="om-upi">Your UPI ID</label>
            <input id="om-upi" v-model="upiId" class="om-input" autocomplete="off" autocapitalize="none" spellcheck="false" placeholder="name@bank" />
          </div>
          <button type="button" class="om-option" role="radio" :aria-checked="pay === 'card'" @click="pay = 'card'">
            <span class="om-radio" />
            <span class="u-grow"><b>Debit or credit card</b><br /><span class="om-small om-muted">Held on your card, charged after delivery</span></span>
            <CreditCard :size="20" class="om-muted" />
          </button>
        </div>
      </section>

      <section class="om-card om-section" aria-label="Price">
        <div class="om-kv"><span>List price</span><span>{{ rupees(quote.listMinor) }}</span></div>
        <div class="om-kv"><span>{{ quote.offer.bank }} discount, shared</span><span class="good">−{{ rupees(quote.saveMinor) }}</span></div>
        <hr class="om-divider mt-8 mb-0" />
        <div class="om-kv total"><span>You pay</span><span>{{ rupees(quote.payMinor) }}</span></div>
      </section>

      <div class="om-trust mx-4 mt-18 mb-18"><ShieldCheck :size="18" /> Held in escrow by our payment partner until you confirm delivery. Cancel any time before it's ordered.</div>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
      <button class="om-btn" type="button" :disabled="!ready || busy" @click="place"><Lock :size="18" /> Pay {{ rupees(quote.payMinor) }}</button>
      <p v-if="left === 0" class="om-small om-muted u-center">This price has expired. Go back and choose the offer again.</p>
    </template>

    <template v-else-if="order.state === 'AWAITING_PAYMENT'">
      <div class="u-center pt-32 pb-8">
        <div class="om-empty p-0"><span class="ring"><component :is="order.payMethod === 'upi' ? Smartphone : CreditCard" :size="28" /></span></div>
        <h1 class="om-h1 u-f26 mt-16">Approve {{ rupees(order.quote.payMinor) }}</h1>
        <p class="om-lead">{{ order.payMethod === "upi" ? `A collect request is on its way to ${upiId.trim()}. Approve it in your UPI app.` : "Approve the hold on your card." }}</p>
      </div>
      <div class="om-card om-row">
        <ShieldCheck :size="22" class="u-good" />
        <span class="om-small">Paid to escrow, not to a person. Released to the cardholder only after you confirm delivery.</span>
      </div>
      <p v-if="app.api.auth.kind === 'sample'" class="om-sample">Sample: no money moves. Tap below to stand in for your {{ order.payMethod === "upi" ? "UPI app" : "bank" }}.</p>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
      <button class="om-btn" type="button" :disabled="busy" @click="approve">I approved the payment</button>
    </template>

    <template v-else>
      <div class="u-center pt-40 pb-16">
        <div class="om-empty p-0"><span class="ring u-bg-good u-good"><CircleCheck :size="32" /></span></div>
        <h1 class="om-h1 u-f26 mt-16">You're all set</h1>
        <p class="om-lead">{{ rupees(order.quote.payMinor) }} is safe in escrow. A cardholder's agent will place your order with {{ order.quote.offer.bank }} shortly.</p>
      </div>
      <div class="om-card">
        <div class="om-kv"><span>You save</span><span class="good">{{ rupees(order.quote.saveMinor) }}</span></div>
        <div class="om-kv"><span>Delivering to</span><span>{{ order.deliverTo.name }}, {{ order.deliverTo.city }}</span></div>
      </div>
      <button class="om-btn mt-20" type="button" @click="emit('done', order.id)">Track my order</button>
    </template>
  </main>
</template>
