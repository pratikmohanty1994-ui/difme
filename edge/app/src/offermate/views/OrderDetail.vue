<script setup lang="ts">
// One order: the timeline and what the shopper can do at this point (confirm delivery, cancel for a refund from escrow,
// or report a problem, which keeps the money in escrow until it is resolved).
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { Bot, Check, ChevronLeft, Clock, ExternalLink, Hand, ShieldCheck, TriangleAlert, Undo2 } from "@lucide/vue";
import { ago, useAction, useApp } from "../context";
import { rupees } from "../money";
import type { Order } from "../model";
import { LABEL, PATH, STEP_TEXT, TONE } from "../status";
import StoreMark from "../ui/StoreMark.vue";
import Sheet from "../ui/Sheet.vue";

const props = defineProps<{ id: string }>();
const emit = defineEmits<{ back: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const order = ref<Order | null>(null);
const reporting = ref(false);
const reason = ref("Not delivered");
const text = ref("");
let timer: ReturnType<typeof setInterval> | undefined;

async function load() {
  const o = await run(() => app.api.order(props.id));
  if (o) order.value = o;
}
onMounted(() => {
  void load();
  timer = setInterval(load, 4000);
});
onBeforeUnmount(() => clearInterval(timer));

const at = computed(() => (order.value ? PATH.indexOf(order.value.state) : -1));
function when(s: string) {
  return order.value?.events.find((e) => e.state === s)?.atMs;
}
async function act(fn: (id: string) => Promise<Order>, done: string) {
  const o = await run(() => fn(props.id));
  if (o) {
    order.value = o;
    app.toast(done);
  }
}
async function report() {
  const o = await run(() => app.api.reportProblem(props.id, reason.value, text.value));
  if (o) {
    order.value = o;
    reporting.value = false;
    app.toast("We've got it. Your money stays in escrow while we look into it.");
  }
}
</script>

<template>
  <main class="om-page">
    <button class="om-back" type="button" @click="emit('back')"><ChevronLeft :size="18" /> Orders</button>
    <div v-if="!order" class="om-stack" aria-busy="true"><div class="om-skel h-90" /><div class="om-skel h-260" /></div>
    <template v-else>
      <div class="om-card om-row mt-8">
        <StoreMark :store="order.quote.product.store" size="lg" />
        <div class="u-grow u-min0">
          <div class="om-h3">{{ order.quote.product.name }}</div>
          <div class="om-small om-muted">{{ order.quote.offer.bank }} offer · {{ order.payMethod === "upi" ? "UPI" : "Card" }}</div>
          <span class="om-pill mt-8" :class="TONE[order.state]">{{ LABEL[order.state] }}</span>
        </div>
      </div>

      <section class="om-card om-section" aria-label="Progress">
        <ol v-if="at >= 0 || order.state === 'AWAITING_PAYMENT'" class="om-steps">
          <li v-for="(s, i) in PATH" :key="s" :class="{ done: i <= at, now: i === at + 1 }">
            <span class="bullet"><Check v-if="i <= at" :size="15" /><Clock v-else-if="i === at + 1" :size="15" /></span>
            <div>
              <div class="u-bold">{{ STEP_TEXT[s] }}</div>
              <div v-if="when(s)" class="om-small om-muted">{{ ago(when(s)!) }}</div>
              <div v-if="s === 'PLACED' && order.fulfilment" class="om-small om-muted om-row gap-6">
                <component :is="order.fulfilment === 'agent' ? Bot : Hand" :size="14" />
                {{ order.fulfilment === "agent" ? "By a cardholder's agent" : "By a cardholder" }}<template v-if="order.storeOrderId"> · {{ order.storeOrderId }}</template>
              </div>
            </div>
          </li>
        </ol>
        <ul v-else class="om-list u-plain m-0 p-0">
          <li v-for="e in [...order.events].reverse()" :key="e.atMs + e.state" class="om-li">
            <span class="grow"><span class="title">{{ LABEL[e.state] }}</span><br /><span class="sub">{{ e.note }}</span></span>
            <span class="om-small om-muted">{{ ago(e.atMs) }}</span>
          </li>
        </ul>
      </section>

      <section class="om-card om-section" aria-label="Payment">
        <div class="om-kv"><span>You paid</span><span>{{ rupees(order.quote.payMinor) }}</span></div>
        <div class="om-kv"><span>You save</span><span class="good">{{ rupees(order.quote.saveMinor) }}</span></div>
        <div v-if="order.refundMinor" class="om-kv"><span>Refund</span><span class="good">{{ rupees(order.refundMinor) }}</span></div>
        <div class="om-kv"><span>Delivering to</span><span>{{ order.deliverTo.name }}, {{ order.deliverTo.city }} {{ order.deliverTo.pincode }}</span></div>
        <div v-if="['IN_ESCROW', 'PLACED', 'SHIPPED', 'DELIVERED', 'DISPUTED'].includes(order.state)" class="om-trust mt-10">
          <ShieldCheck :size="18" /> {{ rupees(order.quote.payMinor) }} is held in escrow
        </div>
      </section>

      <p v-if="error" class="om-error mt-16" role="alert">{{ error }}</p>
      <div class="om-stack mt-18">
        <a v-if="order.trackingUrl && order.state === 'SHIPPED'" class="om-btn alt" :href="order.trackingUrl" target="_blank" rel="noopener noreferrer">Track with the courier <ExternalLink :size="16" /></a>
        <button v-if="order.state === 'DELIVERED' || order.state === 'SHIPPED'" class="om-btn" type="button" :disabled="busy"
          @click="act(app.api.confirmDelivery, 'Thanks! The payment has been released.')">
          <Check :size="18" /> I received it
        </button>
        <button v-if="['PLACED', 'SHIPPED', 'DELIVERED'].includes(order.state)" class="om-btn alt" type="button" @click="reporting = true">
          <TriangleAlert :size="18" /> Report a problem
        </button>
        <button v-if="order.state === 'IN_ESCROW' || order.state === 'AWAITING_PAYMENT'" class="om-btn danger" type="button" :disabled="busy"
          @click="act(app.api.cancel, order.state === 'IN_ESCROW' ? 'Cancelled. Your refund is on its way.' : 'Order cancelled.')">
          <Undo2 :size="18" /> {{ order.state === "IN_ESCROW" ? "Cancel and get a refund" : "Cancel order" }}
        </button>
      </div>
    </template>

    <Sheet v-if="reporting" label="Report a problem" @close="reporting = false">
      <h2 class="om-h2 mb-14">Report a problem</h2>
      <div class="om-stack gap-8" role="radiogroup" aria-label="What went wrong">
        <button v-for="r in ['Not delivered', 'Wrong or damaged item', 'Charged a different amount', 'Something else']" :key="r" type="button"
          class="om-option px-14 pt-12 pb-12" role="radio" :aria-checked="reason === r" @click="reason = r">
          <span class="om-radio" /><span>{{ r }}</span>
        </button>
      </div>
      <div class="om-field mt-14">
        <label for="om-ptext">What happened?</label>
        <textarea id="om-ptext" v-model="text" class="om-input px-16 pt-12 pb-12 area" rows="3" maxlength="500" />
      </div>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
      <button class="om-btn" type="button" :disabled="busy" @click="report">Send</button>
    </Sheet>
  </main>
</template>
