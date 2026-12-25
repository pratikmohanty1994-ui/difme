<script setup lang="ts">
// Orders: active and past, refreshed while the screen is open so each step (hold, buying, ordered, delivered) shows up.
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { ChevronRight, Package } from "@lucide/vue";
import { ago, useAction, useApp } from "../context";
import { bankCard, parseRupees, rupees, savesOn } from "../money";
import Sheet from "../ui/Sheet.vue";
import { ACTIVE, type Cashback, type Order, type Referral } from "../model";
import { label, TONE, progress } from "../status";
import StoreMark from "../ui/StoreMark.vue";
import ProductArt from "../ui/ProductArt.vue";

const app = useApp();
const { error, run } = useAction();
const paying = useAction();
const orders = ref<Order[] | null>(null);
const visits = ref<Referral[]>([]);
const cashback = ref<Cashback | null>(null);
const view = ref<"active" | "past">("active");
let timer: ReturnType<typeof setInterval> | undefined;

async function load() {
  const o = await run(() => app.api.orders());
  if (o) orders.value = o;
  visits.value = await app.api.referrals().catch(() => visits.value);
  cashback.value = await app.api.cashback().catch(() => cashback.value);
}
onMounted(() => {
  void load();
  timer = setInterval(load, 4000);
});
onBeforeUnmount(() => clearInterval(timer));

const sending = ref(false);
const upi = ref(app.api.demo?.me?.upi ?? "");
const amount = ref("");
const minor = computed(() => parseRupees(amount.value));
const fits = computed(() => !!cashback.value && minor.value !== null && minor.value >= cashback.value.minWithdrawMinor && minor.value <= cashback.value.balanceMinor);
const SENT = { PAYING: "On its way", PAID: "Sent", REFUSED: "Not sent: back in your balance" } as const;
function startSending() {
  paying.error.value = "";
  amount.value = (cashback.value!.balanceMinor / 100).toLocaleString("en-IN");
  sending.value = true;
}
async function send() {
  const c = await paying.run(() => app.api.withdraw(upi.value.trim(), minor.value!));
  if (!c) return;
  cashback.value = c;
  sending.value = false;
  if (c.withdrawals[0]) app.toast(`${SENT[c.withdrawals[0].state]}.`);
}

const VISIT = { OPENED: "Opened", PENDING: "Order reported", CONFIRMED: "Order confirmed", REJECTED: "Cancelled or returned" } as const;
/** How the store comes to know the order was ours: our link, its report, its confirmation. */
const TRACK = ["Opened with our link", "Store saw your order", "Confirmed after returns"] as const;
const ENTRY = { EARNED: "Added", ADJUSTED: "Changed by the store", REVERSED: "Taken back: returned" } as const;
const shown = computed(() => (orders.value ?? []).filter((o) => ACTIVE.has(o.state) === (view.value === "active")));
const saved = computed(() => (orders.value ?? []).filter((o) => o.state === "SETTLED").reduce((s, o) => s + savesOn(o.split, o.product), 0));
</script>

