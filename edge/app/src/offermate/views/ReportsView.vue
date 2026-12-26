<script setup lang="ts">
// Reports, in the same two books as the mandates: what the agents spent and saved for the person, and what the person's
// cards earned buying for others. Worked out on the phone; the statement is a file the person keeps.
import { computed, onMounted, ref } from "vue";
import { isTauri } from "@tauri-apps/api/core";
import { ChevronLeft, Download } from "@lucide/vue";
import { useAction, useApp } from "../context";
import { istDay } from "../dates";
import type { AllowanceRecord, Order, Partner } from "../model";
import { rupees } from "../money";
import { earnedByDay, earnedPct, earnStatement, exampleMonth, ownReport, ownStatement, sum } from "../reports";
import { storeName } from "../stores";
import DayBars from "../ui/DayBars.vue";
import StoreMark from "../ui/StoreMark.vue";
import { PARTNER_STATE } from "./mandateState";

const props = defineProps<{ book: "own" | "others" }>();
const emit = defineEmits<{ back: [] }>();
const app = useApp();
const { error, run } = useAction();
const book = ref(props.book);
const days = ref(30);
const orders = ref<Order[] | null>(null);
const records = ref<AllowanceRecord[]>([]);
const partner = ref<Partner | null>(null);
const example = ref(false);
onMounted(() => run(async () => {
  const [o, r, p] = await Promise.all([app.api.orders(), app.api.allowances(), app.api.partner()]);
  records.value = r;
  partner.value = p;
  orders.value = o;
}));

const own = computed(() => ownReport(orders.value ?? [], days.value));
const spent = computed(() => sum(own.value.spent));
const saved = computed(() => sum(own.value.saved));
const measure = ref<"saved" | "spent">("saved");
const mandates = computed(() => partner.value?.mandates ?? []);
const live = computed(() => mandates.value.filter((m) => m.status !== "REVOKED"));
const made = computed(() => { const m = exampleMonth(); return { ...m, earned: m.earned.slice(-days.value) }; });
const earned = computed(() => (example.value ? made.value.earned : earnedByDay(mandates.value, days.value)));
const total = computed(() => sum(earned.value));
const used = computed(() => live.value.reduce((s, m) => s + m.budgetTotalMinor - m.budgetLeftMinor, 0));
const ready = computed(() => live.value.reduce((s, m) => s + (m.status === "ACTIVE" ? m.budgetLeftMinor : 0), 0));
const deposit = computed(() => live.value.reduce((s, m) => s + m.depositHeldMinor, 0));
const width = (part: number, whole: number) => ({ width: `${whole ? Math.round((part / whole) * 100) : 0}%` });

