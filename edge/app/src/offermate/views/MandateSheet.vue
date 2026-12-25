<script setup lang="ts">
// The mandate factory: the partner sets what their agent may buy with their card (budget, per-order cap, the least
// yield worth bidding for, how long) and, if they like, their own rules. The exchange checks the rules and shows what
// they would decide for a sample order before the mandate goes live; the deposit is held in escrow while it runs.
import { computed, onBeforeUnmount, onMounted, reactive, ref } from "vue";
import { Plus, Trash2 } from "@lucide/vue";
import { AREAS } from "../areas";
import { startCardEnrolment, useAction, useApp } from "../context";
import type { AreaId, CardRef, CustomAction, Mandate, PartnerNotice, RuleCheck, RuleOrder } from "../model";
import { parseRupees, rupees } from "../money";
import { KEYS, sentence, toTable, type Condition, type Op } from "../rules";
import { LIMITS } from "../limits";
import { DAY_MS } from "../dates";
import Sheet from "../ui/Sheet.vue";
import NetworkFields from "./NetworkFields.vue";

const now = Date.now();
const props = defineProps<{ notice: PartnerNotice }>();
const emit = defineEmits<{ close: []; created: [m: Mandate] }>();
const app = useApp();
const { busy, error, run } = useAction();

const DEPOSIT_PCT = 5;
// The pack's mandate rules (FR-01): at least 2 % yield, 1 to 7 days, at most ₹25,000 an order.
// A 10 % offer leaves partners at most about 4.4 % (the shopper keeps half of it, OfferMate a tenth).
const YIELDS = [2, 3, 4];
const DAYS = [1, 3, 7];
const L = LIMITS.mandate;
const OPS: Op[] = ["<", "<=", ">", ">=", "="];
const ACTIONS: [CustomAction, string][] = [["REJECT", "Skip"], ["FLAG", "Flag"], ["APPROVE", "Bid"]];

const cards = ref<CardRef[] | null>(null);
const cardRef = ref<string>();
const budget = ref("1,00,000");
const perOrder = ref("25,000");
const minYield = ref(2);
const areas = ref<AreaId[]>(AREAS.map((a) => a.id));
const toggle = (id: AreaId) => { areas.value = areas.value.includes(id) ? areas.value.filter((x) => x !== id) : AREAS.map((a) => a.id).filter((x) => x === id || areas.value.includes(x)); };
const days = ref(7);
const conds = ref<Condition[]>([]);
const otherwise = ref<CustomAction>("APPROVE");
const check = ref<RuleCheck | null>(null);
const accepted = ref(false);
const sample = reactive<RuleOrder>({ amount: 23_999, yieldPct: 2.4, merchant: "flipkart", category: "mobiles", city: "pune" });

const budgetMinor = computed(() => parseRupees(budget.value));
const perOrderMinor = computed(() => parseRupees(perOrder.value));
const deposit = computed(() => (budgetMinor.value ? Math.ceil((budgetMinor.value * DEPOSIT_PCT) / 100) : 0));
const table = computed(() => (conds.value.length ? toTable(conds.value, otherwise.value) : null));
const budgetOk = computed(() => !!budgetMinor.value && budgetMinor.value >= L.budgetMin && budgetMinor.value <= L.budgetMax);
const perOrderOk = computed(() => !!perOrderMinor.value && perOrderMinor.value >= L.perOrderMin && perOrderMinor.value <= Math.min(budgetMinor.value ?? 0, L.perOrderMax));
const ok = computed(() => accepted.value && !!areas.value.length && !!cardRef.value && budgetOk.value && perOrderOk.value && !(table.value && "problems" in table.value));

async function loadCards() {
  cards.value = await app.api.cards();
  cardRef.value ??= cards.value[0]?.ref;
}
const onFocus = () => void loadCards().catch(() => undefined);
onMounted(async () => {
  await run(loadCards);
  window.addEventListener("focus", onFocus);
});
onBeforeUnmount(() => window.removeEventListener("focus", onFocus));

async function addCard() {
  const done = await run(() => startCardEnrolment(app));
  if (done) await run(loadCards);
  else if (done === false) app.toast("Finish adding the card on the page that opened, then come back.");
}

