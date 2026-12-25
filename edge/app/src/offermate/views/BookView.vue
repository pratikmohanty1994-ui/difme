<script setup lang="ts">
// The concierge: flights, trains, buses, hotels, movies, tables and cabs, each compared across the sites that sell it with
// every coupon and card offer counted (ADR-047). Picking one opens it; booking goes through the agents like any purchase.
import { computed, onMounted, reactive, ref } from "vue";
import { ArrowRight, ArrowUpDown, ChevronLeft, Minus, Plus, SearchX, Star } from "@lucide/vue";
import { arrives, MAX_NIGHTS, MAX_PEOPLE, noPartner, takes, type Wish } from "../bookings";
import { choices, cities, kindOfBooking, KINDS, travels, type Choice, type Kind, type Order } from "../concierge";
import { useApp } from "../context";
import { DAY_MS, istDay } from "../dates";
import { landed } from "../best";
import type { CardRef } from "../model";
import { bankCard, rupees } from "../money";
import { storeName } from "../stores";
import ProductArt from "../ui/ProductArt.vue";
import StoreMark from "../ui/StoreMark.vue";
import BookSheet from "./BookSheet.vue";
import TripPlan from "./TripPlan.vue";

const props = defineProps<{ wish: Wish }>();
const emit = defineEmits<{ back: [] }>();
const app = useApp();
const cards = ref<CardRef[]>([]);
onMounted(async () => { cards.value = await app.api.cards().catch(() => []); });
const banks = computed(() => cards.value.map((c) => c.bank));

const now = Date.now();
const today = istDay(now);
const dayAt = (n: number) => istDay(now + n * DAY_MS);
const toSaturday = (6 - new Date(`${today}T00:00:00Z`).getUTCDay() + 7) % 7;
const DAYS: [string, string][] = [["Today", today], ["Tomorrow", dayAt(1)], ...(toSaturday > 1 ? [["Saturday", dayAt(toSaturday)] as [string, string]] : [])];
const kind = ref<Kind>(props.wish.sort);
const all = computed(() => cities(app.catalog.value));
const first = all.value[0] ?? "", second = all.value[1] ?? "";
const to = props.wish.to ?? (travels(kind.value) ? (props.wish.from === second ? first : second) : first);
const want = reactive({
  from: props.wish.from ?? (to === first ? second : first), to,
  date: props.wish.date ?? dayAt(1), people: props.wish.people ?? (kind.value === "flight" || kind.value === "train" || kind.value === "bus" ? 1 : 2), nights: props.wish.nights ?? 2,
});
const by = ref<Order>("price");
const BY: [Order, string][] = [["price", "Cheapest"], ["time", "Earliest"], ["rating", "Best rated"]];
const results = computed<Choice[]>(() => (app.catalog.value && kind.value !== "trip" && want.date ? choices(app.catalog.value, banks.value, kind.value, { sort: kind.value, ...want }, by.value) : []));
const open = ref<string | null>(null);
const shown = computed(() => results.value.find((r) => r.key === open.value));
const title = computed(() => kindOfBooking(kind.value).title);
const example = computed(() => app.catalog.value?.sample);

function swap() {
  [want.from, want.to] = [want.to, want.from];
}
function pick(which: "from" | "to", city: string) {
  if (travels(kind.value) && city === want[which === "from" ? "to" : "from"]) swap();
  else want[which] = city;
}
const value = (e: Event) => (e.target as HTMLSelectElement).value;
const says = (w: Choice["ways"][number]) => (w.how === "own" ? `with your ${bankCard(w.offer!.bank)}` : w.how === "partner" ? `with a partner's ${bankCard(w.offer!.bank)}` : w.coupon ? `with code ${w.coupon.code}` : "no offer needed");
</script>

