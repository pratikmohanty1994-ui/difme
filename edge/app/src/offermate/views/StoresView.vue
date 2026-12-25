<script setup lang="ts">
// Stores: every store with the offers that apply there, and one search across all of them.
import { computed, ref } from "vue";
import { ChevronRight, Info, RefreshCw, Search, Share2 } from "@lucide/vue";
import { ago, useAction, useApp } from "../context";
import { canRefresh, live, refreshOffers } from "../live";
import { BOOKING_SITES, PAY_SITES, PHARMACIES, QUICK } from "../stores";
import StoreMark from "../ui/StoreMark.vue";
import CompareSheet from "./CompareSheet.vue";

const app = useApp();
const { busy, error, run } = useAction();
const unread = computed(() => (live.feed?.sources ?? []).filter((s) => s.error).map((s) => s.bank));
const text = ref("");
const searching = ref(false);
const some = (n: number, word: string) => (n ? `${n} ${word}${n === 1 ? "" : "s"}` : "");
const stores = computed(() => {
  const c = app.catalog.value;
  return (c?.stores ?? []).map((s) => ({
    ...s, line: [some(c!.offers.filter((o) => o.store === s.id && !(live.feed && o.example)).length, live.feed ? "live offer" : "bank offer"), some((c!.coupons ?? []).filter((x) => x.store === s.id && !(live.feed && x.example)).length, "coupon")].filter(Boolean).join(" · ") || "Shop there, or paste a link",
  }));
});
const sort = (id: string) => (QUICK.has(id) ? 1 : PHARMACIES.has(id) ? 2 : BOOKING_SITES.has(id) ? 3 : PAY_SITES.has(id) ? 4 : 0);
const groups = computed(() => ["Shops", "In minutes", "Pharmacies", "Tickets, stays and outings", "Recharges and bills"].map((name, i) => ({ name, stores: stores.value.filter((s) => sort(s.id) === i) })).filter((g) => g.stores.length));
const earns = computed(() => stores.value.some((s) => s.earns));
</script>

<template>
  <main class="om-page">
    <header class="om-top"><div><div class="hello">Coupons and card offers, worked out for you</div><h1 class="name m-0">Stores</h1></div></header>
    <form class="om-search" role="search" @submit.prevent="searching = true">
      <Search :size="19" /><input v-model="text" class="om-input" type="search" aria-label="Search all stores" placeholder="Search all stores" maxlength="100" enterkeyhint="search" autocomplete="off" />
    </form>
    <section v-if="live.feed" class="om-card tint mt-16" aria-label="Live offers">
      <div class="om-row between"><b>{{ live.feed.offers.length }} live offers from {{ live.feed.sources.filter((s) => s.offers).length }} banks</b>
        <button v-if="canRefresh()" type="button" class="om-link om-row gap-4" :disabled="busy || live.reading" @click="run(refreshOffers)"><RefreshCw :size="14" />{{ live.reading ? "Reading" : "Check again" }}</button></div>
      <p class="om-small om-muted mt-4 mb-0">Read {{ ago(live.feed.atMs) }} from the banks' own offer pages. Store pages add their own offers when you open a product.<template v-if="unread.length"> Couldn't read {{ unread.join(", ") }} this time.</template></p>
      <p v-if="error" class="om-error mt-8" role="alert">{{ error }}</p>
    </section>
    <section v-for="g in groups" :key="g.name" class="om-stack mt-16" :aria-label="g.name">
      <h2 class="om-h3 mt-8">{{ g.name }}</h2>
      <button v-for="s in g.stores" :key="s.id" type="button" class="om-card tap om-row" @click="app.openStore(s.id)">
        <StoreMark :store="s.id" /><span class="u-grow u-min0"><b>{{ s.name }}</b><br /><span class="om-small om-muted">{{ s.line }}</span></span><ChevronRight :size="18" class="om-muted" />
      </button>
    </section>
    <div class="om-card tint mt-16 om-row u-top"><Share2 :size="20" class="u-brand" />
      <span class="om-small"><b>Already in a store's app?</b><br /><span class="om-muted">Tap Share on a product and choose OfferMate. Your agents take it from there.</span></span></div>
    <p v-if="earns" class="om-hint om-row gap-8 u-top mt-16"><Info :size="15" class="u-none mt-2" />Some stores pay OfferMate a commission when you buy there yourself. You pay the same, and it never changes what we show first.</p>
    <CompareSheet v-if="searching" :text="text" @close="searching = false" />
  </main>
</template>
