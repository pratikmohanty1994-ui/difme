<script setup lang="ts">
// One product: the cheapest way to buy it across every store that has it, what makes up that price, and the other
// stores; then either the agents buy it, or the shopper buys it at the store.
import { computed, onMounted, ref } from "vue";
import { ChevronLeft, ExternalLink, Sparkles, Star, Tag } from "@lucide/vue";
import { bestWay, landed, toCheck, type Best } from "../best";
import { alone, visit, delivery } from "../buying";
import { ago, useAction, useApp } from "../context";
import { day } from "../dates";
import { forget, history, join, live, maybeSame, payByEmi } from "../live";
import { canReadPages, readPage } from "../page";
import type { CardRef } from "../model";
import { offerLine, rupees } from "../money";
import { storeName } from "../stores";
import OfferRow from "../ui/OfferRow.vue";
import PayBar from "../ui/PayBar.vue";
import ProductArt from "../ui/ProductArt.vue";
import StoreMark from "../ui/StoreMark.vue";

const props = defineProps<{ id: string }>();
const emit = defineEmits<{ back: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const cards = ref<CardRef[]>([]);
onMounted(async () => { cards.value = await app.api.cards().catch(() => []); });

const picked = ref(props.id);
const banks = computed(() => cards.value.map((c) => c.bank));
const ways = computed<Best[]>(() => {
  const c = app.catalog.value, p = c?.products.find((x) => x.id === props.id);
  if (!c || !p) return [];
  return c.products.filter((x) => x.id === p.id || (p.model && x.model === p.model)).map((x) => bestWay(x, c, banks.value)).sort((x, y) => landed(x) - landed(y));
});
const way = computed(() => ways.value.find((w) => w.product.id === picked.value) ?? ways.value[0]);
const offMinor = computed(() => (way.value ? way.value.product.listMinor - way.value.couponMinor - way.value.payMinor : 0));
const why = computed(() => {
  const [first, second] = ways.value;
  if (!first || way.value !== first) return "";
  return second ? `Cheapest of ${ways.value.length} stores: ${rupees(landed(second) - landed(first))} less than ${storeName(second.product.store)}, with every discount${ways.value.some((w) => w.product.deliveryMinor) ? " and delivery" : ""} counted.`
    : first.payMinor < first.product.listMinor ? "The cheapest way we found, with every discount that surely applies."
      : "No offer surely applies to this product today. Open it at the store and your agents also read the offers on its page.";
});
const check = computed(() => (way.value && app.catalog.value ? toCheck(way.value.product, app.catalog.value.offers, app.catalog.value.emi) : []));
const needsEmi = computed(() => live.emi || (app.catalog.value?.offers ?? []).some((o) => o.emi && o.store === way.value?.product.store && !!o.example === !!way.value.product.example));
const past = computed(() => (way.value ? history(way.value.product.id) : null));
const seenAt = computed(() => live.tracked.find((t) => t.id === way.value?.product.id)?.seenAtMs);
const same = computed(() => (way.value ? maybeSame(way.value.product.id) : []));
const elsewhere = computed(() => (app.catalog.value?.stores ?? []).filter((s) => !ways.value.some((w) => w.product.store === s.id)));

/** The shopper asks for the price now: the phone reads the page again. */
async function again() {
  const p = way.value!.product;
  const found = await run(async () => (await readPage(p.url!)) ?? "The page doesn't say its price in a way your phone can read. Open it at the store to see it.");
  if (typeof found === "string") error.value = found;
  else if (found) {
    await app.look({ ...found, url: p.url!, title: found.name });
    app.toast("Checked. This is the price now.");
  }
}
function buy() {
  const p = way.value!.product;
  app.ask(p.url && !p.example && !app.api.demo ? { link: p.url, title: p.name, listMinor: p.listMinor, ...(p.deliveryMinor !== undefined && { deliveryMinor: p.deliveryMinor }) } : { productId: p.id });
}
function drop() {
  forget(way.value!.product.id);
  emit("back");
}
const store = computed(() => app.catalog.value?.stores.find((s) => s.id === way.value?.product.store));
</script>

<template>
  <main v-if="way" class="om-page paybar">
    <button class="om-back" type="button" @click="emit('back')"><ChevronLeft :size="20" />Back</button>
    <ProductArt :kind="way.product.kind" class="wide mt-8" />
    <div class="om-row gap-6 om-small om-muted mt-16">{{ way.product.category }}<template v-if="way.product.rating"><span>·</span><Star :size="13" class="u-star" /><b class="u-ink">{{ way.product.rating }}</b> from {{ way.product.ratings!.toLocaleString("en-IN") }} people</template></div>
    <h1 class="om-h1 u-f26 mt-4">{{ way.product.name }}</h1>
    <p v-if="way.product.example" class="om-hint m-0"><span class="om-pill">Example</span> A made-up product with made-up offers, to try the whole flow.</p>
    <p v-else-if="past" class="om-hint m-0">{{ storeName(way.product.store) }} showed {{ rupees(way.product.listMinor) }} {{ ago(seenAt!) }}.
      <template v-if="past.changed">Lowest you've seen: {{ rupees(past.lowMinor) }} on {{ day(past.lowAtMs) }}.</template>
      <button v-if="canReadPages()" type="button" class="om-link" :disabled="busy" @click="again">Check the price now</button></p>
    <p v-if="way.product.rating && way.product.ratings! < 50" class="om-hint m-0">Very few people rated this, so the rating says little.</p>

    <section class="om-section" aria-label="Your best price">
      <h2 class="om-h3 mb-12">What your agents can take off</h2>
      <div class="om-card">
        <div class="om-kv"><span>Price at {{ storeName(way.product.store) }}</span><span>{{ rupees(way.product.listMinor) }}</span></div>
        <div v-if="way.coupon" class="om-kv"><span class="om-row gap-8"><Tag :size="16" class="u-brand" />Coupon {{ way.coupon.code }}</span><span class="good">−{{ rupees(way.couponMinor) }}</span></div>
        <div v-if="way.offer" class="om-kv"><span class="u-min0"><span class="om-row gap-8"><Sparkles :size="16" class="u-brand" />{{ way.offer.bank }} offer</span>
          <span class="om-small om-muted">{{ offerLine(way.offer) }}. {{ way.how === "own" ? "On your own card." : "On a buying partner's card, after their earning and our fee." }}</span></span><span class="good">−{{ rupees(offMinor) }}</span></div>
        <div v-if="!way.product.example || way.product.deliveryMinor !== undefined" class="om-kv"><span>Delivery</span><span>{{ way.product.deliveryMinor === undefined ? "The store's page doesn't say" : way.product.deliveryMinor ? `+${rupees(way.product.deliveryMinor)}` : "Free" }}</span></div>
        <div class="om-kv total"><span>{{ way.how === "partner" ? "You pay at most" : "You pay" }}</span><span>{{ rupees(landed(way)) }}</span></div>
      </div>
      <p v-if="way.offer?.code" class="om-hint mt-8 mb-0">{{ way.how === "own" ? "Use" : "The buying partner uses" }} code <b class="om-mono">{{ way.offer.code }}</b> at the store.</p>
      <p v-if="why" class="om-why"><Sparkles :size="15" />{{ why }}</p>
    </section>

    <section v-if="check.length || needsEmi" class="om-section">
      <h2 class="om-h3">Could go lower</h2>
      <p class="om-hint mt-4 mb-12">We count an offer only when its terms surely fit. Check these yourself.</p>
      <button v-if="needsEmi" type="button" class="om-toggle mb-12" role="checkbox" :aria-checked="live.emi" @click="payByEmi(!live.emi)"><span class="box" aria-hidden="true" /><span><b>I'd pay by card EMI</b><br /><span class="om-small om-muted">Counts offers that need instalments on your own card. Your bank may add interest and a fee, so check those first.</span></span></button>
      <div class="om-stack"><div v-for="c in check" :key="c.offer.id" class="om-card"><OfferRow :offer="c.offer" :why="c.why" /></div></div>
    </section>

    <section v-if="ways.length > 1" class="om-section">
      <h2 class="om-h3 mb-12">All {{ ways.length }} stores</h2>
      <div class="om-stack" role="radiogroup" aria-label="Store">
        <button v-for="w in ways" :key="w.product.id" type="button" class="om-option" role="radio" :aria-checked="w === way" @click="picked = w.product.id">
          <StoreMark :store="w.product.store" />
          <span class="u-grow u-min0"><b>{{ storeName(w.product.store) }}</b><br /><span class="om-small om-muted">{{ w.product.rating ? `Rated ${w.product.rating}` : "Not rated" }}{{ w.coupon ? ` · coupon ${w.coupon.code}` : "" }}{{ delivery(w) ? ` · ${delivery(w)}` : "" }}</span></span>
          <b class="om-num">{{ rupees(w.payMinor) }}</b>
        </button>
      </div>
    </section>

    <section v-if="!way.product.example" class="om-section">
      <h2 class="om-h3">Check other stores</h2>
      <template v-if="same.length">
        <p class="om-hint mt-4 mb-12">Is this the same product? Then we compare the two.</p>
        <div v-for="t in same" :key="t.id" class="om-card om-row mb-12"><StoreMark :store="t.store" /><span class="u-grow u-min0 om-small">{{ t.name }}</span><button type="button" class="om-btn small alt fit" @click="join(way.product.id, t.id)">Same</button></div>
      </template>
      <p v-else class="om-hint mt-4 mb-12">Open the same product at another store and its price joins this comparison.</p>
      <div class="om-row gap-8 u-wrap"><button v-for="s in elsewhere" :key="s.id" type="button" class="om-chip" :disabled="busy" @click="run(() => visit(app, { store: s.id, search: way.product.name }))">{{ s.name }}</button></div>
    </section>

    <section class="om-section">
      <button class="om-btn alt" type="button" :disabled="busy" @click="run(() => visit(app, { product: way.product }))"><ExternalLink :size="17" />Buy it myself at {{ storeName(way.product.store) }}, {{ rupees(alone(way, app.catalog.value!, banks)) }}</button>
      <p v-if="error" class="om-error mt-12" role="alert">{{ error }}</p>
      <p v-if="store?.earns" class="om-hint">{{ store.name }} may pay OfferMate a commission if you buy there yourself. You pay the same, and it never changes what we show first.{{ store.cashback ? " You get part of it as cashback once the store confirms your order." : "" }}</p>
      <button v-if="way.product.url" type="button" class="om-btn ghost mt-8" @click="drop">Stop following this price</button>
    </section>
    <PayBar :label="way.how === 'partner' ? 'You pay at most' : 'You pay'" :pay-minor="landed(way)" :save-minor="way.saveMinor" @buy="buy" />
  </main>
</template>
