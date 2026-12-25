<script setup lang="ts">
// One order: where it is, who bought it (and any failover), where the money is (the card hold, released or refunded),
// the signed proof chain behind it, and what the shopper can do now: ask to return it inside the window (the refund
// waits for the store to confirm) or keep it after all; on a development cluster, have the simulated store and carrier
// deliver it or take it back. Bought with the shopper's own card: approve
// the one purchase with the card's passkey on its agent payment page; the store then sells and delivers it.
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { Check, ChevronLeft, CircleCheck, ExternalLink, Hand, Lock, X, CircleMinus, Clock, CreditCard, FileCheck2, Truck, Undo2 } from "@lucide/vue";
import { visit } from "../buying";
import { arrives, dayText, nightsText, peopleText, takes } from "../bookings";
import { ago, useAction, useApp } from "../context";
import { bankCard, rupees, savesOn } from "../money";
import { ACTIVE, type Evidence, type Order, type OrderState } from "../model";
import { TONE, label, path, stepText } from "../status";
import PriceLines from "../ui/PriceLines.vue";
import ProductArt from "../ui/ProductArt.vue";
import StoreMark from "../ui/StoreMark.vue";
import Sheet from "../ui/Sheet.vue";
import { storeName } from "../stores";

const props = defineProps<{ id: string }>();
const emit = defineEmits<{ back: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const order = ref<Order | null>(null);
const evidence = ref<Evidence | null>(null);
const showProof = ref(false);
const returning = ref(false);
const disputing = ref(false);
const courier = ref("");
const tracking = ref("");
const fraction = ref(10_000);
const FRACTIONS = [[10_000, "All of it"], [5_000, "Half"], [2_500, "A quarter"]] as const;
const CHECKS = [["hashes", "Nothing changed"], ["links", "Nothing missing"], ["seal", "Sealed"], ["witnesses", "Witnessed"]] as const;
const PROOF: Record<string, string> = {
  "intent.opened": "You asked for it", "auction.awarded": "Best offer picked", "card.hold": "Money held on your card", "execute.approved": "Partner's card accepted",
  "order.placed": "Ordered at the store", "delivery.proved": "Delivery proved", "hold.captured": "Partner paid", "return.refunded": "Refunded",
  "credential.issued": "One-time card details made", "payment.approved": "Payment approved", "window.closed": "Return window closed",
};
let timer: ReturnType<typeof setInterval> | undefined;

async function load() {
  const o = await run(() => app.api.order(props.id));
  if (o) order.value = o;
  if (o && !ACTIVE.has(o.state)) clearInterval(timer);
}
onMounted(() => {
  void load();
  timer = setInterval(load, 2000);
});
onBeforeUnmount(() => clearInterval(timer));

const steps = computed(() => (order.value ? path(order.value) : []));
const at = computed(() => (order.value ? steps.value.indexOf(order.value.state) : -1));
const when = (s: OrderState) => order.value?.events.find((e) => e.state === s)?.atMs;
const notes = computed(() => [...(order.value?.events ?? [])].reverse());
const declined = computed(() => order.value?.attempts.filter((a) => a.responseCode !== "00") ?? []);
const until = (ms: number) => new Date(ms).toLocaleDateString("en-IN", { day: "numeric", month: "short" });
const clock = (ms: number) => new Date(ms).toLocaleTimeString("en-IN", { hour: "numeric", minute: "2-digit" });
const exchange = computed(() => order.value?.route === "exchange");
const refundFor = (bps: number) => {
  const s = order.value?.split;
  if (!s) return 0;
  const part = (v: number) => Math.round((v * bps) / 10_000);
  return part(s.aMinor) + part(s.yieldMinor) + part(s.feeMinor);
};
const booking = computed(() => order.value?.product.booking);
const bill = computed(() => order.value?.product.bill);
const back = computed(() => refundFor(fraction.value));

async function approveOnCard() {
  const url = order.value?.cardApproval?.url;
  if (!url) return;
  if ((await run(async () => { await app.device.open(url); return true; }))) await load();
}
/** What the agent leaves to the person, and why. */
const TURN: Record<NonNullable<Order["needsYou"]>, [string, string]> = {
  SIGN_IN: ["This store wants you to sign in", "Your agent never signs in as you, so it stopped before paying."],
  ONE_TIME_CODE: ["This one needs your code", "The code is for you alone. Your agent stopped there: it never reads or types one."],
  BANK: ["Your bank wants to check it's you", "Only you can answer your bank, so your agent stopped."],
};
const host = computed(() => app.catalog.value?.stores.find((s) => s.id === order.value?.product.store)?.hosts[0] ?? "");
const finish = () => run(() => visit(app, { store: order.value!.product.store, search: order.value!.product.name }));
async function deliver() {
  const o = await run(() => app.api.simulateDelivery(props.id));
  if (o) order.value = o;
}
async function doReturn() {
  const o = await run(() => app.api.returnOrder(props.id, fraction.value));
  if (!o) return;
  order.value = o;
  returning.value = false;
  app.toast("Return requested. Send it back through the store.");
}
async function keep() {
  const o = await run(() => app.api.keepOrder(props.id));
  if (o) order.value = o;
}
async function dispute() {
  const o = await run(() => app.api.disputeReturn(props.id, courier.value, tracking.value));
  if (!o) return;
  order.value = o;
  disputing.value = false;
  app.toast("Thanks. We're looking into it, and the money stays held.");
}
async function storeConfirms() {
  const o = await run(() => app.api.simulateReturn(props.id));
  if (!o) return;
  order.value = o;
  if (o.refund) app.toast(`${rupees(o.refund.buyerRefundMinor)} is on its way back to your card.`);
}
async function openProof() {
  showProof.value = true;
  evidence.value = null;
  evidence.value = (await run(() => app.api.evidence(props.id))) ?? null;
}
</script>

<template>
  <main class="om-page">
    <button class="om-back" type="button" @click="emit('back')"><ChevronLeft :size="20" />Back</button>
    <p v-if="error" class="om-error" role="alert">{{ error }}</p>
    <div v-if="!order" class="om-stack" aria-busy="true"><div class="om-skel h-110" /><div class="om-skel h-220" /></div>
    <template v-else>
      <header class="om-row mt-8 mb-18">
        <ProductArt :kind="order.product.kind" small />
        <div class="u-grow u-min0">
          <h1 class="om-h2">{{ order.product.name }}</h1>
          <div class="om-small om-muted om-row gap-6 mt-4"><StoreMark :store="order.product.store" class="xs" />{{ storeName(order.product.store) }} · {{ order.bank }} offer</div>
        </div>
        <span class="om-pill" :class="TONE[order.state]">{{ label(order) }}</span>
      </header>

      <section class="om-card">
        <ol class="om-steps">
          <li v-for="(s, i) in steps" :key="s" :class="{ done: i <= at || !ACTIVE.has(order.state), now: i === at + 1 && ACTIVE.has(order.state) }">
            <span class="bullet"><X v-if="s === 'FAILED'" :size="15" /><Check v-else-if="i <= at || !ACTIVE.has(order.state)" :size="15" /><Clock v-else :size="14" /></span>
            <span><b>{{ stepText(order, s) }}</b><br /><span class="om-small om-muted">{{ when(s) ? ago(when(s)!) : i === at + 1 ? "Next" : "" }}</span></span>
          </li>
        </ol>
        <div v-if="order.state === 'RETURNED'" class="om-row mt-14"><Undo2 :size="18" class="u-brand" /><b>{{ order.refund?.fractionBps === 10000 ? "Returned" : "Partly returned" }}</b></div>
      </section>

      <div v-if="order.state === 'CARD_APPROVAL' && order.cardApproval" class="om-card tint mt-12">
        <div class="om-row u-top"><CreditCard :size="20" class="u-brand" /><span class="om-small">Approve {{ exchange ? "the hold" : "this one purchase" }} of <b>{{ rupees(order.split.bMinor) }}</b> with your {{ exchange ? "" : `${order.bank} ` }}card's passkey. Your agent can't approve it for you. Open until {{ clock(order.cardApproval.expiresAtMs) }}.</span></div>
        <button class="om-btn small mt-12" type="button" :disabled="busy" @click="approveOnCard">Approve on your card</button>
      </div>
      <section v-if="order.browserCheckout && !order.needsYou" class="om-card mt-12 om-browser" aria-label="Your agent at the checkout">
        <div class="bar"><Lock :size="13" /><span class="u-grow u-ellipsis">{{ host }}</span><span class="om-pill" :class="order.state === 'BUYING' ? 'warn' : order.state === 'FAILED' ? '' : 'good'">{{ order.state === "BUYING" ? "Your agent is here" : order.state === "FAILED" ? "Stopped" : "Paid" }}</span></div>
        <div class="page">
          <div class="om-kv"><span>{{ booking || bill ? "For" : "Deliver to" }}</span><b>{{ bill ? `the ${bill.account} ending ${bill.ending}` : order.deliverTo.name + (booking ? `, ${peopleText(booking.people)}` : `, ${order.deliverTo.city}`) }}</b></div>
          <div v-if="order.product.coupon" class="om-kv"><span>Coupon</span><b>{{ order.product.coupon.code }}</b></div>
          <div class="om-kv"><span>Card</span><b>A number for this order only</b></div>
          <div class="om-kv"><span>Pays only if the total is</span><b>{{ rupees(order.split.bMinor) }}</b></div>
        </div>
        <p class="om-hint m-0">{{ storeName(order.product.store) }} has no connection for agents, so yours fills in the checkout page like a person would.</p>
      </section>
      <section v-if="order.needsYou" class="om-card tint mt-12" aria-label="Your turn">
        <div class="om-row u-top"><Hand :size="22" class="u-brand" /><span><b>{{ TURN[order.needsYou][0] }}</b><br /><span class="om-small">{{ TURN[order.needsYou][1] }}</span></span></div>
        <button class="om-btn mt-14" type="button" :disabled="busy" @click="finish"><ExternalLink :size="18" />Finish it at {{ storeName(order.product.store) }}</button>
        <p class="om-hint mt-8 mb-0">Nothing was charged. Your budget has the {{ rupees(order.split.bMinor) }} back.</p>
      </section>
      <section v-if="booking && order.state !== 'FAILED'" class="om-ticket mt-12" aria-label="Your booking">
        <div class="om-row between"><span class="om-eyebrow">{{ booking.from ? "Ticket" : booking.sort === "stay" ? "Room" : booking.sort === "dining" ? "Table" : booking.sort === "movie" ? "Seats" : "Ride" }}</span><span class="om-small">{{ storeName(order.product.store) }}</span></div>
        <div v-if="booking.from" class="om-row between mt-8"><span><b class="big">{{ booking.time }}</b><br />{{ booking.from }}</span><span class="om-small om-muted u-center">{{ takes(booking.minutes!) }}</span><span class="u-right"><b class="big">{{ arrives(booking) }}</b><br />{{ booking.to }}</span></div>
        <div v-else class="mt-8"><b class="big">{{ booking.time }}</b><br />{{ booking.place }}</div>
        <p class="om-small om-muted mt-8 mb-0">{{ booking.detail }}</p>
        <hr />
        <div class="om-grid3"><div class="om-stat"><span class="k">Day</span><b>{{ dayText(booking.date) }}</b></div><div class="om-stat"><span class="k">{{ booking.nights ? "Stay" : "For" }}</span><b>{{ booking.nights ? nightsText(booking.nights) : peopleText(booking.people) }}</b></div><div class="om-stat"><span class="k">Name</span><b>{{ order.deliverTo.name }}</b></div></div>
        <div class="om-kv mt-12"><span>Booking number</span><b :class="{ 'om-mono': order.storeOrderId }">{{ order.storeOrderId ?? "On its way" }}</b></div>
        <p v-if="booking.refund" class="om-hint mt-4 mb-0">{{ booking.refund }}.{{ exchange ? " A partner's booking can't be changed." : ` To change it, use ${storeName(order.product.store)}.` }}</p>
      </section>
      <section v-if="bill && order.storeOrderId" class="om-ticket mt-12" aria-label="Your receipt">
        <div class="om-row between"><span class="om-eyebrow">Receipt</span><span class="om-small">{{ storeName(order.product.store) }}</span></div>
        <div class="mt-8"><b class="big">{{ rupees(order.split.listMinor) }}</b><br />paid to the biller</div><hr />
        <div class="om-kv"><span>{{ bill.account[0].toUpperCase() + bill.account.slice(1) }}</span><b>ending {{ bill.ending }}</b></div>
        <div class="om-kv"><span>Payment number</span><b class="om-mono">{{ order.storeOrderId }}</b></div>
      </section>
      <div v-if="order.storeOrderId && !booking && !bill" class="om-card mt-12">
        <div class="om-kv"><span>Store order</span><span class="om-mono">{{ order.storeOrderId }}</span></div>
      </div>
      <div v-if="exchange && order.state === 'PLACED' && app.profile.value?.devCluster" class="om-card tint dashed mt-12">
        <div class="om-row u-top"><Truck :size="20" class="u-brand" /><span class="om-small">{{ app.api.demo ? booking ? "Demo: no seat, room or table was really booked. Skip ahead to the day itself." : bill ? "Demo: no bill was really paid. Skip ahead to the biller's answer." : "Demo: no courier is on the way. Skip ahead to see delivery and returns." : "Test system: the store and the courier are simulated." }}</span></div>
        <button class="om-btn small alt mt-12" type="button" :disabled="busy" @click="deliver">{{ booking ? "Skip to the day" : bill ? "Skip to the receipt" : "Skip to delivery" }}</button>
      </div>
      <template v-if="exchange && order.state === 'DELIVERED' && order.returning">
        <div class="om-card mt-12">
          <div class="om-row u-top"><Undo2 :size="20" class="u-brand" /><span v-if="order.returning.disputedAtMs" class="om-small"><b>We're looking into it.</b> You told us you sent it back. Your money stays held until {{ storeName(order.product.store) }} confirms or we decide; we'll tell you either way.</span><span v-else class="om-small"><b>Waiting for the store.</b> Send it back through {{ storeName(order.product.store) }}. Once the store confirms, {{ rupees(refundFor(order.returning.fractionBps)) }} goes back to your card. If it hasn't confirmed by <b>{{ until(order.returning.confirmByMs) }}</b>, the return closes and the partner is paid.</span></div>
          <button v-if="!order.returning.disputedAtMs" class="om-btn small alt mt-12" type="button" @click="disputing = true">I sent it, but the store won't confirm</button>
          <button class="om-btn small alt mt-12" type="button" :disabled="busy" @click="keep">Keep it instead</button>
        </div>
        <div v-if="app.profile.value?.devCluster" class="om-card tint dashed mt-12">
          <div class="om-row u-top"><Truck :size="20" class="u-brand" /><span class="om-small">{{ app.api.demo ? "Demo: no store is waiting for a parcel. Skip ahead to see the refund." : "Test system: the store is simulated." }}</span></div>
          <button class="om-btn small alt mt-12" type="button" :disabled="busy" @click="storeConfirms">Skip to the store's confirmation</button>
        </div>
      </template>
      <div v-else-if="exchange && order.state === 'DELIVERED'" class="om-card mt-12">
        <div class="om-row u-top"><Clock :size="20" class="u-brand" /><span class="om-small">{{ booking || bill ? "Something wrong? Tell us by" : "Return window open until" }} <b>{{ until(order.yieldReleaseAtMs!) }}</b>. Then the partner is paid.</span></div>
        <button class="om-btn small alt mt-12" type="button" @click="returning = true"><Undo2 :size="16" />{{ booking || bill ? "Ask for my money back" : "Return it" }}</button>
      </div>

      <section class="om-section">
        <h2 class="om-h3 mb-12">Money</h2>
        <div class="om-card">
          <PriceLines :due-minor="order.split.listMinor" :product="order.product" :bank="order.bank" :discount-minor="order.split.discountMinor" />
          <template v-if="order.route === 'exchange'">
            <div class="om-kv"><span>Buying partner earns</span><span>+{{ rupees(order.split.yieldMinor) }}</span></div>
            <div class="om-kv"><span>OfferMate fee</span><span>+{{ rupees(order.split.feeMinor) }}</span></div>
          </template>
          <div class="om-kv total"><span>{{ order.state === "FAILED" ? "You would have paid" : "You pay" }}</span><span>{{ rupees(order.split.bMinor) }}</span></div>
          <div v-if="order.state !== 'FAILED'" class="om-kv"><span>You save</span><span class="good">{{ rupees(savesOn(order.split, order.product)) }}</span></div>
          <template v-if="order.hold">
            <hr class="om-divider" />
            <div class="om-kv"><span>Held on your card</span><span>{{ rupees(order.hold.heldMinor) }}</span></div>
            <div class="om-kv"><span>Paid to the partner</span><span>{{ rupees(order.hold.releasedMinor) }}</span></div>
            <div v-if="order.hold.refundedMinor" class="om-kv"><span>Refunded</span><span class="good">{{ rupees(order.hold.refundedMinor) }}</span></div>
          </template>
          <template v-if="order.refund">
            <hr class="om-divider" />
            <div class="om-kv"><span>Store refund (to the partner's card)</span><span>{{ rupees(order.refund.merchantRefundMinor) }}</span></div>
            <div class="om-kv"><span>Partner's earning given back</span><span>{{ rupees(order.refund.yieldVoidedMinor) }}</span></div>
            <div class="om-kv"><span>Fee reversed</span><span>{{ rupees(order.refund.feeReversedMinor) }}</span></div>
            <div class="om-kv total"><span>Back to you</span><span class="good">{{ rupees(order.refund.buyerRefundMinor) }}</span></div>
          </template>
        </div>
      </section>

      <section class="om-section">
        <h2 class="om-h3 mb-12">{{ order.state === "FAILED" ? "Who tried" : "Who bought it" }}</h2>
        <div class="om-card">
          <div v-if="!exchange" class="om-small">Your agents, with your own {{ bankCard(order.bank) }}.{{ order.state === "FAILED" ? " Nothing was bought." : booking || bill ? "" : " The store delivers it." }}</div>
          <template v-else>
            <div v-for="a in order.attempts" :key="a.nodeRef" class="om-row between pb-8">
              <span><b>Partner #{{ a.nodeRef }}</b><br /><span class="om-small om-muted">{{ a.responseCode === "00" ? (order.boughtBy === a.nodeRef ? "Bought it with its own card" : "Buying") : `Card declined (${a.responseCode})` }}</span></span>
              <span v-if="a.responseCode !== '00' && order.slashedMinor" class="om-pill bad">Lost {{ rupees(order.slashedMinor) }}</span>
              <span v-else-if="order.boughtBy === a.nodeRef" class="om-pill good">Bought</span>
            </div>
            <p v-if="order.compensationMinor" class="om-hint m-0">None of them bought it, so {{ rupees(order.compensationMinor) }} from their deposits goes to you.</p>
            <p v-else-if="declined.length" class="om-hint m-0">A declined partner loses part of its deposit to the partner who buys it instead. You lose nothing.</p>
          </template>
          <hr class="om-divider" />
          <div class="om-small"><template v-if="booking"><b>Booked for</b> {{ order.deliverTo.name }}</template><template v-else-if="bill"><b>For the {{ bill.account }}</b> ending {{ bill.ending }}</template><template v-else><b>Deliver to</b> {{ order.deliverTo.name }}, {{ order.deliverTo.city }} {{ order.deliverTo.pincode }}</template></div>
        </div>
        <button v-if="exchange" class="om-btn alt mt-12" type="button" @click="openProof"><FileCheck2 :size="18" />Proof of purchase</button>
      </section>

      <section class="om-section">
        <h2 class="om-h3 mb-12">What happened</h2>
        <div class="om-card pt-4 pb-4">
          <div class="om-list">
            <div v-for="(e, i) in notes" :key="i" class="om-li"><span class="grow"><span class="om-small">{{ e.note }}</span><br /><span class="sub">{{ ago(e.atMs) }}</span></span></div>
          </div>
        </div>
      </section>

      <Sheet v-if="returning" label="Return it" @close="returning = false">
        <h2 class="om-h2 mb-6">Return it</h2>
        <p class="om-hint mb-16">Send it back through the store; your card is refunded once the store confirms it has it back.</p>
        <div class="om-seg" role="tablist" aria-label="How much">
          <button v-for="[bps, label] in FRACTIONS" :key="bps" type="button" role="tab" :aria-selected="fraction === bps" @click="fraction = bps">{{ label }}</button>
        </div>
        <div class="om-kv total"><span>Back to your card</span><span class="good">{{ rupees(back) }}</span></div>
        <p v-if="error" class="om-error mt-12" role="alert">{{ error }}</p>
        <button class="om-btn mt-16" type="button" :disabled="busy" @click="doReturn">Ask to return {{ fraction === 10000 ? "it" : "part of it" }}</button>
      </Sheet>

      <Sheet v-if="disputing" label="Sent it back?" @close="disputing = false">
        <h2 class="om-h2 mb-6">How did you send it back?</h2>
        <p class="om-hint mb-16">It's on the courier's receipt. We check it with the store, and the partner isn't paid until this is settled.</p>
        <div class="om-field"><label for="om-courier">Courier</label><input id="om-courier" v-model="courier" class="om-input" maxlength="40" placeholder="Blue Dart" autocomplete="off" /></div>
        <div class="om-field"><label for="om-tracking">Tracking number</label><input id="om-tracking" v-model="tracking" class="om-input" maxlength="40" autocomplete="off" /></div>
        <p v-if="error" class="om-error mt-12" role="alert">{{ error }}</p>
        <button class="om-btn mt-16" type="button" :disabled="busy" @click="dispute">Send</button>
      </Sheet>

      <Sheet v-if="showProof" label="Proof of purchase" @close="showProof = false">
        <h2 class="om-h2 mb-6">Proof of purchase</h2>
        <p class="om-hint mb-14">Every step of this order is recorded, and nobody can change it later{{ evidence?.sealed ? ". The record is sealed" : "" }}.</p>
        <div v-if="!evidence" class="om-skel h-220" />
        <template v-else>
          <div class="om-grid2 mb-14">
            <span v-for="[k, label] in CHECKS" :key="k" class="om-check" :class="evidence.verdict[k] ? 'ok' : 'no'">
              <CircleCheck v-if="evidence.verdict[k]" :size="16" /><CircleMinus v-else :size="16" />{{ label }}
            </span>
          </div>
          <ol class="om-chain">
            <li v-for="a in evidence.artifacts" :key="a.seq">
              <span class="seq">{{ a.seq }}</span>
              <span class="u-min0"><b>{{ PROOF[a.type] ?? a.type }}</b><br /><span class="om-mono om-muted">{{ a.hash.slice(0, 16) }}…</span></span>
              <span class="om-small om-muted u-right">{{ a.signal }}</span>
            </li>
          </ol>
          <p class="om-small om-muted mt-12 om-mono">{{ evidence.chain }}</p>
          <p v-for="n in evidence.verdict.notes" :key="n" class="om-hint">{{ n }}</p>
        </template>
      </Sheet>
    </template>
  </main>
</template>
