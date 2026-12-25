<script setup lang="ts">
// One mandate in full: its history, what was bought under it, every limit in it, and its reference.
import { computed } from "vue";
import { Check, ChevronRight } from "@lucide/vue";
import { useApp } from "../context";
import { day, daysLeft, often, stars } from "../budgetRules";
import type { AllowanceRecord, CardRef, Mandate } from "../model";
import { DAY_MS } from "../dates";
import { rupees } from "../money";
import Sheet from "../ui/Sheet.vue";
import NetworkFields from "./NetworkFields.vue";
import { areaName } from "../areas";
import LifeLine from "../ui/LifeLine.vue";
import { EVENT, ownState, PARTNER_STATE, partnerLife } from "./mandateState";

const props = defineProps<{ record?: AllowanceRecord; partner?: Mandate; cards: CardRef[] }>();
const emit = defineEmits<{ close: [] }>();
const app = useApp();
const now = Date.now();
const a = computed(() => props.record?.allowance);
const state = computed(() => (a.value ? ownState(a.value, Date.now()) : PARTNER_STATE[props.partner!.status]));
const card = computed(() => props.partner?.card ?? props.cards.find((c) => c.ref === a.value?.budget?.cardRef));
const storeName = (id: string) => app.catalog.value?.stores.find((s) => s.id === id)?.name ?? id;
const when = (ms: number) => new Date(ms).toLocaleString("en-IN", { day: "numeric", month: "short", year: "numeric", hour: "numeric", minute: "2-digit" });
const pct = (p: number) => `${p}%`;
const limits = computed<[string, string][]>(() => {
  if (props.partner) {
    const m = props.partner;
    return [["In all, at most", rupees(m.budgetTotalMinor)], ["One order, at most", rupees(m.maxPerOrderMinor)], ["Earns at least", pct(m.minYieldPct)], ["Earns from", m.areas ? m.areas.map(areaName).join(", ") : "Every area"], ["Lasts", `${m.validityDays} ${m.validityDays === 1 ? "day" : "days"}`],
      ["Deposit held", rupees(m.depositHeldMinor)], ["Orders won", String(m.awards)], ["Earned", rupees(m.yieldEarnedMinor)]];
  }
  const v = a.value!, b = v.budget, r = b?.rules ?? {};
  return [["One order, at most", rupees(v.perOrderMaxMinor)], ["One month, at most", rupees(v.monthlyMaxMinor)], ["Until it ends, at most", rupees(props.record!.totalMaxMinor)],
    ["Saves at least", b ? rupees(b.minSaveMinor) : "You decide each time"], ["Stores", r.stores?.map(storeName).join(", ") ?? "Any store"], ["Kinds of product", r.categories?.join(", ") ?? "Any"], ["Products", r.goods?.join(", ") ?? "Any"],
    ["One order, at least", r.minOrderMinor ? rupees(r.minOrderMinor) : "No minimum"], ["Rated at least", r.minRatingTenths ? stars(r.minRatingTenths) : "Any rating"], ["How often, at most", r.often ? often(r.often) : "No limit"],
    ["Starts", day(r.startsAtMs ?? props.record!.signedAtMs)], ["Ends", day(v.expiresAtMs)]];
});
function track(id: string) {
  emit("close");
  app.openOrder(id);
}
</script>

<template>
  <Sheet label="Mandate details" @close="emit('close')">
    <div class="om-row gap-8 mb-6"><h2 class="om-h2">{{ partner ? "Buying for other shoppers" : "Your own shopping" }}</h2></div>
    <div class="om-row gap-8 mb-16"><span class="om-pill" :class="state.tone">{{ state.label }}</span><span v-if="card" class="om-small om-muted">{{ card.bank }} · {{ card.network }} •• {{ card.last4 }}</span></div>

    <section v-if="record" aria-label="History" class="mb-16">
      <h3 class="om-h3 mb-12">History</h3>
      <ol class="om-steps">
        <li v-for="e in record.events" :key="e.kind + e.atMs" class="done"><span class="bullet"><Check :size="15" /></span>
          <span><b>{{ EVENT[e.kind][0] }}</b><br /><span class="om-small om-muted">{{ when(e.atMs) }} · {{ EVENT[e.kind][1] }}</span></span></li>
      </ol>
    </section>

    <LifeLine v-if="partner" class="mb-16" v-bind="partnerLife(partner, now)" />
    <section v-if="partner?.history.length" aria-label="History" class="mb-16">
      <h3 class="om-h3 mb-12">History</h3>
      <ol class="om-steps">
        <li v-for="(e, i) in [...partner.history].reverse().slice(0, 20)" :key="i" class="done"><span class="bullet"><Check :size="15" /></span>
          <span class="u-grow"><b class="om-small">{{ e.text }}</b><br /><span class="om-small om-muted">{{ when(e.atMs) }}</span></span><span v-if="e.yieldMinor" class="u-good u-bold om-num">+{{ rupees(e.yieldMinor) }}</span></li>
      </ol>
    </section>

    <section v-if="record" aria-label="Bought under it" class="mb-16">
      <h3 class="om-h3 mb-6">Bought under it</h3>
      <p v-if="!record.purchases.length" class="om-small om-muted">Nothing yet.</p>
      <div v-else class="om-list">
        <button v-for="p in record.purchases" :key="p.orderId" type="button" class="om-li" @click="track(p.orderId)">
          <span class="grow"><b>{{ p.name }}</b><br /><span class="om-small om-muted">{{ storeName(p.store) }} · {{ day(p.atMs) }}</span></span><b class="om-num">{{ rupees(p.amountMinor) }}</b><ChevronRight :size="18" class="om-muted" />
        </button>
      </div>
      <div v-if="record.purchases.length" class="om-kv total"><span>Used in all</span><span>{{ rupees(record.totalUsedMinor) }}</span></div>
    </section>

    <section aria-label="Limits" class="mb-16">
      <h3 class="om-h3 mb-6">Limits</h3>
      <div v-for="[k, v] in limits" :key="k" class="om-kv"><span class="om-muted">{{ k }}</span><b class="om-right">{{ v }}</b></div>
    </section>
    <NetworkFields v-if="a?.budget && record" class="mb-12" :per-order-minor="a.perOrderMaxMinor" :per-month-minor="a.monthlyMaxMinor" :total-minor="record.totalMaxMinor" :days="daysLeft(a.expiresAtMs, record.signedAtMs)" :ends-at-ms="a.expiresAtMs"
      :rules="a.budget.rules ?? {}" :min-save-minor="a.budget.minSaveMinor" :store-name="storeName" :sample="app.catalog.value?.sample" />
    <NetworkFields v-if="partner" class="mb-12" :per-order-minor="partner.maxPerOrderMinor" :per-month-minor="null" :total-minor="partner.budgetTotalMinor" :days="partner.validityDays" :ends-at-ms="now + (partner.validityDays - partner.ageDays) * DAY_MS"
      :rules="{}" :store-name="storeName" :sample="app.catalog.value?.sample" :partner="{ areas: partner.areas, minYieldPct: partner.minYieldPct }" />
    <p class="om-hint mb-0">Mandate reference: <code class="om-ref">{{ a?.mandateId ?? partner?.mandateId }}</code></p>
  </Sheet>
</template>
