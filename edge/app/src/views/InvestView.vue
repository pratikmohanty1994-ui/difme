<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { money, parseAmount } from "../bank";
import { nav, riskLabel, units, type CredentialOffer, type InvestApi, type Order, type Scheme, type Sip } from "../invest";

// Execution only (SEBI's framework for execution-only platforms): the customer picks the scheme; the app shows the
// scheme's facts and riskometer and places the order. It gives no advice and lists direct plans only.
const props = defineProps<{ invest: InvestApi }>();
const emit = defineEmits<{ back: []; offer: [link: string] }>();

const schemes = ref<Scheme[]>([]);
const picked = ref<Scheme | null>(null);
const amount = ref("");
const busy = ref(false);
const error = ref("");
const last = ref<Order | null>(null);
const folios = ref<{ ref: string; amc: string; holdings: [string, number][] }[]>([]);
const sipFor = ref<{ folioRef: string; scheme: Scheme } | null>(null);
const sipAmount = ref("");
const sipDay = ref("5");
const sips = ref<Sip[]>([]);

onMounted(async () => {
  schemes.value = await props.invest.schemes();
});

const simulated = computed(() => schemes.value.some((s) => s.simulated));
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
      amount.value = "";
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
    sipAmount.value = "";
  });
}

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
      <div class="card">
        <dl class="kv">
          <dt>Category</dt><dd>{{ picked.category }}</dd>
          <dt>Riskometer</dt><dd data-test="risk"><span class="badge" :class="{ bad: picked.riskometer >= 5 }">{{ riskLabel(picked.riskometer) }}</span></dd>
          <dt>NAV</dt><dd class="num">₹{{ nav(picked) }}</dd>
          <dt>Expense ratio</dt><dd class="num">{{ (picked.expenseRatioBps / 100).toFixed(2) }}%</dd>
          <dt>Plan</dt><dd>{{ picked.plan }}</dd>
          <dt>Minimum</dt><dd class="num">{{ money(picked.minOrder) }}</dd>
        </dl>
      </div>
      <p class="muted">You choose the fund; DIFME places the order and does not advise. Read the scheme documents before you invest.</p>
      <form @submit.prevent="buy">
        <label for="mf-amount">Amount (₹)</label>
        <input id="mf-amount" v-model="amount" name="amount" inputmode="decimal" autocomplete="off" />
        <button class="primary" type="submit" :disabled="busy">Invest now</button>
      </form>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <div v-if="last" class="card" data-test="order">
        <template v-if="last.status === 'allotted'">
          <p role="status">Allotted {{ units(last.unitsX4) }} units at ₹{{ nav(last) }}. Paid {{ money(last.amount) }} from your account.</p>
          <div class="muted">Folio {{ last.folioRef }}</div>
          <button v-if="last.credentialOffer" type="button" data-test="take-folio-vc" @click="take(last.credentialOffer)">Add the folio to my wallet</button>
        </template>
        <p v-else-if="last.status === 'pending_settlement'" role="status" data-test="pending">Paid {{ money(last.amount) }}; units are allotted once your bank confirms the transfer.</p>
        <p v-else class="error" data-test="refused">Not placed: {{ last.reasons.join("; ") }}</p>
      </div>
    </template>

    <template v-else>
      <h1>Invest</h1>
      <template v-if="folios.length">
        <h2>My folios</h2>
        <div v-for="f in folios" :key="f.ref" class="card" :data-test="`folio-${f.ref}`">
          <div class="row"><span>{{ f.ref }}</span><span class="muted">{{ f.amc }}</span></div>
          <ul class="plain">
            <li v-for="[code, u] in f.holdings" :key="code" class="row">
              <span>{{ byCode(code)?.name ?? code }}</span>
              <span class="num">{{ units(u) }} units</span>
            </li>
          </ul>
          <div class="chips">
            <button v-for="[code] in f.holdings" :key="code" type="button" :data-test="`sip-${code}`" @click="sipFor = { folioRef: f.ref, scheme: byCode(code)! }">Monthly SIP</button>
          </div>
        </div>
      </template>

      <form v-if="sipFor" class="card" data-test="sip-form" @submit.prevent="startSip">
        <div>SIP into {{ sipFor.scheme.name }}</div>
        <p class="muted">Debited from your account on the day you choose each month. Three failed debits pause it.</p>
        <label for="sip-amount">Monthly amount (₹)</label>
        <input id="sip-amount" v-model="sipAmount" name="sip-amount" inputmode="decimal" autocomplete="off" />
        <label for="sip-day">Debit day (1–28)</label>
        <select id="sip-day" v-model="sipDay" name="sip-day"><option v-for="d in 28" :key="d" :value="String(d)">{{ d }}</option></select>
        <button class="primary" type="submit" :disabled="busy">Start SIP</button>
        <p v-if="error" class="error" role="alert">{{ error }}</p>
      </form>

      <div v-for="p in sips" :key="p.sipRef" class="card" data-test="sip">
        <p role="status">SIP of {{ money(p.amount) }} on day {{ p.debitDay }} each month into {{ byCode(p.schemeCode)?.name ?? p.schemeCode }}: {{ p.status }}.</p>
        <button v-if="p.credentialOffer" type="button" @click="take(p.credentialOffer)">Add the SIP mandate to my wallet</button>
      </div>

      <h2>Funds (direct plans)</h2>
      <button v-for="s in schemes" :key="s.code" type="button" class="card tap" :data-test="`scheme-${s.code}`" @click="picked = s; last = null; error = ''">
        <div class="row"><span>{{ s.name }}</span><span class="num">₹{{ nav(s) }}</span></div>
        <div class="muted">{{ s.category }} · <span class="badge" :class="{ bad: s.riskometer >= 5 }">{{ riskLabel(s.riskometer) }}</span></div>
      </button>
    </template>
  </section>
</template>
