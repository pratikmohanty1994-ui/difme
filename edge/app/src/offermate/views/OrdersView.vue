<script setup lang="ts">
// Orders: active and past, refreshed while the screen is open so each step (hold, buying, ordered, delivered) shows up.
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { ChevronRight, Package } from "@lucide/vue";
import { ago, useAction, useApp } from "../context";
import { rupees } from "../money";
import { ACTIVE, type Order } from "../model";
import { LABEL, TONE, progress } from "../status";
import StoreMark from "../ui/StoreMark.vue";
import ProductArt from "../ui/ProductArt.vue";

const app = useApp();
const { error, run } = useAction();
const orders = ref<Order[] | null>(null);
const view = ref<"active" | "past">("active");
let timer: ReturnType<typeof setInterval> | undefined;

async function load() {
  const o = await run(() => app.api.orders());
  if (o) orders.value = o;
}
onMounted(() => {
  void load();
  timer = setInterval(load, 4000);
});
onBeforeUnmount(() => clearInterval(timer));

const shown = computed(() => (orders.value ?? []).filter((o) => ACTIVE.has(o.state) === (view.value === "active")));
const saved = computed(() => (orders.value ?? []).filter((o) => o.state === "SETTLED").reduce((s, o) => s + o.split.buyerSavesMinor, 0));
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
          <span class="om-pill" :class="TONE[o.state]">{{ LABEL[o.state] }}</span>
          <span class="om-small om-muted">{{ o.route === "exchange" ? `Partner #${o.boughtBy ?? o.attempts[0]?.nodeRef}` : `Your ${o.bank} card` }} · save {{ rupees(o.split.buyerSavesMinor) }}</span>
        </div>
        <div v-if="ACTIVE.has(o.state)" class="om-progress mt-12"><span :style="{ width: `${progress(o) * 100}%` }" /></div>
      </button>
    </div>
    <div v-else class="om-empty">
      <span class="ring"><Package :size="28" /></span>
      <b class="u-ink">{{ view === "active" ? "No active orders" : "Nothing here yet" }}</b>
      <span>{{ view === "active" ? "Ask your agent for something and approve it: the order shows up here." : "Completed and returned orders show up here." }}</span>
      <button v-if="view === 'active'" class="om-btn small mt-8" type="button" @click="app.go('agent')">Ask your agent</button>
    </div>
  </main>
</template>
