<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { day } from "../permissions";
import { plainConsent, type Consent, type ConsentsApi, type ConsentState, type Receipt } from "../consents";

const props = defineProps<{ api: ConsentsApi }>();
const all = ref<Consent[]>([]);
const openId = ref<string | null>(null);
const receipt = ref<Receipt | null>(null);
const ending = ref(false);
const busy = ref(false);
const loaded = ref(false);
const message = ref("");
const error = ref("");

const of = (s: ConsentState) => all.value.filter((c) => c.state === s);
const waiting = computed(() => of("WAITING"));
const live = computed(() => of("ACTIVE"));
const past = computed(() => all.value.filter((c) => c.state !== "WAITING" && c.state !== "ACTIVE"));
const open = computed(() => all.value.find((c) => c.consent_handle === openId.value) ?? null);
const told = computed(() => (open.value ? plainConsent(open.value.statement) : null));
const STATE: Record<ConsentState, string> = { WAITING: "waiting for you", ACTIVE: "active", DECLINED: "declined", REVOKED: "ended", EXPIRED: "expired" };
const when = (s: number) => new Date(s * 1000).toLocaleString("en-IN", { day: "numeric", month: "short", hour: "numeric", minute: "2-digit" });

const load = async () => { all.value = await props.api.list(); loaded.value = true; };
/** One thing at a time: a second tap while the first is on its way does nothing. */
async function act(fn: () => Promise<void>, done = "") {
  if (busy.value) return;
  busy.value = true;
  error.value = message.value = "";
  try {
    await fn();
    message.value = done;
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  } finally {
    busy.value = false;
  }
}
onMounted(() => act(load));

function show(c: Consent | null) {
  openId.value = c?.consent_handle ?? null;
  receipt.value = null;
  ending.value = false;
  message.value = error.value = "";
  if (c && c.state !== "WAITING" && c.state !== "DECLINED") void act(async () => { receipt.value = await props.api.receipt(c.consent_handle); });
}
const decide = (c: Consent, yes: boolean) => act(async () => { await props.api.decide(c, yes); show(null); await load(); }, yes ? `${c.institution_name} can see what you agreed to. You can end it here at any time.` : `${c.institution_name} got nothing.`);
const end = (c: Consent) => act(async () => {
  await props.api.revoke(c.consent_handle);
  ending.value = false;
  await load();
  receipt.value = await props.api.receipt(c.consent_handle);
}, "Ended. Any agent at work was stopped and the data was deleted.");
</script>

<template>
  <section class="view">
    <template v-if="open && told">
      <div class="topbar"><button class="link" type="button" data-test="consent-back" @click="show(null)">‹ Shared data</button><span v-if="api.simulated" class="badge">simulated</span></div>
      <h1>{{ open.institution_name }}{{ open.state === "WAITING" ? " asks to see your data" : "" }}</h1>
      <p v-if="open.state !== 'WAITING'" class="muted">{{ STATE[open.state] }} · until {{ day(open.statement.expires_at) }}</p>
      <div v-else class="trusted"><strong>Only you can answer this</strong><p class="muted">Your yes is signed on this device, over exactly what you read here.</p></div>
      <div class="card" data-test="consent-terms">
        <strong>{{ open.statement.purpose.text }}</strong>
        <ul class="plain"><li v-for="l in told.sees" :key="l">{{ l }}</li></ul>
      </div>
      <div class="card" data-test="consent-agents">
        <strong>What AI agents may do</strong>
        <ul class="plain"><li v-for="l in told.agents" :key="l">{{ l }}</li></ul>
        <template v-if="told.never.length"><strong>What nobody may do</strong><ul class="plain"><li v-for="l in told.never" :key="l">{{ l }}</li></ul></template>
      </div>
      <template v-if="open.state === 'WAITING'">
        <button class="primary" type="button" data-test="consent-yes" :disabled="busy" @click="decide(open, true)">Allow {{ open.institution_name }}</button>
        <button type="button" data-test="consent-no" :disabled="busy" @click="decide(open, false)">Don't allow</button>
      </template>
      <template v-if="receipt">
        <h2>What was done with it</h2>
        <div class="card" data-test="consent-receipt">
          <ul v-if="receipt.lines.length" class="plain"><li v-for="(l, i) in receipt.lines" :key="i">{{ l.text }} <span class="muted">({{ when(l.at) }})</span></li></ul>
          <p v-else class="muted">Nothing yet.</p>
          <p v-if="receipt.checked" class="muted">Every step is signed and numbered; none is missing.</p>
        </div>
      </template>
      <template v-if="open.state === 'ACTIVE'">
        <button v-if="!ending" class="danger" type="button" data-test="consent-end" @click="ending = true">Stop sharing</button>
        <div v-else class="card">
          <p>Stop sharing with <strong>{{ open.institution_name }}</strong> now? Agents stop at once and the data is deleted, with everything kept from it here.</p>
          <button class="danger" type="button" data-test="consent-end-confirm" :disabled="busy" @click="end(open)">Yes, stop</button>
          <button class="link" type="button" @click="ending = false">Keep sharing</button>
        </div>
      </template>
    </template>

    <template v-else>
      <div class="topbar"><h1>Shared data</h1><span v-if="api.simulated" class="badge">simulated</span></div>
      <p class="muted">Who may see your account data through an account aggregator, and what their AI agents may do with it. Nobody can move money with it.</p>
      <template v-if="waiting.length">
        <h2>Waiting for you</h2>
        <button v-for="c in waiting" :key="c.consent_handle" type="button" class="card tap" :data-test="`consent-${c.consent_handle}`" @click="show(c)">
          <div class="row"><strong>{{ c.institution_name }}</strong><span class="badge">asks</span></div>
          <div class="muted">{{ c.statement.purpose.text }}</div>
        </button>
      </template>
      <h2 v-if="live.length">Sharing now</h2>
      <button v-for="c in live" :key="c.consent_handle" type="button" class="card tap" :data-test="`consent-${c.consent_handle}`" @click="show(c)">
        <div class="row"><strong>{{ c.institution_name }}</strong><span class="badge ok">active</span></div>
        <div class="muted">{{ c.statement.purpose.text }}</div>
      </button>
      <p v-if="loaded && !live.length" class="muted">Nobody sees your account data.</p>
      <template v-if="past.length">
        <h2>Over</h2>
        <button v-for="c in past" :key="c.consent_handle" type="button" class="card tap" :data-test="`consent-${c.consent_handle}`" @click="show(c)">
          <div class="row"><strong>{{ c.institution_name }}</strong><span class="badge bad">{{ STATE[c.state] }}</span></div>
        </button>
      </template>
    </template>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
  </section>
</template>
