<script setup lang="ts">
// Shop: search or paste a product link, stores, categories, the best live offers and products with the saving each gets.
import { computed, ref } from "vue";
import { Bell, ChevronRight, Info, Link, Plane, Search, Ticket, UtensilsCrossed, Zap } from "@lucide/vue";
import { greeting, useApp } from "../context";
import { looksLikeLink, parseLink } from "../links";
import { bestOffer, offerLine, rupees, split } from "../money";
import type { Product, StoreId } from "../model";
import StoreMark from "../ui/StoreMark.vue";
import ProductArt from "../ui/ProductArt.vue";

const app = useApp();
const query = ref("");
const store = ref<StoreId | "">("");
const category = ref("");
const cat = app.catalog;

const firstName = computed(() => app.profile.value?.name.split(/\s+/)[0] ?? "");
const categories = computed(() => [...new Set(cat.value?.products.map((p) => p.category) ?? [])]);
const isLink = computed(() => looksLikeLink(query.value));
const link = computed(() => (isLink.value && cat.value ? parseLink(query.value, cat.value.stores) : null));

function offersFor(s: StoreId) {
  return cat.value?.offers.filter((o) => o.store === s) ?? [];
}
function best(p: Product) {
  const o = bestOffer(offersFor(p.store), p.listMinor);
  return o ? { offer: o, split: split(o, p.listMinor)! } : null;
}
const products = computed(() => {
  const q = isLink.value ? "" : query.value.trim().toLowerCase();
  return (cat.value?.products ?? []).filter((p) =>
    (!store.value || p.store === store.value) && (!category.value || p.category === category.value) &&
    (!q || p.name.toLowerCase().includes(q) || p.category.toLowerCase().includes(q)));
});
const topOffers = computed(() => [...(cat.value?.offers ?? [])].sort((a, b) => b.capMinor - a.capMinor).slice(0, 6));
const banks = computed(() => new Set(cat.value?.offers.map((o) => o.bank)).size);
const storeLabel = (s: StoreId) => cat.value?.stores.find((x) => x.id === s)?.name ?? s;
</script>

