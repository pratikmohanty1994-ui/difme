<script setup lang="ts">
// A whole trip from one ask: getting there, the room, dinner, cabs and the way home, each at its best price across the
// sites. The person ticks what they want; the agents then book each part as its own purchase, inside the budget.
import { computed, reactive, ref } from "vue";
import { Check, Sparkles } from "@lucide/vue";
import { landed } from "../best";
import { dayText, selfOnly } from "../bookings";
import { planTrip, type Leg } from "../concierge";
import { useAction, useApp } from "../context";
import type { Booked, CardRef } from "../model";
import { rupees } from "../money";
import { storeName } from "../stores";
import ProductArt from "../ui/ProductArt.vue";

const props = defineProps<{ want: { from: string; to: string; date: string; people: number; nights: number }; cards: CardRef[] }>();
const app = useApp();
const { busy, error, run } = useAction();
const by = ref<"flight" | "train" | "bus">("flight");
const BY = [["flight", "Fly"], ["train", "Train"], ["bus", "Bus"]] as const;
const skip = reactive(new Set<string>());
const cap = ref("");
const capMinor = computed(() => (/^\d{3,7}$/.test(cap.value.replace(/[,\s₹]/g, "")) ? Number(cap.value.replace(/[,\s₹]/g, "")) * 100 : undefined));
const legs = computed<Leg[]>(() => (app.catalog.value && props.want.date ? planTrip(app.catalog.value, props.cards.map((c) => c.bank), { ...props.want, by: by.value, dinner: true, cabs: true }) : []));
const taken = computed(() => legs.value.filter((l) => !skip.has(l.id)));
const total = computed(() => taken.value.reduce((s, l) => s + landed(l.way), 0));
const saved = computed(() => taken.value.reduce((s, l) => s + l.way.saveMinor, 0));
const left = computed(() => (capMinor.value === undefined ? null : capMinor.value - total.value));
const toBook = computed(() => taken.value.filter((l) => !selfOnly(l.way.product.booking!)));
const b = (l: Leg) => l.way.product.booking as Booked;
const name = (l: Leg) => app.catalog.value?.products.find((p) => p.id === l.way.product.id)?.name;
const toggle = (id: string) => { if (!skip.delete(id)) skip.add(id); };

async function bookAll() {
  if (app.allowance.value?.status !== "ACTIVE") return app.openAllowance();
  const n = await run(async () => {
    for (const l of toBook.value) await app.api.ask({ productId: l.way.product.id, date: b(l).date, people: b(l).people, ...(b(l).nights && { nights: b(l).nights }) });
    return toBook.value.length;
  });
  if (!n) return;
  app.go("agent");
  app.runId.value = null;
  app.toast(`Your agents are booking ${n} ${n === 1 ? "part" : "parts"} of your trip.`);
}
</script>

<template>
  <section class="mt-16" aria-label="Your trip">
    <div class="om-row gap-8 mb-12" role="group" aria-label="How to travel"><button v-for="[id, label] in BY" :key="id" type="button" class="om-chip" :aria-pressed="by === id" @click="by = id">{{ label }}</button></div>
    <div class="om-card">
      <div class="om-field mb-0"><label for="om-trip-cap">Most you'd spend in all (₹)</label><input id="om-trip-cap" v-model="cap" class="om-input" inputmode="numeric" placeholder="No limit" maxlength="9" /></div>
      <p v-if="left !== null" class="om-small mt-8 mb-0" :class="left < 0 ? 'u-bad' : 'u-good'" role="status"><b>{{ left < 0 ? `${rupees(-left)} over. Untick something, or go another way.` : `Fits, with ${rupees(left)} to spare.` }}</b></p>
    </div>
    <div class="om-card om-list mt-12 pt-4 pb-4">
      <button v-for="l in legs" :key="l.id" type="button" class="om-li" role="checkbox" :aria-checked="!skip.has(l.id)" @click="toggle(l.id)">
        <span class="om-tick" :class="{ on: !skip.has(l.id) }"><Check v-if="!skip.has(l.id)" :size="14" /></span>
        <ProductArt :kind="l.way.product.kind" small />
        <span class="grow u-min0"><span class="om-eyebrow">{{ l.label }}</span><br /><b class="om-small">{{ name(l) }}</b><br /><span class="om-small om-muted">{{ dayText(b(l).date) }}, {{ b(l).time }} · {{ storeName(l.way.product.store) }}{{ selfOnly(b(l)) ? " · you book it" : "" }}</span></span>
        <b class="om-num">{{ rupees(landed(l.way)) }}</b>
      </button>
      <p v-if="!legs.some((l) => l.id === 'out')" class="om-small om-muted">No {{ by }} runs between these two that day.</p>
    </div>
    <div class="om-kv total mt-12"><span>{{ taken.length }} {{ taken.length === 1 ? "part" : "parts" }}, at most</span><span>{{ rupees(total) }}</span></div>
    <div v-if="saved" class="om-kv"><span>Offers take off</span><span class="good">{{ rupees(saved) }}</span></div>
    <p v-if="error" class="om-error" role="alert">{{ error }}</p>
    <button type="button" class="om-btn mt-12" :disabled="busy || !toBook.length || (left !== null && left < 0)" @click="bookAll"><Sparkles :size="18" />{{ busy ? "Asking your agents" : `Book ${toBook.length} with my agents` }}</button>
    <p class="om-hint mt-8">Each part is its own purchase, inside your budget and with the same ways to pay. If one can't be booked, the others stay: you'll be told at once.</p>
  </section>
</template>
