<script setup lang="ts">
// Compare: the cheapest way to buy each product across stores, with coupons and bank offers combined where the store
// allows it, among the products that meet the shopper's own conditions (rating, how many rated it, a price limit).
import { computed, onMounted, ref } from "vue";
import { Star, Tag } from "@lucide/vue";
import { bestWay, compare, type Best } from "../best";
import { useAction, useApp } from "../context";
import type { CardRef } from "../model";
import { parseRupees, rupees } from "../money";
import { storeName } from "../stores";
import Sheet from "../ui/Sheet.vue";
import ProductArt from "../ui/ProductArt.vue";
import StoreMark from "../ui/StoreMark.vue";

const props = defineProps<{ text: string }>();
const emit = defineEmits<{ close: []; pick: [productId: string] }>();
const app = useApp();
const { busy, error, run: act } = useAction();

const text = ref(props.text);
const minRating = ref(0);
const minRatings = ref(0);
const atMost = ref("");
const sort = ref<"price" | "rating">("price");
const cards = ref<CardRef[]>([]);
const open = ref<string | null>(null);
onMounted(async () => { cards.value = await app.api.cards().catch(() => []); });

const results = computed(() => (app.catalog.value ? compare(app.catalog.value, cards.value.map((c) => c.bank), {
  text: text.value, minRating: minRating.value, minRatings: minRatings.value, maxPayMinor: parseRupees(atMost.value) ?? undefined, sort: sort.value,
}) : []));

const RATINGS = [[0, "Any rating"], [4, "4.0 and up"], [4.3, "4.3 and up"]] as const;
const COUNTS = [[0, "Any number"], [100, "100+ people"], [5000, "5,000+ people"]] as const;
const people = (n: number) => n.toLocaleString("en-IN");

const earns = (id: string) => !!app.catalog.value?.stores.find((s) => s.id === id)?.earns;
const anyEarns = computed(() => results.value.some((g) => earns(g.best.product.store)));

/** What it costs there without a partner: the coupon, and an offer only for a bank whose card they have. */
function alone(b: Best): number {
  const c = app.catalog.value!, own = cards.value.map((x) => x.bank);
  return bestWay(b.product, { ...c, offers: c.offers.filter((o) => own.includes(o.bank)) }, own).payMinor;
}

/** The shopper buys at the store: its page opens in their own browser. */
async function visit(b: Best) {
  const done = await act(async () => {
    const r = await app.api.refer({ productId: b.product.id });
    await app.device.openStore(r.url);
    return r;
  });
  if (done) app.toast(app.device.kind === "simulated" ? `Sample: ${storeName(b.product.store)}'s page would open in your browser.` : `${storeName(b.product.store)} opened in your browser.`);
}

function parts(b: Best): string[] {
  const out: string[] = [];
  if (b.coupon) out.push(`Coupon ${b.coupon.code} −${rupees(b.couponMinor)}`);
  if (b.offer) out.push(`${b.offer.bank} offer, ${b.how === "own" ? "with your card" : "with a partner's card"}`);
  return out;
}
</script>

<template>
  <Sheet label="Compare prices" @close="emit('close')">
    <h2 class="om-h2 mb-12">Compare prices</h2>
    <div class="om-field">
      <label for="om-cmp-text">What are you looking for?</label>
      <input id="om-cmp-text" v-model="text" class="om-input" maxlength="100" placeholder="Everything" autocomplete="off" />
    </div>
    <div class="om-label mb-6">Rated at least</div>
    <div class="om-scroll-x" role="group" aria-label="Rated at least">
      <button v-for="[v, name] in RATINGS" :key="v" type="button" class="om-chip" :aria-pressed="minRating === v" @click="minRating = v">{{ name }}</button>
    </div>
    <div class="om-label mb-6">Rated by</div>
    <div class="om-scroll-x" role="group" aria-label="Rated by">
      <button v-for="[v, name] in COUNTS" :key="v" type="button" class="om-chip" :aria-pressed="minRatings === v" @click="minRatings = v">{{ name }}</button>
    </div>
    <div class="om-field">
      <label for="om-cmp-max">I pay at most (₹)</label>
      <input id="om-cmp-max" v-model="atMost" class="om-input" inputmode="decimal" placeholder="No limit" autocomplete="off" />
    </div>
    <div class="om-seg" role="tablist" aria-label="Order">
      <button type="button" role="tab" :aria-selected="sort === 'price'" @click="sort = 'price'">Lowest price</button>
      <button type="button" role="tab" :aria-selected="sort === 'rating'" @click="sort = 'rating'">Best rated</button>
    </div>

    <p v-if="!results.length" class="om-hint" role="status">Nothing meets all of that. Loosen one condition, or paste a product's link instead.</p>
    <div class="om-stack" aria-live="polite">
      <article v-for="g in results" :key="g.key" class="om-card flat">
        <div class="om-row u-top">
          <ProductArt :kind="g.best.product.kind" small />
          <div class="u-grow u-min0">
            <div class="u-bold">{{ g.best.product.name }}</div>
            <div class="om-row gap-6 om-small om-muted mt-2"><StoreMark :store="g.best.product.store" class="xs" />{{ storeName(g.best.product.store) }}
              <template v-if="g.best.product.rating"><Star :size="13" class="u-none" />{{ g.best.product.rating }} from {{ people(g.best.product.ratings ?? 0) }}</template></div>
          </div>
          <div class="u-right"><b class="om-num">{{ rupees(g.best.payMinor) }}</b><br /><span v-if="g.best.saveMinor" class="om-small om-muted om-num"><s>{{ rupees(g.best.product.listMinor) }}</s></span></div>
        </div>
        <div v-for="t in parts(g.best)" :key="t" class="om-row gap-6 om-small mt-8"><Tag :size="14" class="u-brand" />{{ t }}</div>
        <p v-if="g.best.product.rating && (g.best.product.ratings ?? 0) < 50" class="om-hint mt-8 mb-0">Very few people rated this, so the rating says little.</p>
        <p v-if="g.best.how === 'none' && g.best.coupon" class="om-hint mt-8 mb-0">Buying it yourself with this code is cheapest. {{ storeName(g.best.product.store) }} doesn't take it together with a bank offer.</p>
        <div v-if="open === g.key" class="om-list mt-8">
          <div v-for="o in g.others" :key="o.product.id" class="om-kv om-small"><span>{{ storeName(o.product.store) }}<template v-if="parts(o).length"> · {{ parts(o).join(", ") }}</template></span><span>{{ rupees(o.payMinor) }}</span></div>
        </div>
        <div class="om-row gap-8 mt-14 u-wrap">
          <button type="button" class="om-btn small" @click="emit('pick', g.best.product.id)">Buy it for me</button>
          <button type="button" class="om-btn small ghost" :disabled="busy" @click="visit(g.best)">Buy it at {{ storeName(g.best.product.store) }}, {{ rupees(alone(g.best)) }}</button>
          <button v-if="g.others.length" type="button" class="om-btn small ghost" :aria-expanded="open === g.key" @click="open = open === g.key ? null : g.key">{{ g.others.length }} more {{ g.others.length === 1 ? "store" : "stores" }}</button>
        </div>
      </article>
    </div>
    <p v-if="error" class="om-error" role="alert">{{ error }}</p>
    <p v-if="anyEarns" class="om-hint mt-14">Some stores pay OfferMate a commission when you buy there yourself. You pay the same, and it never changes this order.</p>
    <p class="om-hint mt-14">Prices with a partner's card are the most you'd pay; bids can make it less. Ratings from few people count for less.</p>
  </Sheet>
</template>
