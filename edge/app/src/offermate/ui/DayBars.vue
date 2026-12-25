<script setup lang="ts">
// One amount a day as thin columns on a common base: point at or tap a day to read it; the days are also there as a table.
import { computed, ref } from "vue";
import { dayText } from "../bookings";
import { rupees } from "../money";
import type { Bar } from "../reports";

const props = defineProps<{ bars: Bar[]; label: string; tone?: "good" }>();
const at = ref<number | null>(null);
const max = computed(() => Math.max(1, ...props.bars.map((b) => b.minor)));
const best = computed(() => props.bars.findIndex((b) => b.minor === max.value));
const shown = computed(() => at.value ?? (best.value >= 0 ? best.value : null));
const height = (b: Bar) => ({ height: b.minor > 0 ? `${Math.max(3, (b.minor / max.value) * 100)}%` : "0" });
const some = computed(() => props.bars.some((b) => b.minor > 0));
</script>

<template>
  <figure class="om-days" :class="tone" :aria-label="label">
    <figcaption class="om-small" aria-live="polite"><template v-if="some && shown !== null"><b class="om-num">{{ rupees(bars[shown].minor) }}</b> <span class="om-muted">{{ at === null ? "best day, " : "" }}{{ dayText(bars[shown].day) }}</span></template><span v-else class="om-muted">Nothing in these days yet</span></figcaption>
    <div class="plot" @pointerleave="at = null">
      <button v-for="(b, i) in bars" :key="b.day" type="button" tabindex="-1" aria-hidden="true" :class="{ on: i === shown && some }" @pointerenter="at = i" @click="at = i"><span :style="height(b)" /></button>
    </div>
    <div class="axis om-small" aria-hidden="true"><span>{{ dayText(bars[0].day) }}</span><span>{{ dayText(bars[bars.length - 1].day) }}</span></div>
    <details class="om-small"><summary>As a table</summary>
      <table><tbody><tr v-for="b in bars.filter((x) => x.minor)" :key="b.day"><th scope="row">{{ dayText(b.day) }}</th><td class="om-num">{{ rupees(b.minor) }}</td></tr></tbody></table>
    </details>
  </figure>
</template>
