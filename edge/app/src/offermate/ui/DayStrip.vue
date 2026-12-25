<script setup lang="ts">
// A day, one tap away: the next two weeks in a row, and a month to page through for anything later.
import { computed, ref } from "vue";
import { CalendarDays, ChevronLeft, ChevronRight } from "@lucide/vue";
import Sheet from "./Sheet.vue";

/** Days are yyyy-MM-dd, as in dates.ts. */
const props = defineProps<{ first: string; last: string }>();
const day = defineModel<string>({ required: true });
const AHEAD = 14;
const at = (d: string) => new Date(`${d}T00:00:00Z`);
const text = (d: Date, o: Intl.DateTimeFormatOptions) => d.toLocaleDateString("en-IN", { ...o, timeZone: "UTC" });
const plus = (d: string, n: number) => new Date(at(d).getTime() + n * 86_400_000).toISOString().slice(0, 10);
const row = computed(() => {
  const next = Array.from({ length: AHEAD }, (_, i) => plus(props.first, i));
  return next.includes(day.value) ? next : [day.value, ...next];
});
const name = (d: string) => (d === props.first ? "Today" : d === plus(props.first, 1) ? "Tomorrow" : text(at(d), { weekday: "short" }));
const full = (d: string) => text(at(d), { weekday: "long", day: "numeric", month: "long", year: "numeric" });

const open = ref(false);
const month = ref(day.value.slice(0, 7));
const cells = computed(() => {
  const from = `${month.value}-01`, [y, m] = month.value.split("-").map(Number);
  return { blank: at(from).getUTCDay(), days: Array.from({ length: new Date(Date.UTC(y, m, 0)).getUTCDate() }, (_, i) => plus(from, i)) };
});
const turn = (by: number) => { const [y, m] = month.value.split("-").map(Number); month.value = new Date(Date.UTC(y, m - 1 + by, 1)).toISOString().slice(0, 7); };
const show = () => { month.value = day.value.slice(0, 7); open.value = true; };
const pick = (d: string) => { day.value = d; open.value = false; };
</script>

<template>
  <div class="om-scroll-x om-daystrip" role="group" aria-label="Day">
    <button v-for="d in row" :key="d" type="button" :aria-pressed="d === day" :aria-label="full(d)" @click="day = d"><span>{{ name(d) }}</span><b>{{ Number(d.slice(8)) }}</b><span>{{ text(at(d), { month: "short" }) }}</span></button>
    <button type="button" @click="show"><CalendarDays :size="20" /><span>Later</span></button>
  </div>
  <Sheet v-if="open" label="Pick a day" @close="open = false">
    <h2 class="om-h2 mb-8">Pick a day</h2>
    <div class="om-row between mb-8">
      <button type="button" class="om-icon-btn" aria-label="Month before" :disabled="month <= first.slice(0, 7)" @click="turn(-1)"><ChevronLeft :size="20" /></button>
      <b>{{ text(at(`${month}-01`), { month: "long", year: "numeric" }) }}</b>
      <button type="button" class="om-icon-btn" aria-label="Month after" :disabled="month >= last.slice(0, 7)" @click="turn(1)"><ChevronRight :size="20" /></button>
    </div>
    <div class="om-cal">
      <span v-for="(w, i) in ['S', 'M', 'T', 'W', 'T', 'F', 'S']" :key="i" aria-hidden="true">{{ w }}</span>
      <i v-for="n in cells.blank" :key="`b${n}`" />
      <button v-for="d in cells.days" :key="d" type="button" :disabled="d < first || d > last" :aria-pressed="d === day" :aria-label="full(d)" @click="pick(d)">{{ Number(d.slice(8)) }}</button>
    </div>
  </Sheet>
</template>