<template>
  <main class="om-page">
    <header class="om-top">
      <div>
        <div class="hello">{{ greeting() }}</div>
        <div class="name">{{ firstName || "Welcome" }}</div>
      </div>
      <button class="om-icon-btn" type="button" :aria-label="app.unread.value ? `Notifications, ${app.unread.value} new` : 'Notifications'" @click="app.openNotices()">
        <Bell :size="20" />
        <span v-if="app.unread.value" class="dot" />
      </button>
    </header>

    <div class="om-search">
      <component :is="isLink ? Link : Search" :size="18" />
      <input v-model="query" class="om-input" type="search" placeholder="Search products or paste a link" aria-label="Search products or paste a product link" />
    </div>

    <div v-if="isLink" class="om-card mt-12">
      <template v-if="link">
        <div class="om-row">
          <StoreMark :store="link.store" />
          <div class="u-grow u-min0">
            <div class="om-h3">{{ link.title || "Product from your link" }}</div>
            <div class="om-small om-muted">From {{ storeLabel(link.store) }}</div>
          </div>
        </div>
        <button class="om-btn mt-14" type="button" @click="app.pick({ link })">Find bank offers</button>
      </template>
      <p v-else class="om-small m-0">
        We take https links from {{ cat?.stores.map((s) => s.name).join(", ") }}. Check the link and try again.
      </p>
    </div>

    <template v-if="cat">
      <p v-if="cat.sample" class="om-sample"><Info :size="16" /> Sample offers and products while live offers are being connected.</p>

      <section class="om-hero om-section mt-16" aria-label="Today's offers">
        <div class="label">Bank offers, without the bank's card</div>
        <div class="big">Up to {{ Math.max(...cat.offers.map((o) => o.pct)) }}% off</div>
        <div class="u-dim u-f14 mt-4">
          {{ cat.offers.length }} live offers from {{ banks }} banks across {{ cat.stores.length }} stores
        </div>
      </section>

      <section class="om-section" aria-label="Stores">
        <div class="om-section-head"><h2 class="om-h2">Stores</h2></div>
        <div class="om-grid2 om-grid4">
          <button v-for="s in cat.stores" :key="s.id" type="button" class="om-card tap flat px-6 pt-12 pb-12 om-tile gap-8"
            :aria-pressed="store === s.id" :class="{ 'u-selected': store === s.id }"
            @click="store = store === s.id ? '' : s.id">
            <StoreMark :store="s.id" />
            <span class="om-small u-bold">{{ s.name }}</span>
          </button>
        </div>
      </section>

      <section class="om-section" aria-label="Top offers">
        <div class="om-section-head"><h2 class="om-h2">Top bank offers</h2></div>
        <div class="om-scroll-x">
          <div v-for="o in topOffers" :key="o.id" class="om-card om-offer-card">
            <div class="om-row between">
              <StoreMark :store="o.store" />
              <span class="om-pill brand"><Zap :size="12" /> {{ o.bank }}</span>
            </div>
            <div class="pct">{{ o.pct }}% off</div>
            <div class="om-small om-muted">up to {{ rupees(o.capMinor) }} on {{ rupees(o.minOrderMinor) }}+ at {{ storeLabel(o.store) }}</div>
          </div>
        </div>
      </section>

      <section class="om-section" aria-label="Products">
        <div class="om-section-head">
          <h2 class="om-h2">{{ store ? storeLabel(store) : "Popular now" }}</h2>
          <button v-if="store || category" class="om-btn ghost small" type="button" @click="store = ''; category = ''">Clear</button>
        </div>
        <div class="om-scroll-x pb-14" role="group" aria-label="Categories">
          <button class="om-chip" type="button" :aria-pressed="!category" @click="category = ''">All</button>
          <button v-for="c in categories" :key="c" class="om-chip" type="button" :aria-pressed="category === c" @click="category = category === c ? '' : c">{{ c }}</button>
        </div>
        <div v-if="products.length" class="om-grid2">
          <button v-for="p in products" :key="p.id" type="button" class="om-card tap om-product" @click="app.pick({ product: p })">
            <ProductArt :kind="p.kind" />
            <div class="om-row between"><StoreMark :store="p.store" class="xs" /><span class="om-small om-muted">{{ p.category }}</span></div>
            <div class="name">{{ p.name }}</div>
            <div>
              <template v-if="best(p)">
                <div class="om-small om-strike om-num">{{ rupees(p.listMinor) }}</div>
                <div class="price om-num">{{ rupees(best(p)!.split.payMinor) }}</div>
                <div class="from">Save {{ rupees(best(p)!.split.saveMinor) }} · {{ best(p)!.offer.bank }}</div>
              </template>
              <template v-else>
                <div class="price om-num">{{ rupees(p.listMinor) }}</div>
                <div class="om-small om-muted">No offer at this price</div>
              </template>
            </div>
          </button>
        </div>
        <div v-else class="om-empty"><span class="ring"><Search :size="26" /></span>Nothing matches. Try another word, or paste the product's link.</div>
      </section>

      <section class="om-section" aria-label="All apps">
        <div class="om-section-head"><h2 class="om-h2">All apps</h2></div>
        <div class="om-card om-list px-18 pt-4 pb-4">
          <div v-for="a in [{ i: UtensilsCrossed, t: 'Food delivery' }, { i: Plane, t: 'Flights and hotels' }, { i: Ticket, t: 'Movies and events' }]" :key="a.t" class="om-li">
            <span class="om-art sm icon"><component :is="a.i" :size="20" /></span>
            <span class="grow"><span class="title">{{ a.t }}</span><br /><span class="sub">Bank offers here are coming next</span></span>
            <span class="om-pill">Soon</span>
          </div>
          <div class="om-li">
            <span class="om-art sm icon"><Link :size="20" /></span>
            <span class="grow"><span class="title">Any supported store</span><br /><span class="sub">Paste a product link in search</span></span>
            <ChevronRight :size="18" class="om-muted" />
          </div>
        </div>
      </section>

      <p class="om-small om-muted mt-24">{{ offerLine(cat.offers[0]) }} is an example: each offer's terms are the bank's and the store's.</p>
    </template>

    <div v-else class="om-stack mt-20" aria-busy="true">
      <div class="om-skel h-130 u-r24" />
      <div class="om-grid2"><div class="om-skel h-220" /><div class="om-skel h-220" /></div>
    </div>
  </main>
</template>
