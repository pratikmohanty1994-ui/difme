<script setup lang="ts">
// The limits a budget may also have, each optional: stores, kinds of product, products, the least for one order, rating,
// how often, and from when. Left empty, there is no such limit.
import { computed, ref } from "vue";
import type { BudgetRules, Catalog } from "../model";
import { parseRupees } from "../money";
import { kinds, OFTEN } from "../budgetRules";

const props = defineProps<{ catalog: Catalog | null }>();
const rules = defineModel<BudgetRules>({ required: true });
function set<K extends keyof BudgetRules>(key: K, value: BudgetRules[K] | undefined) {
  const next = { ...rules.value };
  if (value === undefined || (Array.isArray(value) && !value.length)) delete next[key];
  else next[key] = value;
  rules.value = next;
}
const flip = (key: "stores" | "categories", v: string) => {
  const on = rules.value[key] ?? [];
  set(key, on.includes(v) ? on.filter((x) => x !== v) : [...on, v]);
};
const categories = computed(() => kinds(props.catalog));
const goods = ref(rules.value.goods?.join(", ") ?? "");
const least = ref(rules.value.minOrderMinor ? (rules.value.minOrderMinor / 100).toLocaleString("en-IN") : "");
const RATINGS = [undefined, 35, 40, 45] as const;
const ratings = computed(() => (RATINGS.includes(rules.value.minRatingTenths as never) ? [...RATINGS] : [...RATINGS, rules.value.minRatingTenths]));
const times = ref(String(rules.value.often?.purchases ?? 1));
const every = (e: keyof typeof OFTEN | undefined) => set("often", e && { every: e, purchases: Number(times.value) || 0 });
const pad = (n: number) => String(n).padStart(2, "0");
const start = computed(() => {
  const d = rules.value.startsAtMs === undefined ? null : new Date(rules.value.startsAtMs);
  return d ? `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}` : "";
});
const starts = (v: string) => set("startsAtMs", v ? new Date(`${v}T00:00:00`).getTime() : undefined);
const text = (e: Event) => (e.target as HTMLInputElement).value;
</script>

<template>
  <div>
    <p id="om-al-stores" class="om-label mt-12 mb-6" tabindex="-1">Only from these stores <span class="om-muted">(none chosen: any store)</span></p>
    <div class="om-shelf" role="group" aria-label="Only from these stores">
      <button v-for="s in catalog?.stores ?? []" :key="s.id" type="button" class="om-chip" :aria-pressed="!!rules.stores?.includes(s.id)" @click="flip('stores', s.id)">{{ s.name }}</button>
    </div>
    <p id="om-al-categories" class="om-label mt-12 mb-6" tabindex="-1">Only these kinds of product <span class="om-muted">(none chosen: any)</span></p>
    <div class="om-shelf" role="group" aria-label="Only these kinds of product">
      <button v-for="k in categories" :key="k" type="button" class="om-chip" :aria-pressed="!!rules.categories?.includes(k)" @click="flip('categories', k)">{{ k }}</button>
    </div>
    <div class="om-field mt-12">
      <label for="om-al-goods">Only products named (with commas between)</label>
      <input id="om-al-goods" v-model="goods" class="om-input" autocomplete="off" maxlength="300" placeholder="Any product" @input="set('goods', [...new Set(goods.split(',').map((g) => g.trim()).filter(Boolean))])" />
    </div>
    <div class="om-field">
      <label for="om-al-least">One order, at least (₹)</label>
      <input id="om-al-least" v-model="least" class="om-input" inputmode="decimal" autocomplete="off" placeholder="No minimum" @input="set('minOrderMinor', least.trim() ? parseRupees(least) ?? 0 : undefined)" />
    </div>
    <p id="om-al-rating" class="om-label mb-6" tabindex="-1">Rated at least</p>
    <div class="om-seg" role="radiogroup" aria-label="Rated at least">
      <button v-for="t in ratings" :key="t ?? 0" type="button" role="radio" :aria-checked="rules.minRatingTenths === t" :aria-selected="rules.minRatingTenths === t" @click="set('minRatingTenths', t)">{{ t ? `${t / 10}★` : "Any" }}</button>
    </div>
    <p id="om-al-often" class="om-label mb-6" tabindex="-1">How often, at most</p>
    <div class="om-seg" role="radiogroup" aria-label="How often, at most">
      <button type="button" role="radio" :aria-checked="!rules.often" :aria-selected="!rules.often" @click="every(undefined)">No limit</button>
      <button v-for="(_, e) in OFTEN" :key="e" type="button" role="radio" :aria-checked="rules.often?.every === e" :aria-selected="rules.often?.every === e" @click="every(e)">{{ { DAY: "Daily", WEEK: "Weekly", MONTH: "Monthly" }[e] }}</button>
    </div>
    <div v-if="rules.often" class="om-field">
      <label for="om-al-times">Purchases {{ OFTEN[rules.often.every] }}</label>
      <input id="om-al-times" v-model="times" class="om-input" inputmode="numeric" autocomplete="off" maxlength="3" @input="every(rules.often.every)" />
    </div>
    <div class="om-field">
      <label for="om-al-start">Starts on <span class="om-muted">(empty: right away)</span></label>
      <input id="om-al-start" class="om-input" type="date" :value="start" @change="starts(text($event))" />
    </div>
  </div>
</template>
