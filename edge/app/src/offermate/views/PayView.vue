<script setup lang="ts">
// Recharges and bills: pick what, give the number, and the agents show where it costs least with every card offer counted.
import { computed, onMounted, ref, watch } from "vue";
import { ChevronLeft, ChevronRight, Landmark, Sparkles } from "@lucide/vue";
import { landed } from "../best";
import { accountProblem, amountProblem, BILL_SORTS, isRecharge, plans, type Plan } from "../bills";
import { visit } from "../buying";
import { useAction, useApp } from "../context";
import type { BillSort, CardRef } from "../model";
import { discount, parseRupees, rupees } from "../money";
import { storeName } from "../stores";
import ProductArt from "../ui/ProductArt.vue";
import Sheet from "../ui/Sheet.vue";
import StoreMark from "../ui/StoreMark.vue";
import Ways from "../ui/Ways.vue";

const props = defineProps<{ sort: BillSort }>();
const emit = defineEmits<{ back: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const cards = ref<CardRef[]>([]);
onMounted(async () => {
  cards.value = await app.api.cards().catch(() => []);
  home.value = (await app.api.addresses().catch(() => []))[0]?.phone ?? "";
  account.value ||= usual(sort.value);
});
const banks = computed(() => cards.value.map((c) => c.bank));
const sort = ref(props.sort);
/** The number and amount to start from: the phone's own for a recharge, the demo's person for the rest. */
const home = ref("");
const usual = (k: BillSort) => app.api.demo?.me?.accounts[k] ?? (k === "mobile" ? home.value : "");
const usualBill = () => (app.api.demo?.me ? (app.api.demo.me.billMinor / 100).toLocaleString("en-IN") : "");
const account = ref(usual(props.sort));
const amount = ref(usualBill());
const amountMinor = computed(() => parseRupees(amount.value) ?? undefined);
const all = computed<Plan[]>(() => (app.catalog.value ? plans(app.catalog.value, banks.value, sort.value, amountMinor.value) : []));
const terms = computed(() => all.value[0]?.ways[0].product.bill);
const open = ref<string | null>(null);
const shown = computed(() => all.value.find((p) => p.key === open.value));
const picked = ref("");
const way = computed(() => shown.value?.ways.find((w) => w.product.id === picked.value) ?? shown.value?.ways[0]);
watch(sort, (k) => { account.value = usual(k); amount.value = usualBill(); error.value = ""; });
const wrong = computed(() => (terms.value ? accountProblem(terms.value, account.value) ?? amountProblem(terms.value, terms.value.open ? amountMinor.value : undefined) : null));
const name = (p: Plan) => p.ways[0].product.name;
const site = computed(() => app.catalog.value?.stores.find((s) => s.id === way.value?.product.store));
const helps = computed(() => way.value && (app.catalog.value?.offers ?? []).filter((o) => o.store === way.value!.product.store && !banks.value.includes(o.bank) && discount(o, way.value!.product.listMinor) > 0)
  .sort((x, y) => discount(y, way.value!.product.listMinor) - discount(x, way.value!.product.listMinor))[0]);
const tried = ref(false);

function show(p: Plan) {
  tried.value = true;
  if (wrong.value) return;
  picked.value = "";
  open.value = p.key;
}
function pay() {
  const w = way.value!;
  open.value = null;
  app.ask({ productId: w.product.id, account: account.value.trim(), ...(w.product.bill!.open && { amountMinor: amountMinor.value! }) });
}
</script>

<template>
  <main class="om-page">
    <button class="om-back" type="button" @click="emit('back')"><ChevronLeft :size="20" />Back</button>
    <header class="mt-8 mb-12"><h1 class="om-h1 u-f26 m-0">Recharges and bills</h1></header>
    <div class="om-scroll-x inset" role="group" aria-label="What to pay"><button v-for="s in BILL_SORTS" :key="s.id" type="button" class="om-chip" :aria-pressed="sort === s.id" @click="sort = s.id">{{ s.name }}</button></div>

    <section v-if="terms" class="om-card mt-4" aria-label="Your account">
      <div class="om-field" :class="{ 'mb-0': !terms.open }"><label for="om-pay-account">{{ terms.account[0].toUpperCase() + terms.account.slice(1) }}</label>
        <input id="om-pay-account" v-model="account" class="om-input" :inputmode="terms.digits ? 'numeric' : 'text'" autocomplete="off" :maxlength="terms.max" /></div>
      <div v-if="terms.open" class="om-field mb-0"><label for="om-pay-amount">Amount on the bill (₹)</label><input id="om-pay-amount" v-model="amount" class="om-input" inputmode="decimal" autocomplete="off" maxlength="9" /></div>
      <p v-if="wrong && tried" class="om-error mt-8 mb-0" role="alert">{{ wrong }}</p>
    </section>

    <h2 class="om-h3 mt-16 mb-12">{{ isRecharge(sort) ? "Plans" : "Billers" }}</h2>
    <div class="om-stack">
      <button v-for="p in all" :key="p.key" type="button" class="om-card tap om-trip" @click="show(p)">
        <span class="om-row gap-12"><ProductArt kind="bill" small /><span class="u-grow u-min0"><b>{{ name(p) }}</b><br /><span class="om-small om-muted">{{ p.ways[0].product.bill!.detail }}</span></span>
          <span v-if="p.ways[0].product.listMinor" class="u-right"><s v-if="p.ways[0].saveMinor" class="om-small om-muted om-num">{{ rupees(p.ways[0].product.listMinor) }}</s><br v-if="p.ways[0].saveMinor" /><b class="u-f18 om-num">{{ rupees(landed(p.ways[0])) }}</b></span><ChevronRight v-else :size="18" class="om-muted" /></span>
      </button>
    </div>
    <button v-if="!isRecharge(sort)" type="button" class="om-strip mt-16" @click="app.openBills()"><Landmark :size="20" /><span class="u-grow"><b>Pay it by itself every month</b><br /><span class="om-small om-muted">From your bank account, inside a limit you set there</span></span><ChevronRight :size="18" /></button>
    <p v-if="app.catalog.value?.sample" class="om-hint"><span class="om-pill">Example</span> Made-up plans and billers. Nothing is really paid.</p>

    <Sheet v-if="shown && way" :label="name(shown)" @close="open = null">
      <h2 class="om-h2">{{ name(shown) }}</h2>
      <p class="om-small om-muted mt-4 mb-12">{{ way.product.bill!.detail }} · ending {{ account.trim().slice(-4) }}</p>
      <div class="om-stack" role="radiogroup" aria-label="Site">
        <button v-for="w in shown.ways" :key="w.product.id" type="button" class="om-option" role="radio" :aria-checked="w === way" @click="picked = w.product.id">
          <StoreMark :store="w.product.store" /><span class="u-grow u-min0"><b>{{ storeName(w.product.store) }}</b><br /><span class="om-small om-muted">{{ w.offer ? `${w.offer.bank} offer` : "No offer counted" }}{{ w.coupon ? `, code ${w.coupon.code}` : "" }}</span></span><b class="om-num">{{ rupees(landed(w)) }}</b></button>
      </div>
      <div class="om-card mt-16">
        <div class="om-kv"><span>{{ way.product.bill!.open ? "Bill" : "Plan" }}</span><span>{{ rupees(way.product.listMinor) }}</span></div>
        <div v-if="way.saveMinor" class="om-kv"><span>Offers take off</span><span class="good">−{{ rupees(way.saveMinor) }}</span></div>
        <div class="om-kv total"><span>{{ way.how === "partner" ? "You pay at most" : "You pay" }}</span><span>{{ rupees(landed(way)) }}</span></div>
      </div>
      <Ways :cards="cards" :list-minor="way.product.listMinor" :helps="helps" fixed />
      <button v-if="site?.agentPays || site?.ucp" type="button" class="om-btn mt-16" @click="pay"><Sparkles :size="18" />Pay it for me</button>
      <button type="button" class="om-btn ghost mt-4" :disabled="busy" @click="run(() => visit(app, { product: way!.product }))">Pay it myself at {{ storeName(way.product.store) }}</button>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
    </Sheet>
  </main>
</template>