function addRule() {
  conds.value.push({ key: "amount", op: ">", value: "20000", action: "REJECT" });
  check.value = null;
}

async function preview() {
  const t = table.value;
  if (!t || "problems" in t) return;
  check.value = (await run(() => app.api.checkRules(t.table, { ...sample }))) ?? null;
}

async function create() {
  const t = table.value && "table" in table.value ? table.value.table : undefined;
  const m = await run(() => app.api.createMandate({
    cardRef: cardRef.value!, limitMinor: budgetMinor.value!, maxPerOrderMinor: perOrderMinor.value!, minYieldPct: minYield.value, validityDays: days.value, noticeVersion: props.notice.version, customRules: t, ...(areas.value.length < AREAS.length && { areas: areas.value }),
  }));
  if (m) emit("created", m);
}
</script>

<template>
  <Sheet label="Earn with a card" @close="emit('close')">
    <h2 class="om-h2 mb-6">Earn with a card</h2>
    <p class="om-hint mb-16">Your agent bids only inside these limits and buys only with this card.</p>

    <h3 class="om-h3 mb-8">Card</h3>
    <div v-if="cards === null" class="om-skel h-72" />
    <div v-else class="om-stack" role="radiogroup" aria-label="Card">
      <button v-for="c in cards" :key="c.ref" type="button" class="om-option" role="radio" :aria-checked="cardRef === c.ref" @click="cardRef = c.ref">
        <span class="om-radio" /><span class="u-grow">{{ c.bank }} · {{ c.network }} •• {{ c.last4 }}</span>
      </button>
    </div>
    <button class="om-btn ghost mt-4" type="button" :disabled="busy" @click="addCard"><Plus :size="18" />Add a card</button>

    <div class="om-section-head mt-16"><h3 class="om-h3">What to earn from</h3><button type="button" class="om-link" @click="areas = areas.length === AREAS.length ? [] : AREAS.map((a) => a.id)">{{ areas.length === AREAS.length ? "None" : "All" }}</button></div>
    <div class="om-areas" role="group" aria-label="What to earn from"><button v-for="a in AREAS" :key="a.id" type="button" class="om-chip om-row gap-6" :aria-pressed="areas.includes(a.id)" @click="toggle(a.id)"><component :is="a.icon" :size="16" />{{ a.name }}</button></div>
    <p class="om-hint mt-8" :class="{ 'om-error': !areas.length }">{{ areas.length ? "Your agent bids only for these. More areas, more chances to win." : "Pick at least one." }}</p>
    <div class="om-grid2 mt-12">
      <div class="om-field">
        <label for="om-m-budget">Budget (₹)</label>
        <input id="om-m-budget" v-model="budget" class="om-input" inputmode="decimal" autocomplete="off" />
      </div>
      <div class="om-field">
        <label for="om-m-order">Per order, at most (₹)</label>
        <input id="om-m-order" v-model="perOrder" class="om-input" inputmode="decimal" autocomplete="off" />
      </div>
    </div>
    <p v-if="budget && !budgetOk" class="om-error" role="alert">Set a budget between {{ rupees(L.budgetMin) }} and {{ rupees(L.budgetMax) }}.</p>
    <p v-else-if="perOrder && !perOrderOk" class="om-error" role="alert">Per order: {{ rupees(L.perOrderMin) }} up to {{ rupees(Math.min(budgetMinor ?? 0, L.perOrderMax)) }}.</p>
    <p class="om-label mb-6">Least you want to earn on an order</p>
    <div class="om-seg" role="tablist" aria-label="Least you want to earn">
      <button v-for="y in YIELDS" :key="y" type="button" role="tab" :aria-selected="minYield === y" @click="minYield = y">{{ y }}%</button>
    </div>
    <p class="om-label mb-6">Valid for</p>
    <div class="om-seg" role="tablist" aria-label="Valid for">
      <button v-for="d in DAYS" :key="d" type="button" role="tab" :aria-selected="days === d" @click="days = d">{{ d }} {{ d === 1 ? "day" : "days" }}</button>
    </div>
    <div class="om-card tint mb-16">
      <div class="om-kv pt-0"><span>Deposit held ({{ DEPOSIT_PCT }}%)</span><b>{{ rupees(deposit) }}</b></div>
      <p class="om-hint m-0">You get it back when this ends. A partner whose card is declined on a won order loses part of it.</p>
    </div>

    <div class="om-section-head mt-8"><h3 class="om-h3">Your rules</h3><span class="om-small om-muted">Optional, first match wins</span></div>
    <div class="om-stack">
      <div v-for="(c, i) in conds" :key="i" class="om-rule">
        <select v-model="c.key" class="om-input sm" :aria-label="`Rule ${i + 1}: what`" @change="check = null">
          <option v-for="k in KEYS" :key="k.key" :value="k.key">{{ k.label }}</option>
        </select>
        <select v-model="c.op" class="om-input sm" :aria-label="`Rule ${i + 1}: comparison`" @change="check = null">
          <option v-for="o in OPS" :key="o" :value="o">{{ o === "=" ? "is" : o }}</option>
        </select>
        <input v-model="c.value" class="om-input sm" :aria-label="`Rule ${i + 1}: value`" maxlength="40" @input="check = null" />
        <select v-model="c.action" class="om-input sm" :aria-label="`Rule ${i + 1}: then`" @change="check = null">
          <option v-for="[a, label] in ACTIONS" :key="a" :value="a">{{ label }}</option>
        </select>
        <div class="full om-row between">
          <span class="om-small om-muted">{{ sentence(c) }}</span>
          <button class="om-icon-btn u-none" type="button" :aria-label="`Remove rule ${i + 1}`" @click="conds.splice(i, 1); check = null"><Trash2 :size="16" /></button>
        </div>
      </div>
    </div>
    <button class="om-btn ghost mt-4" type="button" @click="addRule"><Plus :size="18" />Add a rule</button>

    <template v-if="conds.length">
      <p class="om-label mt-8 mb-6">Otherwise</p>
      <div class="om-seg" role="tablist" aria-label="Otherwise">
        <button v-for="[a, label] in ACTIONS" :key="a" type="button" role="tab" :aria-selected="otherwise === a" @click="otherwise = a; check = null">{{ label }}</button>
      </div>
      <p v-if="table && 'problems' in table" class="om-error" role="alert">{{ table.problems.join(" ") }}</p>
      <div class="om-card tint">
        <div class="om-small">Try it on a sample order: <b>₹{{ sample.amount.toLocaleString("en-IN") }}</b> {{ sample.category }} on {{ sample.merchant }}, to {{ sample.city }}, earning {{ sample.yieldPct }}%</div>
        <button class="om-btn small alt mt-10" type="button" :disabled="busy || !table || 'problems' in table" @click="preview">Check my rules</button>
        <p v-if="check?.ok && check.outcome" class="om-small mt-10 mb-0">
          <b>{{ check.outcome.action === "REJECT" ? "Skipped" : check.outcome.action === "FLAG" ? "Flagged" : "Would bid" }}</b>
          {{ check.outcome.rule ? `by rule ${check.outcome.rule}: ${check.outcome.message}` : "(no rule matched)" }}
        </p>
        <p v-else-if="check && !check.ok" class="om-error mt-10 mb-0">{{ (check.problems ?? []).join(" ") }}</p>
      </div>
    </template>

    <NetworkFields class="mt-16" :per-order-minor="perOrderMinor" :per-month-minor="null" :total-minor="budgetMinor ?? undefined" :days="days" :ends-at-ms="now + days * DAY_MS" :rules="{}" :store-name="(id) => id"
      :sample="app.catalog.value?.sample" :partner="{ areas: areas.length === AREAS.length ? undefined : areas, minYieldPct: minYield }" />

    <section class="om-card tint mt-16" aria-label="Before you start">
      <h3 class="om-h3 mb-8">Before you start</h3>
      <ul class="om-small m-0">
        <li v-for="p in notice.points" :key="p" class="mt-6">{{ p }}</li>
      </ul>
      <button type="button" class="om-option mt-12" role="checkbox" :aria-checked="accepted" @click="accepted = !accepted">
        <span class="om-radio" /><span class="u-grow">I've read this and I accept it</span>
      </button>
    </section>

    <p v-if="error" class="om-error mt-12" role="alert">{{ error }}</p>
    <button class="om-btn mt-16" type="button" :disabled="!ok || busy" @click="create">Start earning</button>
  </Sheet>
</template>
