<script setup lang="ts">
// One request as a chat: the shopper's words, the agents' answer, the price with the ways to pay it, what each agent
// is doing, then what happens next: a pick (with a countdown inside a budget), bids, an approval, or why it stopped.
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { AlertTriangle, BellRing, CheckCircle2, ChevronDown, Clock, CreditCard, Lock, Plus, ShieldCheck, Sparkles, Users } from "@lucide/vue";
import { AGENTS, agentOf, progressOf } from "../agents";
import { bestWay, landed } from "../best";
import { elsewhere, listing } from "../bookings";
import { visit } from "../buying";
import { ago, useAction, useApp } from "../context";
import { day } from "../dates";
import type { CardRef, Route, Run } from "../model";
import { bankCard, due, rupees, savesOn } from "../money";
import { storeName } from "../stores";
import PriceLines from "../ui/PriceLines.vue";
import ProductArt from "../ui/ProductArt.vue";

const props = defineProps<{ run: Run; busy: boolean; cards: CardRef[]; paused?: boolean }>();
const emit = defineEmits<{
  choose: [routeId: string]; stop: []; approve: []; retry: []; allowance: []; track: [orderId: string];
  "add-card": [bank: string]; compare: [sort: "price" | "rating"]; watch: [bestMinor: number];
}>();
const app = useApp();
const { run: go } = useAction();
/** The shopper books it at the site themselves. */
function bookThere() {
  const me = app.catalog.value && listing(app.catalog.value, props.run.product!);
  if (me) void go(() => visit(app, { product: me }));
}

const now = ref(Date.now());
let tick: ReturnType<typeof setInterval> | undefined;
onMounted(() => { tick = setInterval(() => (now.value = Date.now()), 500); });
onBeforeUnmount(() => clearInterval(tick));

const chosen = computed<Route | undefined>(() => props.run.routes.find((r) => r.id === props.run.chosen));
const award = computed(() => props.run.deal?.award ?? null);
const progress = computed(() => progressOf(props.run));
const seconds = computed(() => (props.run.state === "CHOOSE" && props.run.goesAtMs ? Math.max(0, Math.ceil((props.run.goesAtMs - now.value) / 1000)) : null));
const own = computed(() => props.run.routes.filter((r) => r.kind === "own-card"));
const partner = computed(() => props.run.routes.find((r) => r.kind === "exchange"));
/** The partner route's offer, for a shopper who holds such a card and hasn't added it. */
const toAdd = computed(() => {
  const p = partner.value;
  return p && !props.cards.some((c) => c.bank === p.offer.bank) && due(props.run.product!) - p.discountMinor < Math.min(Infinity, ...own.value.map((r) => r.payAtMostMinor)) ? { bank: p.offer.bank, payMinor: due(props.run.product!) - p.discountMinor, saveMinor: p.discountMinor } : null;
});
/** The one the agents recommend first. */
const ranked = computed(() => [...own.value, ...(partner.value ? [partner.value] : [])].sort((x, y) => Number(y.id === props.run.recommended) - Number(x.id === props.run.recommended)));
const act = (rt: Route) => (rt.kind === "own-card" ? `${props.run.product!.booking ? "Book" : props.run.product!.bill ? "Pay" : "Buy"} with it` : "Get offers");
const bestMinor = computed(() => Math.min(...props.run.routes.map((r) => r.payAtMostMinor)));
const storeMinor = computed(() => due(props.run.product!) + (props.run.product!.coupon?.offMinor ?? 0));
const shown = computed(() => chosen.value ?? props.run.routes.find((r) => r.id === props.run.recommended));
const nowMinor = computed(() => award.value?.split.bMinor ?? chosen.value?.payAtMostMinor ?? (props.run.routes.length ? bestMinor.value : quoteMinor.value ?? due(props.run.product!)));
const pickedName = computed(() => {
  const r = props.run.routes.find((x) => x.id === props.run.recommended);
  return r?.kind === "own-card" ? `your ${bankCard(r.card?.bank)}` : `a buying partner's ${bankCard(r?.offer.bank)}`;
});