<template>
  <main class="om-page">
    <header class="om-top"><h1 class="om-h1 u-f26 m-0">Orders</h1>
      <span v-if="saved" class="om-pill good">Saved {{ rupees(saved) }}</span>
    </header>
    <div class="om-seg" role="tablist" aria-label="Orders">
      <button type="button" role="tab" :aria-selected="view === 'active'" @click="view = 'active'">Active</button>
      <button type="button" role="tab" :aria-selected="view === 'past'" @click="view = 'past'">Past</button>
    </div>
    <p v-if="error" class="om-error" role="alert">{{ error }}</p>

    <div v-if="!orders" class="om-stack" aria-busy="true"><div class="om-skel h-110" /><div class="om-skel h-110" /></div>
    <div v-else-if="shown.length" class="om-stack">
      <button v-for="o in shown" :key="o.id" type="button" class="om-card tap" @click="app.openOrder(o.id)">
        <div class="om-row">
          <ProductArt :kind="o.product.kind" small />
          <div class="u-grow u-min0">
            <div class="om-h3 u-ellipsis">{{ o.product.name }}</div>
            <div class="om-small om-muted om-row gap-6"><StoreMark :store="o.product.store" class="xs" />{{ rupees(o.split.bMinor) }} · {{ ago(o.events[o.events.length - 1].atMs) }}</div>
          </div>
          <ChevronRight :size="18" class="om-muted" />
        </div>
        <div class="om-row between mt-14">
          <span class="om-pill" :class="TONE[o.state]">{{ label(o) }}</span>
          <span class="om-small om-muted">{{ o.route === "exchange" ? `Partner #${o.boughtBy ?? o.attempts[0]?.nodeRef}` : `Your ${bankCard(o.bank)}` }} · save {{ rupees(savesOn(o.split, o.product)) }}</span>
        </div>
        <div v-if="ACTIVE.has(o.state)" class="om-progress mt-12"><span :style="{ width: `${progress(o) * 100}%` }" /></div>
      </button>
    </div>
    <div v-else class="om-empty">
      <span class="ring"><Package :size="28" /></span>
      <b class="u-ink">{{ view === "active" ? "No active orders" : "Nothing here yet" }}</b>
      <span>{{ view === "active" ? "Ask your agents for something. The order shows up here." : "Completed and returned orders show up here." }}</span>
      <button v-if="view === 'active'" class="om-btn small mt-8" type="button" @click="app.go('agent')">Ask your agents</button>
    </div>
    <section v-if="visits.length" class="mt-14" aria-label="Bought at the store yourself">
      <h2 class="om-h3 mb-12">Bought at the store yourself</h2>
      <div class="om-card flat om-list">
        <div v-for="(v, i) in visits" :key="i" class="om-small">
          <div class="om-row between gap-8"><span class="om-row gap-6 u-min0"><StoreMark :store="v.store" class="xs" /><b class="u-ellipsis">{{ v.item }}</b></span><span class="om-muted u-none">{{ ago(v.atMs) }}</span></div>
          <p v-if="v.state === 'REJECTED'" class="om-hint mb-0">Cancelled or returned, so there's no cashback.</p>
          <ol v-else class="om-track" :aria-label="VISIT[v.state]"><li v-for="(t, n) in TRACK" :key="t" :class="{ on: n <= Object.keys(VISIT).indexOf(v.state) }">{{ t }}</li></ol>
        </div>
      </div>
      <p class="om-hint">Our link carries a random number, never your name. The store sends it back with your order: that is how it knows we sent you. Delivery and refunds are with the store.</p>
    </section>
    <section v-if="cashback?.entries.length" class="mt-14" aria-label="Cashback">
      <div class="om-row between mb-12"><h2 class="om-h3 m-0">Cashback</h2><span class="om-pill good">{{ rupees(cashback.balanceMinor) }}</span></div>
      <div class="om-card flat om-list">
        <div v-for="(e, i) in cashback.entries" :key="i" class="om-row between gap-8 om-small">
          <span class="om-row gap-6 u-min0"><StoreMark :store="e.store" class="xs" /><span class="u-ellipsis">{{ e.item }}</span></span>
          <span class="om-muted u-none">{{ ENTRY[e.kind] }} · {{ e.amountMinor < 0 ? "−" : "+" }}{{ rupees(Math.abs(e.amountMinor)) }}</span>
        </div>
      </div>
      <p class="om-hint">Your share of what stores pay us, added once a store confirms your order and taken back if you return it. If you return it after withdrawing, later cashback makes up for it.</p>
      <button v-if="cashback.canWithdraw" class="om-btn alt" type="button" @click="startSending">Withdraw</button>
      <div v-if="cashback.withdrawals.length" class="om-card flat om-list mt-12" aria-label="Withdrawals">
        <div v-for="w in cashback.withdrawals" :key="w.id" class="om-row between gap-8 om-small">
          <span class="u-ellipsis">{{ rupees(w.amountMinor) }} to {{ w.to }}</span><span class="om-muted u-none">{{ SENT[w.state] }}</span>
        </div>
      </div>
      <p v-if="cashback.simulated && (cashback.canWithdraw || cashback.withdrawals.length)" class="om-hint">Simulated: no real money moves.</p>
    </section>

    <Sheet v-if="sending && cashback" label="Withdraw cashback" @close="sending = false">
      <h2 class="om-h2 mb-6">Withdraw cashback</h2>
      <p class="om-hint mb-16">It goes to your own UPI ID, which is kept locked. Simulated: no real money moves.</p>
      <div class="om-field"><label for="om-upi">Your UPI ID</label><input id="om-upi" v-model="upi" class="om-input" inputmode="email" autocomplete="off" autocapitalize="none" spellcheck="false" maxlength="100" placeholder="name@bank" /></div>
      <div class="om-field"><label for="om-cashback-amount">Amount (₹)</label><input id="om-cashback-amount" v-model="amount" class="om-input" inputmode="decimal" autocomplete="off" /></div>
      <p v-if="!fits" class="om-hint">Choose from {{ rupees(cashback.minWithdrawMinor) }} to {{ rupees(cashback.balanceMinor) }}.</p>
      <p v-if="paying.error.value" class="om-error" role="alert">{{ paying.error.value }}</p>
      <button class="om-btn mt-8" type="button" :disabled="paying.busy.value || !fits || !upi.trim()" @click="send">Send to my UPI ID</button>
    </Sheet>
  </main>
</template>