/** The statement as a file; on the phone it goes to the clipboard, to paste into a sheet or a message. */
async function statement() {
  const text = book.value === "own" ? ownStatement(records.value, orders.value ?? []) : earnStatement(mandates.value);
  if (isTauri()) {
    await run(() => navigator.clipboard.writeText(text));
    if (!error.value) app.toast("Copied. Paste it into a sheet or a message.");
    return;
  }
  const url = URL.createObjectURL(new Blob([text], { type: "text/csv" })), a = document.createElement("a");
  Object.assign(a, { href: url, download: `offermate-${book.value === "own" ? "spending" : "earnings"}-${istDay(Date.now())}.csv` }).click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
</script>

<template>
  <main class="om-page">
    <button type="button" class="om-back" @click="emit('back')"><ChevronLeft :size="18" />Back</button>
    <header class="om-row between mt-8 mb-16"><div><h1 class="om-h1 u-f26 m-0">Reports</h1><span class="om-small om-muted">What your agents did with your money</span></div>
      <button type="button" class="om-btn small alt fit" :disabled="!orders" @click="statement"><Download :size="16" />Statement</button></header>
    <div class="om-seg" role="tablist" aria-label="Whose purchases">
      <button type="button" role="tab" :aria-selected="book === 'own'" @click="book = 'own'">For myself</button>
      <button type="button" role="tab" :aria-selected="book === 'others'" @click="book = 'others'">For other shoppers</button>
    </div>
    <div class="om-row gap-8 mb-16" role="group" aria-label="How far back"><button v-for="d in [7, 30]" :key="d" type="button" class="om-chip" :aria-pressed="days === d" @click="days = d">{{ d }} days</button></div>
    <p v-if="error" class="om-error" role="alert">{{ error }}</p>
    <div v-if="!orders || !partner" class="om-stack" aria-busy="true"><div class="om-skel h-200" /><div class="om-skel h-110" /></div>

    <div v-else-if="book === 'own'" role="tabpanel" aria-label="For myself">
      <div class="om-card">
        <div class="om-grid3">
          <div class="om-stat"><span class="k">Spent</span><span class="v">{{ rupees(spent) }}</span></div>
          <div class="om-stat"><span class="k">Saved</span><span class="v">{{ rupees(saved) }}</span></div>
          <div class="om-stat"><span class="k">Orders</span><span class="v">{{ own.orders.length }}</span></div>
        </div>
        <p v-if="spent + saved" class="om-small mt-12 mb-0">Without your agents this would have cost {{ rupees(spent + saved) }}. You kept {{ Math.round((saved / (spent + saved)) * 100) }}%.</p>
      </div>
      <div class="om-card mt-12">
        <div class="om-row gap-8 mb-12" role="group" aria-label="Show"><button type="button" class="om-chip" :aria-pressed="measure === 'saved'" @click="measure = 'saved'">Saved a day</button><button type="button" class="om-chip" :aria-pressed="measure === 'spent'" @click="measure = 'spent'">Spent a day</button></div>
        <DayBars :bars="own[measure]" :label="measure === 'saved' ? 'Saved each day' : 'Spent each day'" :tone="measure === 'saved' ? 'good' : undefined" />
      </div>
      <section v-if="own.stores.length" class="om-section" aria-label="Where it went">
        <h2 class="om-h3 mb-12">Where it went</h2>
        <div class="om-card om-list pt-4 pb-4">
          <div v-for="s in own.stores" :key="s.store" class="om-li"><StoreMark :store="s.store" /><span class="grow u-min0"><span class="om-row between"><b>{{ storeName(s.store) }}</b><b class="om-num">{{ rupees(s.spentMinor) }}</b></span>
            <span class="om-progress thin" aria-hidden="true"><span :style="width(s.spentMinor, own.stores[0].spentMinor)" /></span>
            <span class="om-small om-muted">{{ s.orders }} {{ s.orders === 1 ? "order" : "orders" }} · saved {{ rupees(s.savedMinor) }}</span></span></div>
        </div>
      </section>
      <section v-if="records.length" class="om-section" aria-label="Each mandate">
        <div class="om-section-head"><h2 class="om-h3">Each mandate</h2><button type="button" class="om-link" @click="app.openMandates()">Manage</button></div>
        <div class="om-card om-list pt-4 pb-4">
          <div v-for="r in records" :key="r.allowance.mandateId" class="om-li"><span class="grow"><span class="om-row between"><b>{{ rupees(r.totalUsedMinor) }} used</b><span class="om-small om-muted">of {{ rupees(r.totalMaxMinor) }}</span></span>
            <span class="om-progress thin" role="img" :aria-label="`${rupees(r.totalUsedMinor)} of ${rupees(r.totalMaxMinor)}`"><span :style="width(r.totalUsedMinor, r.totalMaxMinor)" /></span>
            <span class="om-small om-muted">{{ r.purchases.length }} {{ r.purchases.length === 1 ? "purchase" : "purchases" }}, since {{ new Date(r.signedAtMs).toLocaleDateString("en-IN", { day: "numeric", month: "short" }) }}</span></span></div>
        </div>
      </section>
    </div>

    <div v-else role="tabpanel" aria-label="For other shoppers">
      <div class="om-card">
        <div class="om-row between"><span class="om-small om-muted">Earned in {{ days }} days</span><span v-if="example" class="om-pill warn">Example</span></div>
        <div class="om-price mt-4">{{ rupees(total) }}</div>
        <DayBars class="mt-12" :bars="earned" label="Earned each day" tone="good" />
        <button v-if="app.api.demo" type="button" class="om-link mt-8" @click="example = !example">{{ example ? "Show my own" : "Show an example month" }}</button>
      </div>
      <div v-if="live.length" class="om-card mt-12">
        <h2 class="om-h3 mb-12">Your money right now</h2>
        <div class="om-progress" role="img" :aria-label="`${rupees(used)} in orders, ${rupees(ready)} ready`"><span :style="width(used, used + ready)" /></div>
        <div class="om-grid3 mt-12">
          <div class="om-stat"><span class="v">{{ rupees(used) }}</span><span class="k">in orders now</span></div>
          <div class="om-stat"><span class="v">{{ rupees(ready) }}</span><span class="k">ready to use</span></div>
          <div class="om-stat"><span class="v">{{ rupees(deposit) }}</span><span class="k">deposit held</span></div>
        </div>
        <p class="om-hint mt-12 mb-0">What you spend on an order comes back with your earning after delivery and the 7-day window; for a recharge or a bill, a day after the biller confirms it.</p>
      </div>
      <section v-if="mandates.length" class="om-section" aria-label="Each card budget">
        <div class="om-section-head"><h2 class="om-h3">Each card budget</h2><button type="button" class="om-link" @click="app.openMandates()">Manage</button></div>
        <div class="om-stack">
          <div v-for="m in mandates" :key="m.mandateId" class="om-card">
            <div class="om-row between mb-12"><b>{{ m.card.bank }} •• {{ m.card.last4 }}</b><span class="om-pill" :class="PARTNER_STATE[m.status].tone">{{ PARTNER_STATE[m.status].label }}</span></div>
            <div class="om-grid3">
              <div class="om-stat"><span class="v">{{ rupees(m.yieldEarnedMinor) }}</span><span class="k">earned</span></div>
              <div class="om-stat"><span class="v">{{ earnedPct(m) }}%</span><span class="k">of its {{ rupees(m.budgetTotalMinor) }}</span></div>
              <div class="om-stat"><span class="v">{{ m.awards ? rupees(Math.round(m.yieldEarnedMinor / m.awards / 100) * 100) : "–" }}</span><span class="k">an order, {{ m.awards }} won</span></div>
            </div>
          </div>
        </div>
      </section>
      <div v-else-if="!example" class="om-card om-empty mt-12"><b>No card budget yet</b><p class="om-small om-muted mt-4">Set one and see here what each card earns, day by day.</p><button type="button" class="om-btn small fit" @click="app.go('partner')">See how it works</button></div>
      <p class="om-hint mt-16">Earnings may be taxable. The statement lists every order with its date, for you or your accountant.</p>
    </div>
  </main>
</template>
