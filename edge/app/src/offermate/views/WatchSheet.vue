<script setup lang="ts">
// Watch the price: the shopper names what they would pay, and the agents look again until it costs that or less.
import { computed, ref } from "vue";
import { BellRing } from "@lucide/vue";
import { useApp } from "../context";
import { parseRupees, rupees } from "../money";
import Sheet from "../ui/Sheet.vue";

const props = defineProps<{ name: string; bestMinor: number; busy: boolean }>();
const emit = defineEmits<{ close: []; watch: [maxPayMinor: number] }>();
const app = useApp();
const CUTS = [5, 10, 15] as const;
const cut = (pct: number) => Math.floor((props.bestMinor * (100 - pct)) / 100 / 1000) * 1000;
const target = ref((cut(10) / 100).toLocaleString("en-IN"));
const minor = computed(() => parseRupees(target.value));
const buys = computed(() => app.allowance.value?.status === "ACTIVE" && app.allowance.value.budget?.cardStatus === "ACTIVE");
</script>

<template>
  <Sheet label="Watch the price" @close="emit('close')">
    <h2 class="om-h2 mb-6">Watch the price</h2>
    <p class="om-hint mb-16">{{ name }}. The best price today is {{ rupees(bestMinor) }}.</p>
    <div class="om-field"><label for="om-target">I want to pay at most (₹)</label><input id="om-target" v-model="target" class="om-input" inputmode="decimal" autocomplete="off" /></div>
    <div class="om-row gap-8 mb-16"><button v-for="c in CUTS" :key="c" type="button" class="om-chip" :aria-pressed="minor === cut(c)" @click="target = (cut(c) / 100).toLocaleString('en-IN')">{{ c }}% less</button></div>
    <p class="om-card tint om-small m-0">{{ buys ? "When it costs that or less, all in, your agents buy it inside your budget and tell you. Never above your price." : "When it costs that or less, all in, your agents tell you and you decide. With a budget they can buy it for you." }} They look every 30 minutes, also while the app is closed.</p>
    <button class="om-btn mt-16" type="button" :disabled="busy || !minor || minor >= bestMinor" @click="emit('watch', minor!)"><BellRing :size="18" />Start watching</button>
    <p v-if="minor && minor >= bestMinor" class="om-hint u-center">It already costs that. Buy it now, or name a lower price.</p>
  </Sheet>
</template>
