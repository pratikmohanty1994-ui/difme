<script setup lang="ts">
// Orders: active and past, refreshed while the screen is open so each step shows up as it happens.
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { ChevronRight, Package } from "@lucide/vue";
import { ago, useAction, useApp } from "../context";
import { rupees } from "../money";
import { ACTIVE, type Order } from "../model";
import { LABEL, TONE, progress } from "../status";
import StoreMark from "../ui/StoreMark.vue";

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
const saved = computed(() => (orders.value ?? []).filter((o) => o.state === "COMPLETED").reduce((s, o) => s + o.quote.saveMinor, 0));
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
          <StoreMark :store="o.quote.product.store" />
          <div class="u-grow u-min0">
            <div class="om-h3 u-ellipsis">{{ o.quote.product.name }}</div>
            <div class="om-small om-muted">{{ rupees(o.quote.payMinor) }} · {{ ago(o.events[o.events.length - 1].atMs) }}</div>
          </div>
          <ChevronRight :size="18" class="om-muted" />
        </div>
        <div class="om-row between mt-14">
          <span class="om-pill" :class="TONE[o.state]">{{ LABEL[o.state] }}</span>
          <span class="om-small om-muted">Save {{ rupees(o.quote.saveMinor) }}</span>
        </div>
        <div v-if="ACTIVE.has(o.state)" class="om-progress mt-12"><span :style="{ width: `${progress(o.state) * 100}%` }" /></div>
      </button>
    </div>
    <div v-else class="om-empty">
      <span class="ring"><Package :size="28" /></span>
      <b class="u-ink">{{ view === "active" ? "No active orders" : "Nothing here yet" }}</b>
      <span>{{ view === "active" ? "Find a bank offer and your order shows up here." : "Completed and cancelled orders show up here." }}</span>
      <button v-if="view === 'active'" class="om-btn small mt-8" type="button" @click="app.go('shop')">Start shopping</button>
    </div>
  </main>
</template>