/** The same product at the other stores, everything counted: why the agents went with this one. */
const why = computed(() => {
  const c = app.catalog.value, p = props.run.product, banks = props.cards.map((x) => x.bank);
  const me = c && p && listing(c, p);
  if (!c || !me) return "";
  const rest = me.model ? elsewhere(c, me, p!.booking).map((x) => bestWay(x, c, banks)).sort((x, y) => landed(x) - landed(y)) : [];
  const rated = me.rating ? `Rated ${me.rating} by ${me.ratings!.toLocaleString("en-IN")} people. ` : "";
  const mine = landed(bestWay(me, c, banks));
  return rated + (rest[0] && landed(rest[0]) >= mine ? `Cheapest of ${rest.length + 1} stores: ${storeName(rest[0].product.store)} comes to ${rupees(landed(rest[0]))}.` : "");
});

/** Before the agents may buy: the best price anyway, so the shopper sees what a budget would get them. */
const quoteMinor = computed(() => {
  const c = app.catalog.value, p = props.run.product;
  return c && p && !props.run.routes.length ? landed(bestWay({ ...p, listMinor: p.listMinor + (p.coupon?.offMinor ?? 0), id: "", category: listing(c, p)?.category ?? "Other" }, c, props.cards.map((x) => x.bank))) : null;
});

const said = computed(() => {
  const r = props.run, p = r.product, name = p?.name ?? "it";
  switch (r.state) {
    case "THINKING": return "Looking…";
    case "CHOOSE": return `Found ${name} on ${storeName(p!.store)}. The best price today is ${rupees(bestMinor.value)}, with every offer that surely applies counted. ${seconds.value === null ? "How would you like to buy it?" : "It fits your budget, so I'll go ahead unless you pick another way."}`;
    case "AUCTION": return `Buying partners with the right card are making offers for ${name}.`;
    case "APPROVE": return `The best deal for ${name} is ready. It needs your yes.`;
    case "WAITING": return `I'm watching ${name} for you.`;
    case "DONE": return `Done. We're ${p?.booking ? "booking" : p?.bill ? "paying" : "buying"} ${name}. You can follow the order.`;
    case "NEEDS_ALLOWANCE": return p ? quoteMinor.value! < due(p) ? `Found ${name} on ${storeName(p.store)}. Your agents can get it for ${rupees(quoteMinor.value!)} at most.` : `Found ${name} on ${storeName(p.store)} at ${rupees(p.listMinor)}.` : "Almost there.";
    default: return r.note ?? "I couldn't do that one.";
  }
});
</script>