<template>
  <main class="om-page">
    <button class="om-back" type="button" @click="emit('back')"><ChevronLeft :size="20" />Back</button>
    <header class="mt-8 mb-12"><h1 class="om-h1 u-f26 m-0">{{ title }}</h1><span class="om-small om-muted">Compared across the sites, with every card offer counted</span></header>
    <div class="om-scroll-x inset" role="group" aria-label="What to book">
      <button v-for="k in KINDS" :key="k.id" type="button" class="om-chip om-row gap-6" :aria-pressed="kind === k.id" @click="kind = k.id"><component :is="k.icon" :size="16" />{{ k.name }}</button>
    </div>

    <section class="om-card mt-4" aria-label="When and where">
      <div v-if="travels(kind)" class="om-legs">
        <div class="om-field mb-0"><label for="om-bk-from">From</label><select id="om-bk-from" class="om-input" :value="want.from" @change="pick('from', value($event))"><option v-for="c in all" :key="c">{{ c }}</option></select></div>
        <button type="button" class="om-icon-btn" aria-label="Swap" @click="swap"><ArrowUpDown :size="18" /></button>
        <div class="om-field mb-0"><label for="om-bk-to">To</label><select id="om-bk-to" class="om-input" :value="want.to" @change="pick('to', value($event))"><option v-for="c in all" :key="c">{{ c }}</option></select></div>
      </div>
      <div v-else class="om-field mb-0"><label for="om-bk-city">City</label><select id="om-bk-city" class="om-input" :value="want.to" @change="pick('to', value($event))"><option v-for="c in all" :key="c">{{ c }}</option></select></div>
      <div class="om-row gap-8 mt-14 u-wrap">
        <button v-for="[name, d] in DAYS" :key="d" type="button" class="om-chip" :aria-pressed="want.date === d" @click="want.date = d">{{ name }}</button>
      </div>
      <div class="om-grid2 mt-14">
        <div class="om-field mb-0"><label for="om-bk-date">Day</label><input id="om-bk-date" v-model="want.date" class="om-input" type="date" :min="today" :max="dayAt(330)" /></div>
        <div class="om-field mb-0"><span class="om-label">People</span>
          <div class="om-count-in" role="group" aria-label="People"><button type="button" aria-label="Fewer people" :disabled="want.people <= 1" @click="want.people--"><Minus :size="16" /></button><b>{{ want.people }}</b><button type="button" aria-label="More people" :disabled="want.people >= MAX_PEOPLE" @click="want.people++"><Plus :size="16" /></button></div></div>
        <div v-if="kind === 'stay' || kind === 'trip'" class="om-field mb-0"><span class="om-label">Nights</span>
          <div class="om-count-in" role="group" aria-label="Nights"><button type="button" aria-label="Fewer nights" :disabled="want.nights <= 1" @click="want.nights--"><Minus :size="16" /></button><b>{{ want.nights }}</b><button type="button" aria-label="More nights" :disabled="want.nights >= MAX_NIGHTS" @click="want.nights++"><Plus :size="16" /></button></div></div>
      </div>
    </section>

    <TripPlan v-if="kind === 'trip'" :want="want" :cards="cards" />
    <template v-else>
      <div class="om-row gap-8 mt-16 mb-12" role="group" aria-label="Sort"><button v-for="[id, name] in BY" :key="id" type="button" class="om-chip" :aria-pressed="by === id" @click="by = id">{{ name }}</button></div>
      <div v-if="results.length" class="om-stack">
        <button v-for="r in results" :key="r.key" type="button" class="om-card tap om-trip" @click="open = r.key">
          <span class="om-row gap-12">
            <ProductArt :kind="r.ways[0].product.kind" small />
            <span class="u-grow u-min0">
              <span v-if="r.ways[0].product.booking!.from" class="om-row gap-8"><b class="u-f18 om-num">{{ r.ways[0].product.booking!.time }}</b><ArrowRight :size="15" class="om-muted" /><b class="u-f18 om-num">{{ arrives(r.ways[0].product.booking!) }}</b><span class="om-small om-muted">{{ takes(r.ways[0].product.booking!.minutes!) }}</span></span>
              <b v-else>{{ app.catalog.value!.products.find((p) => p.id === r.ways[0].product.id)?.name }}</b>
              <br v-if="!r.ways[0].product.booking!.from" /><span class="om-small om-muted"><template v-if="kind === 'movie' || kind === 'dining' || kind === 'ride'">{{ r.ways[0].product.booking!.time }} · </template>{{ r.ways[0].product.booking!.detail }}</span>
            </span>
            <span v-if="r.ways[0].product.rating" class="om-row gap-4 om-small"><Star :size="13" class="u-star" />{{ r.ways[0].product.rating }}</span>
          </span>
          <span class="om-row between mt-12 foot">
            <span class="om-row gap-6 om-small u-min0"><StoreMark :store="r.ways[0].product.store" class="xs" /><span class="u-min0"><b>{{ storeName(r.ways[0].product.store) }}</b><template v-if="r.ways.length > 1">, best of {{ r.ways.length }} sites</template><br /><span class="om-muted">{{ says(r.ways[0]) }}</span></span></span>
            <span class="u-right"><s v-if="r.ways[0].saveMinor" class="om-small om-muted om-num">{{ rupees(r.ways[0].product.listMinor) }}</s><br v-if="r.ways[0].saveMinor" /><b class="u-f18 om-num">{{ rupees(landed(r.ways[0])) }}</b></span>
          </span>
        </button>
      </div>
      <div v-else class="om-card om-empty"><span class="ring"><SearchX :size="26" /></span><b>Nothing to book for this</b><p class="om-small om-muted mt-4">{{ kind === "bus" ? "No bus runs this far, or the day has gone. Try a train or a flight." : "Try another day or city." }}</p></div>
      <p v-if="results.length && kind !== 'train' && noPartner(results[0].ways[0].product.booking as never, now)" class="om-hint">{{ noPartner(results[0].ways[0].product.booking as never, now) }} So these prices use your own cards only.</p>
    </template>
    <p v-if="example" class="om-hint"><span class="om-pill">Example</span> Made-up times and prices, to try the whole flow. No seat, room or table is really booked.</p>

    <BookSheet v-if="shown" :choice="shown" :cards="cards" @close="open = null" />
  </main>
</template>
