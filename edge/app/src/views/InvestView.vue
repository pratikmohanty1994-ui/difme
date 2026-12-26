<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { money, parseAmount } from "../bank";
import { startAtTop } from "../scroll";
import { nav, riskLabel, units, type CredentialOffer, type InvestApi, type Order, type Scheme, type Sip } from "../invest";

// Execution only (SEBI's framework for execution-only platforms): the customer picks the scheme; the app shows the
// scheme's facts and riskometer and places the order. It gives no advice and lists direct plans only.
const props = defineProps<{ invest: InvestApi }>();
const emit = defineEmits<{ back: []; offer: [link: string] }>();

const schemes = ref<Scheme[]>([]);
const picked = ref<Scheme | null>(null);
const amount = ref("5000");
const busy = ref(false);
const error = ref("");
const last = ref<Order | null>(null);
const folios = ref<{ ref: string; amc: string; holdings: [string, number][] }[]>([]);
const sipFor = ref<{ folioRef: string; scheme: Scheme } | null>(null);
const sipAmount = ref("5000");
const sipDay = ref("5");
const sips = ref<Sip[]>([]);

onMounted(async () => {
  schemes.value = await props.invest.schemes();
});

const simulated = computed(() => schemes.value.some((s) => s.simulated));
startAtTop(picked, last, sipFor);
const byCode = (code: string) => schemes.value.find((s) => s.code === code);

async function refresh(ref: string) {
  const f = await props.invest.folio(ref);
  const row = { ref: f.folioRef, amc: f.amc, holdings: Object.entries(f.unitsX4) };
  const i = folios.value.findIndex((x) => x.ref === ref);
  if (i >= 0) folios.value.splice(i, 1, row);
  else folios.value.push(row);
}

async function run(fn: () => Promise<void>) {
  error.value = "";
  busy.value = true;
  try {
    await fn();
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  } finally {
    busy.value = false;
  }
}

function buy() {
  const s = picked.value!;
  const minor = parseAmount(amount.value);
  if (!Number.isFinite(minor) || minor <= 0) { error.value = "enter an amount like 5000 or 5000.50"; return; }
  return run(async () => {
    const o = await props.invest.order(s.code, minor);
    last.value = o;
    if (o.status === "allotted") {
      await refresh(o.folioRef);
    }
  });
}

function startSip() {
  const t = sipFor.value!;
  const minor = parseAmount(sipAmount.value);
  const day = Number(sipDay.value);
  if (!Number.isFinite(minor) || minor <= 0) { error.value = "enter a monthly amount"; return; }
  return run(async () => {
    sips.value.unshift(await props.invest.registerSip(t.folioRef, t.scheme.code, minor, day));
    sipFor.value = null;
  });
}

/** The fund's kind, for its picture. */
const KIND: [RegExp, string, string][] = [
  [/index/i, "", "M4 19h16M6 15l4-4 4 3 5-7"],
  [/equity/i, "", "M5 20V12M10 20V8M15 20v-6M20 20V4"],
  [/hybrid/i, "gold", "M12 3v18M12 3a9 9 0 1 1 0 18"],
  [/liquid/i, "good", "M12 3s6 6.5 6 11a6 6 0 0 1-12 0c0-4.5 6-11 6-11z"],
  [/debt/i, "good", "M4 7h16v11H4zM8 12h8M12 9v6"],
];
const kind = (s: Scheme) => { const k = KIND.find(([r]) => r.test(s.category)) ?? KIND[1]!; return { tone: k[1], icon: k[2] }; };
const short = (minor: number) => money(minor).replace(/\.00$/, "");
const AMOUNTS = [1000, 2500, 5000, 10000];
const typed = (v: string) => { const m = parseAmount(v); return Number.isFinite(m) && m > 0 ? short(m) : ""; };

const take = (o?: CredentialOffer) => o && emit("offer", o.link);
</script>

