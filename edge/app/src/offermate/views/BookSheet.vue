<script setup lang="ts">
// One departure, room, show, table or ride: every site that sells it, how the price is made, how it can be paid, and what
// the site says about cancelling. "Book it" hands it to the agents, who then offer the same ways to pay as for goods.
import { computed, ref } from "vue";
import { ExternalLink, Info, Sparkles, Tag } from "@lucide/vue";
import { landed } from "../best";
import { noPartner, selfOnly, whenText } from "../bookings";
import { alone, visit } from "../buying";
import type { Choice } from "../concierge";
import { useAction, useApp } from "../context";
import type { Booked, CardRef } from "../model";
import { bankCard, discount, rupees } from "../money";
import { storeName } from "../stores";
import Sheet from "../ui/Sheet.vue";
import StoreMark from "../ui/StoreMark.vue";
import Ways from "../ui/Ways.vue";

const props = defineProps<{ choice: Choice; cards: CardRef[] }>();
const emit = defineEmits<{ close: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const picked = ref(props.choice.ways[0].product.id);
const way = computed(() => props.choice.ways.find((w) => w.product.id === picked.value) ?? props.choice.ways[0]);
const b = computed(() => way.value.product.booking as Booked);
const plain = computed(() => app.catalog.value?.products.find((p) => p.id === way.value.product.id));
const banks = computed(() => props.cards.map((c) => c.bank));
const self = computed(() => selfOnly(b.value));
const site = computed(() => app.catalog.value?.stores.find((s) => s.id === way.value.product.store));
/** A site whose checkout the agents can't use: the person books there. */
const there = computed(() => self.value || !(site.value?.ucp || site.value?.agentPays) );
const mine = computed(() => alone(way.value, app.catalog.value!, banks.value));
const without = computed(() => noPartner(b.value, Date.now()));
const helps = computed(() => (app.catalog.value?.offers ?? []).filter((o) => o.store === way.value.product.store && !banks.value.includes(o.bank) && discount(o, way.value.product.listMinor) > 0)
  .sort((x, y) => discount(y, way.value.product.listMinor) - discount(x, way.value.product.listMinor))[0]);
function book() {
  emit("close");
  app.ask({ productId: way.value.product.id, date: b.value.date, people: b.value.people, ...(b.value.nights && { nights: b.value.nights }) });
}
</script>

<template>
  <Sheet :label="plain?.name ?? 'Booking'" @close="emit('close')">
    <h2 class="om-h2">{{ plain?.name }}</h2>
    <p class="om-small om-muted mt-4 mb-4">{{ whenText(b) }}</p>
    <p class="om-small mt-4">{{ b.detail }}</p>

    <h3 class="om-h3 mt-16 mb-8">{{ choice.ways.length > 1 ? `Compared at ${choice.ways.length} sites` : "Where" }}</h3>
    <div class="om-stack" role="radiogroup" aria-label="Site">
      <button v-for="w in choice.ways" :key="w.product.id" type="button" class="om-option" role="radio" :aria-checked="w === way" @click="picked = w.product.id">
        <StoreMark :store="w.product.store" /><span class="u-grow u-min0"><b>{{ storeName(w.product.store) }}</b><br /><span class="om-small om-muted">{{ w.offer ? `${w.offer.bank} offer` : "No offer counted" }}{{ w.coupon ? `, code ${w.coupon.code}` : "" }}</span></span>
        <b class="om-num">{{ rupees(landed(w)) }}</b>
      </button>
    </div>

    <div class="om-card mt-16">
      <div class="om-kv"><span>Price at {{ storeName(way.product.store) }}</span><span>{{ rupees(way.product.listMinor) }}</span></div>
      <div v-if="way.coupon" class="om-kv"><span class="om-row gap-8"><Tag :size="16" class="u-brand" />Coupon {{ way.coupon.code }}</span><span class="good">−{{ rupees(way.couponMinor) }}</span></div>
      <div v-if="way.offer" class="om-kv"><span class="om-row gap-8"><Sparkles :size="16" class="u-brand" />{{ way.offer.bank }} offer</span><span class="good">−{{ rupees(way.saveMinor - way.couponMinor) }}</span></div>
      <div class="om-kv total"><span>{{ way.how === "partner" ? "You pay at most" : "You pay" }}</span><span>{{ rupees(landed(way)) }}</span></div>
    </div>
    <p v-if="b.refund" class="om-hint om-row gap-8 mt-8 mb-0"><Info :size="15" class="u-none" />{{ b.refund }}.<template v-if="way.how === 'partner'"> Once a partner has booked it, it can't be changed.</template></p>

    <template v-if="there">
      <p class="om-strip warn mt-16"><Info :size="20" /><span class="om-small">{{ self ? "Train tickets need your own railway account and its code, so you make the booking. Your agents found the best place and the card to use." : `${storeName(way.product.store)} only compares prices and sends you on to book, so your agents can't pay there.` }}</span></p>
      <p v-if="helps" class="om-hint mt-8">With the {{ bankCard(helps.bank) }} it would be {{ rupees(way.product.listMinor - discount(helps, way.product.listMinor)) }}.</p>
      <button type="button" class="om-btn mt-12" :disabled="busy" @click="run(() => visit(app, { product: way.product }))"><ExternalLink :size="18" />Book it at {{ storeName(way.product.store) }}, {{ rupees(mine) }}</button>
    </template>
    <template v-else>
      <Ways :cards="cards" :list-minor="way.product.listMinor" :without="without" :helps="helps" />
      <button type="button" class="om-btn mt-16" @click="book"><Sparkles :size="18" />Book it for me</button>
      <button type="button" class="om-btn ghost mt-4" :disabled="busy" @click="run(() => visit(app, { product: way.product }))">Book it myself, {{ rupees(mine) }}</button>
    </template>
    <p v-if="error" class="om-error" role="alert">{{ error }}</p>
  </Sheet>
</template>
