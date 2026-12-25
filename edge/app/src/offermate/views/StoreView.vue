<script setup lang="ts">
// One store: what the agents can take off there, its products at their best price, and the store itself.
import { computed, onMounted, ref } from "vue";
import { ChevronLeft, ShoppingBag } from "@lucide/vue";
import { bestWay } from "../best";
import { visit } from "../buying";
import { useAction, useApp } from "../context";
import type { CardRef, Offer } from "../model";
import { live } from "../live";
import { KINDS } from "../concierge";
import { rupees } from "../money";
import { PAY_SITES } from "../stores";
import OfferRow from "../ui/OfferRow.vue";
import DealCard from "../ui/DealCard.vue";
import StoreMark from "../ui/StoreMark.vue";

const props = defineProps<{ id: string }>();
const emit = defineEmits<{ back: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const cards = ref<CardRef[]>([]);
onMounted(async () => { cards.value = await app.api.cards().catch(() => []); });
const banks = computed(() => cards.value.map((c) => c.bank));
const store = computed(() => app.catalog.value?.stores.find((s) => s.id === props.id));
/** What a booking site sells, to search in the concierge. */
const sorts = computed(() => KINDS.filter((k) => app.catalog.value?.products.some((p) => p.store === props.id && p.booking?.sort === k.id)));
const why = (o: Offer) => [o.needs, o.emi && !live.emi && "Only when you pay by card EMI"].filter(Boolean).join(". ") || undefined;
const offers = computed(() => (app.catalog.value?.offers ?? []).filter((o) => o.store === props.id && !o.page && !(live.feed && o.example)).sort((a, b) => Number(!!why(a)) - Number(!!why(b)) || b.capMinor - a.capMinor));
const coupons = computed(() => (app.catalog.value?.coupons ?? []).filter((c) => c.store === props.id && !(live.feed && c.example)));
const products = computed(() => (app.catalog.value?.products ?? []).filter((p) => p.store === props.id && !p.booking && !p.bill).map((p) => bestWay(p, app.catalog.value!, banks.value)).sort((a, b) => b.saveMinor - a.saveMinor));
</script>

<template>
  <main v-if="store" class="om-page">
    <button class="om-back" type="button" @click="emit('back')"><ChevronLeft :size="20" />Back</button>
    <header class="om-row mt-8"><StoreMark :store="store.id" size="lg" /><div><h1 class="om-h1 u-f26 m-0">{{ store.name }}</h1><span class="om-small om-muted">Deals your agents can get</span></div></header>
    <button class="om-btn mt-16" type="button" :disabled="busy" @click="run(() => visit(app, { store: store!.id }))"><ShoppingBag :size="18" />Shop on {{ store.name }}</button>
    <p class="om-hint mt-8 mb-0">Open a product there and your agents show what they can save. They read the product, its price and the offers on its page, never sign-in or payment pages.</p>
    <p v-if="store.ucp || store.agentPays" class="om-hint mt-8 mb-0">Your agent can also buy here with your own card, after you approve.</p>
    <p v-if="error" class="om-error mt-12" role="alert">{{ error }}</p>

    <div v-if="sorts.length" class="om-row gap-8 mt-16 u-wrap"><button v-for="k in sorts" :key="k.id" type="button" class="om-chip om-row gap-6" @click="app.openBooking({ sort: k.id })"><component :is="k.icon" :size="16" />{{ k.name }}</button></div>
    <button v-if="PAY_SITES.has(store.id)" type="button" class="om-btn alt mt-16" @click="app.openPay('mobile')">Recharges and bills</button>

    <section v-if="coupons.length || offers.length" class="om-section">
      <h2 class="om-h3 mb-12">Offers here</h2>
      <div class="om-stack">
        <div v-for="c in coupons" :key="c.id" class="om-coupon"><b class="code">{{ c.code }}</b><span class="u-min0"><b>{{ c.pct ? `${c.pct}% off, up to ${rupees(c.capMinor)}` : `${rupees(c.capMinor)} off` }}</b><br />
          <span class="om-small">On {{ rupees(c.minOrderMinor) }} or more{{ c.category ? `, ${c.category.toLowerCase()} only` : "" }}. {{ c.withBankOffer ? "Works together with a bank offer." : "Not together with a bank offer." }}</span></span></div>
        <div v-for="o in offers" :key="o.id" class="om-card"><OfferRow :offer="o" :why="why(o)" :held="banks.includes(o.bank)" /></div>
      </div>
    </section>
    <section v-if="products.length" class="om-section">
      <h2 class="om-h3 mb-12">Best prices here</h2>
      <div class="om-deals"><DealCard v-for="b in products" :key="b.product.id" :best="b" @open="app.openProduct(b.product.id)" /></div>
    </section>
  </main>
</template>