<template>
  <section class="view">
    <div class="topbar">
      <button class="link" type="button" data-test="invest-back" @click="picked ? (picked = null, last = null) : emit('back')">‹ {{ picked ? "Funds" : "Home" }}</button>
      <span v-if="simulated" class="badge" title="Order routing, the registrar and KRA are simulators">simulated</span>
    </div>

    <template v-if="picked">
      <h1>{{ picked.name }}</h1>
      <p class="muted">{{ picked.category }} · {{ picked.plan }} plan</p>
      <div class="card">
        <div class="row"><span class="muted">Riskometer</span><strong data-test="risk">{{ riskLabel(picked.riskometer) }}</strong></div>
        <div class="risk" aria-hidden="true"><i v-for="n in 6" :key="n" :class="{ on: n === picked.riskometer }" :style="{ '--n': n }" /></div>
        <div class="facts">
          <div><span class="muted">NAV</span><strong class="num">₹{{ nav(picked) }}</strong></div>
          <div><span class="muted">Yearly cost</span><strong class="num">{{ (picked.expenseRatioBps / 100).toFixed(2) }}%</strong></div>
          <div><span class="muted">Minimum</span><strong class="num">{{ short(picked.minOrder) }}</strong></div>
        </div>
      </div>
      <div v-if="last" class="card signed" data-test="order">
        <template v-if="last.status === 'allotted'">
          <span class="tick" aria-hidden="true"><svg viewBox="0 0 24 24"><path d="m5 13 4 4L19 7" /></svg></span>
          <p role="status">Allotted {{ units(last.unitsX4) }} units at ₹{{ nav(last) }}. Paid {{ money(last.amount) }} from your account.</p>
          <div class="muted">Folio {{ last.folioRef }}</div>
          <button v-if="last.credentialOffer" class="primary" type="button" data-test="take-folio-vc" @click="take(last.credentialOffer)">Add the folio to my wallet</button>
          <button class="link" type="button" @click="picked = null; last = null">See my folios</button>
        </template>
        <p v-else-if="last.status === 'pending_settlement'" role="status" data-test="pending">Paid {{ money(last.amount) }}; units are allotted once your bank confirms the transfer.</p>
        <p v-else class="error" data-test="refused">Not placed: {{ last.reasons.join("; ") }}</p>
      </div>
      <form v-if="last?.status !== 'allotted'" class="card" @submit.prevent="buy">
        <label for="mf-amount" class="mid">How much?</label>
        <div class="amount">₹<input id="mf-amount" v-model="amount" name="amount" inputmode="decimal" autocomplete="off" /></div>
        <div class="chips centre"><button v-for="a in AMOUNTS" :key="a" type="button" :aria-pressed="amount === String(a)" @click="amount = String(a)">{{ short(a * 100) }}</button></div>
        <button class="primary" type="submit" :disabled="busy">Invest {{ typed(amount) || "now" }}</button>
      </form>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <p class="muted small">You choose the fund; DIFME places the order and does not advise. Mutual fund investments are subject to market risks. Read all scheme related documents carefully.</p>
    </template>

    <template v-else>
      <h1>Invest</h1>
      <p class="muted">Direct plans, no commission. You choose; we place the order.</p>
      <template v-if="folios.length">
        <h2>My folios</h2>
        <div v-for="f in folios" :key="f.ref" class="card" :data-test="`folio-${f.ref}`">
          <div class="muted">{{ f.ref }} · {{ f.amc }}</div>
          <ul class="plain">
            <li v-for="[code, u] in f.holdings" :key="code">
              <div class="row"><strong>{{ byCode(code)?.name ?? code }}</strong><span class="num">{{ units(u) }} units</span></div>
              <div class="chips held"><button type="button" :data-test="`sip-${code}`" @click="sipFor = { folioRef: f.ref, scheme: byCode(code)! }">Make it monthly</button></div>
            </li>
          </ul>
        </div>
      </template>

      <form v-if="sipFor" class="card" data-test="sip-form" @submit.prevent="startSip">
        <h2>Every month into {{ sipFor.scheme.name }}</h2>
        <label for="sip-amount" class="mid">Monthly amount</label>
        <div class="amount">₹<input id="sip-amount" v-model="sipAmount" name="sip-amount" inputmode="decimal" autocomplete="off" /></div>
        <div class="chips centre"><button v-for="a in AMOUNTS" :key="a" type="button" :aria-pressed="sipAmount === String(a)" @click="sipAmount = String(a)">{{ short(a * 100) }}</button></div>
        <label for="sip-day">Debit day each month</label>
        <select id="sip-day" v-model="sipDay" name="sip-day"><option v-for="d in 28" :key="d" :value="String(d)">{{ d }}</option></select>
        <p class="muted">Debited from your account on that day. Three failed debits pause it.</p>
        <button class="primary" type="submit" :disabled="busy">Start {{ typed(sipAmount) }} a month</button>
        <p v-if="error" class="error" role="alert">{{ error }}</p>
      </form>

      <div v-for="p in sips" :key="p.sipRef" class="card signed" data-test="sip">
        <span class="tick" aria-hidden="true"><svg viewBox="0 0 24 24"><path d="m5 13 4 4L19 7" /></svg></span>
        <p role="status">SIP of {{ money(p.amount) }} on day {{ p.debitDay }} each month into {{ byCode(p.schemeCode)?.name ?? p.schemeCode }}: {{ p.status }}.</p>
        <button v-if="p.credentialOffer" class="link" type="button" @click="take(p.credentialOffer)">Add the SIP mandate to my wallet</button>
      </div>

      <h2>Funds</h2>
      <div class="card list">
        <button v-for="s in schemes" :key="s.code" type="button" class="item" :data-test="`scheme-${s.code}`" @click="picked = s; last = null; error = ''">
          <span class="dot" :class="kind(s).tone"><svg viewBox="0 0 24 24" aria-hidden="true"><path :d="kind(s).icon" /></svg></span>
          <span class="grow"><strong>{{ s.name }}</strong><br /><span class="muted">{{ s.category.replace(/^.*: /, "") }} · {{ riskLabel(s.riskometer) }} risk</span></span>
          <span class="num from"><span class="muted">from</span><br />{{ short(s.minOrder) }}</span>
        </button>
      </div>
      <p class="muted small">Mutual fund investments are subject to market risks. Read all scheme related documents carefully.</p>
    </template>
  </section>
</template>

<style scoped>
.risk { display: grid; grid-template-columns: repeat(6, 1fr); gap: 5px; margin: 14px 0 20px; }
.risk i { height: 10px; border-radius: 6px; background: hsl(calc(150 - 27 * (var(--n) - 1)) 62% 46%); opacity: .3; }
.risk i.on { opacity: 1; height: 18px; margin-top: -4px; box-shadow: 0 0 0 3px var(--surface), 0 0 0 5px var(--text); }
.facts { display: grid; grid-template-columns: repeat(3, auto); justify-content: space-between; gap: 12px; }
.facts div { display: grid; gap: 2px; }
.mid { text-align: center; }
.from { text-align: right; line-height: 1.3; }
.held { margin-top: 10px; }
.small { font-size: .78rem; margin-top: 16px; }
</style>