<template>
  <article class="om-thread" :aria-label="`Request: ${run.ask}`">
    <p class="om-bubble m-0">{{ run.ask }}</p>
    <div class="om-reply"><span class="who">AI</span><p class="m-0">{{ said }}</p></div>

    <section v-if="run.product" class="om-card" aria-label="Price check">
      <div class="om-row">
        <ProductArt :kind="run.product.kind" small />
        <div class="u-grow u-min0">
          <div class="om-eyebrow">Price check · {{ storeName(run.product.store) }}</div>
          <div class="om-row gap-8 u-wrap"><s v-if="nowMinor < storeMinor" class="om-num om-muted">{{ rupees(storeMinor) }}</s><b class="om-price">{{ rupees(nowMinor) }}</b></div>
          <div class="om-small om-muted u-ellipsis">{{ run.product.name }}</div>
        </div>
      </div>
      <div v-if="shown && !award" class="mt-8">
        <div v-if="run.product.coupon" class="om-kv om-small"><span>Coupon {{ run.product.coupon.code }}</span><span class="good">−{{ rupees(run.product.coupon.offMinor) }}</span></div>
        <div class="om-kv om-small"><span>{{ shown.offer.bank }} offer<template v-if="shown.offer.code">, code {{ shown.offer.code }}</template></span><span class="good">−{{ rupees(due(run.product) - shown.payAtMostMinor) }}</span></div>
        <div v-if="run.product.deliveryMinor !== undefined" class="om-kv om-small"><span>Delivery</span><span>{{ run.product.deliveryMinor ? `+${rupees(run.product.deliveryMinor)}` : "Free" }}</span></div>
      </div>
      <p v-if="why" class="om-why"><Sparkles :size="15" />{{ why }}</p>

      <template v-if="run.state === 'CHOOSE'">
        <div v-if="seconds !== null" class="om-count" role="status">
          <span><b>{{ run.product.booking ? "Booking" : run.product.bill ? "Paying" : "Buying" }} with {{ pickedName }} in {{ seconds }}s</b><br /><span class="om-small">Inside your budget</span></span>
          <button type="button" class="om-btn small alt" :disabled="busy" @click="emit('stop')">Stop</button>
        </div>
        <div class="om-ways">
          <div v-for="rt in ranked" :key="rt.id" class="om-way" :class="{ best: rt.id === run.recommended }">
            <span class="ic"><CreditCard v-if="rt.kind === 'own-card'" :size="19" /><Users v-else :size="19" /></span>
            <span class="u-min0"><b>{{ rt.kind === "own-card" ? "Use my card" : "Buying partner's card" }}</b>
              <span v-if="rt.kind === 'own-card'" class="t">{{ rt.card?.bank }} •• {{ rt.card?.last4 }}, saves {{ rupees(rt.discountMinor) }}</span>
              <span v-else class="t">{{ rt.offer.bank }}, you pay at most this</span></span>
            <span class="side"><b class="p om-num">{{ rupees(rt.payAtMostMinor) }}</b><button v-if="rt.id !== run.recommended" type="button" class="om-btn small alt" :disabled="busy" @click="emit('choose', rt.id)">{{ act(rt) }}</button></span>
            <button v-if="rt.id === run.recommended" type="button" class="om-btn" :disabled="busy" @click="emit('choose', rt.id)">{{ act(rt) }}</button>
          </div>
          <div v-if="toAdd" class="om-way">
            <span class="ic"><Plus :size="19" /></span>
            <span class="u-min0"><b>I have this card</b><span class="t">{{ toAdd.bank }}, saves {{ rupees(toAdd.saveMinor) }}</span></span>
            <span class="side"><b class="p om-num">{{ rupees(toAdd.payMinor) }}</b><button type="button" class="om-btn small alt" :disabled="busy" @click="emit('add-card', toAdd.bank)">Add card</button></span>
          </div>
          <div v-if="!run.product.bill" class="om-way">
            <span class="ic"><BellRing :size="19" /></span>
            <span class="u-min0"><b>Watch the price</b><span class="t">We buy at your price</span></span>
            <span class="side"><button type="button" class="om-btn small alt" :disabled="busy || !!run.product.url" @click="emit('watch', bestMinor)">Set my price</button></span>
          </div>
        </div>
        <div v-if="!run.product.booking && !run.product.bill" class="om-row gap-8 mt-14 u-wrap">
          <button type="button" class="om-chip" @click="emit('compare', 'price')">Compare stores</button>
          <button type="button" class="om-chip" @click="emit('compare', 'rating')">Better rated</button>
        </div>
      </template>
    </section>

    <ol v-if="run.state !== 'UNSUPPORTED'" class="om-agents" aria-label="Your agents">
      <li v-for="a in AGENTS" :key="a.id" :class="progress[a.id].tone"><span class="ic"><component :is="a.icon" :size="18" /></span><b>{{ a.short }}</b><span>{{ progress[a.id].text }}</span></li>
    </ol>

    <section v-if="run.state === 'AUCTION' || run.state === 'THINKING'" class="om-card" aria-live="polite">
      <div class="om-live"><span class="pulse" />{{ run.state === "AUCTION" ? "Partners are bidding" : "Working on it" }}</div>
      <div class="om-skel h-72 mt-14" aria-hidden="true" />
    </section>

    <section v-else-if="run.state === 'WAITING' && run.watch" class="om-card" aria-label="Waiting for your price">
      <div class="om-row u-top"><Clock :size="20" class="u-brand" /><span><b>Waiting until you pay {{ rupees(run.watch.maxPayMinor) }} or less</b><br />
        <span class="om-small om-muted">Until {{ day(run.watch.untilMs) }}. Last looked {{ ago(run.watch.checkedAtMs) }}. You can close the app.</span></span></div>
      <button class="om-btn small alt mt-14" type="button" :disabled="busy" @click="emit('stop')">Stop watching</button>
    </section>

    <section v-else-if="run.state === 'APPROVE' && chosen" class="om-card" aria-label="The deal">
      <template v-if="award && run.deal">
        <div class="om-row between mb-6"><h3 class="om-h3">Who made the best offer</h3><span class="om-pill good">Decided in half a second</span></div>
        <div class="om-list">
          <div v-for="(b, i) in run.deal.bids" :key="b.nodeRef" class="om-li">
            <span class="om-mark" :class="i === 0 ? 'partner' : 'u-soft'"><Users :size="17" /></span>
            <span class="grow"><b>Partner #{{ b.nodeRef }}</b><br /><span class="sub">{{ b.tier === "COLD_START" ? "New partner" : "Trusted partner" }} · earns {{ rupees(b.askMinor) }}</span></span>
            <span v-if="i === 0" class="om-pill good">Won</span>
          </div>
        </div>
        <hr class="om-divider" />
        <PriceLines :due-minor="award.split.listMinor" :product="run.product!" :bank="chosen.offer.bank" :discount-minor="award.split.discountMinor" />
        <div class="om-kv"><span>Buying partner earns</span><span>+{{ rupees(award.split.yieldMinor) }}</span></div>
        <div class="om-kv"><span>OfferMate fee</span><span>+{{ rupees(award.split.feeMinor) }}</span></div>
        <div class="om-kv total"><span>You pay</span><span>{{ rupees(award.split.bMinor) }}</span></div>
        <div class="om-kv"><span>You save</span><span class="good">{{ rupees(savesOn(award.split, run.product!)) }}</span></div>
        <p class="om-hint mt-8 mb-0">If this partner's card is declined, the next one buys it and you pay the same. {{ run.product!.booking ? "The booking is in your name, and can't be changed later." : run.product!.bill ? "Only the partner who pays sees the number it is for." : "The shop's bill will be in the partner's name." }}</p>
      </template>
      <template v-else-if="chosen.kind === 'own-card'">
        <h3 class="om-h3 mb-6">Ready to buy</h3>
        <PriceLines :due-minor="chosen.payAtMostMinor + chosen.discountMinor" :product="run.product!" :bank="chosen.offer.bank" :discount-minor="chosen.discountMinor" />
        <div class="om-kv total"><span>You pay</span><span>{{ rupees(chosen.payAtMostMinor) }}</span></div>
        <p v-if="chosen.card" class="om-hint mt-8 mb-0">With your {{ chosen.card.network }} card ending {{ chosen.card.last4 }}.</p>
      </template>
      <button class="om-btn mt-16" type="button" :disabled="busy" @click="emit('approve')"><Lock :size="18" />Review and approve</button>
    </section>

    <section v-else-if="run.state === 'DONE'" class="om-card u-bg-good flat">
      <div class="om-row"><CheckCircle2 :size="22" class="u-good" /><span><b>Your agents are on it.</b><template v-if="award"><br /><span class="om-small">You save {{ rupees(savesOn(award.split, run.product!)) }}.</span></template></span></div>
      <button v-if="run.orderId" class="om-btn mt-14" type="button" @click="emit('track', run.orderId)">Track the order</button>
    </section>

    <section v-else-if="run.state === 'NEEDS_ALLOWANCE'" class="om-card">
      <div class="om-row u-top"><ShieldCheck :size="20" class="u-brand" /><span>{{ run.note }}</span></div>
      <div class="om-grid2 mt-14">
        <button class="om-btn small" type="button" @click="emit('allowance')">{{ paused ? "Resume your budget" : "Set your budget" }}</button>
        <button class="om-btn small alt" type="button" :disabled="busy" @click="emit('retry')">Continue</button>
      </div>
    </section>

    <section v-else-if="run.state === 'UNSUPPORTED'"><span class="om-pill brand">Coming soon</span></section>
    <div v-else-if="run.state === 'NO_DEAL' && (run.product?.booking || run.product?.bill)" class="om-grid2">
      <button class="om-btn small" type="button" @click="bookThere">{{ run.product.booking ? 'Book' : 'Pay' }} it myself</button><button class="om-btn small alt" type="button" :disabled="busy" @click="emit('retry')">Try again</button>
    </div>
    <button v-else-if="run.state === 'NO_DEAL' && run.product" class="om-btn alt" type="button" :disabled="busy" @click="emit('retry')"><AlertTriangle :size="16" />Try again</button>

    <details v-if="run.steps.length" class="om-details">
      <summary>What your agents did<ChevronDown :size="17" /></summary>
      <ol class="om-tools">
        <li v-for="s in run.steps" :key="s.id" class="om-tool" :class="{ warn: !s.ok }">
          <span class="ic" aria-hidden="true"><component :is="agentOf(s.service).icon" :size="16" /></span>
          <div class="u-min0">
            <div class="svc">{{ agentOf(s.service).name }}</div><div class="t">{{ s.title }}</div><div class="d">{{ s.detail }}</div>
            <div v-if="s.facts?.length" class="facts"><div v-for="[k, v] in s.facts" :key="k"><span>{{ k }}</span><b>{{ v }}</b></div></div>
          </div>
        </li>
      </ol>
    </details>
  </article>
</template>
