<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { money } from "../bank";
import { day, plain, verb, type AuditEntry, type GrantStatement, type HoldStatement, type Permission, type PermissionsApi } from "../permissions";

/** link: an agent's request the app was opened with. */
const props = defineProps<{ api: PermissionsApi; link: string | null }>();
const emit = defineEmits<{ answered: [] }>();
const holds = ref<HoldStatement[]>([]);
const given = ref<Permission[]>([]);
const audit = ref<AuditEntry[]>([]);
const request = ref<GrantStatement | null>(null);
const openId = ref<string | null>(null);
const ending = ref(false);
const busy = ref(false);
const loaded = ref(false);
const message = ref("");
const error = ref("");

const LIVE = "ACTIVE";
const live = computed(() => given.value.filter((p) => p.state === LIVE));
const past = computed(() => given.value.filter((p) => p.state !== LIVE));
const open = computed(() => given.value.find((p) => p.grant_id === openId.value) ?? null);
const history = computed(() => audit.value.filter((a) => a.grant_id === openId.value).slice(0, 20));
const STATE: Record<string, string> = { ACTIVE: "active", REVOKED: "ended", EXPIRED: "expired", REPLACED: "replaced" };
const state = (s: string) => STATE[s] ?? s.toLowerCase();
const words = (s: string) => s.toLowerCase().replace(/_/g, " ");
const when = (s: number) => new Date(s * 1000).toLocaleString("en-IN", { day: "numeric", month: "short", hour: "numeric", minute: "2-digit" });

async function load() {
  [holds.value, given.value, audit.value] = await Promise.all([props.api.holds(), props.api.permissions(), props.api.audit()]);
  loaded.value = true;
}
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
watch(() => props.link, (l) => { if (l) void take(l); }, { immediate: true });
async function take(link: string) {
  request.value = null;
  try {
    request.value = await props.api.open(link);
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
    emit("answered");
  }
}

function decide(s: GrantStatement, yes: boolean) {
  return act(async () => {
    await props.api.decide(s, yes);
    request.value = null;
    emit("answered");
    await load();
  }, yes ? `${s.client_name} has access. You can end it here at any time.` : `${s.client_name} got nothing.`);
}
const answer = (h: HoldStatement, yes: boolean) => act(async () => { await props.api.answer(h, yes); await load(); }, yes ? (h.kind === "service" ? "Confirmed. This is a simulation: nothing changes at the bank." : "Confirmed.") : "Declined. Nothing was done.");
const end = (p: Permission) => act(async () => { await props.api.revoke(p.grant_id); ending.value = false; await load(); }, `Ended. ${p.client_name} can't use your account any more.`);
function show(id: string | null) {
  openId.value = id;
  ending.value = false;
  message.value = error.value = "";
}
</script>

<template>
  <section class="view">
    <template v-if="request">
      <h1>{{ request.client_name }} asks for access</h1>
      <div class="trusted" data-test="permission-request">
        <strong>Only you can answer this</strong>
        <p class="muted">Your yes is signed on this device, over exactly what you read here.</p>
        <p v-if="request.upgrade" data-test="upgrade"><strong>This is more than it has now.</strong> So far it could only look; this lets it act.</p>
        <p v-else-if="request.grant_management_action === 'merge'">This is added to what it already may do.</p>
        <p v-else-if="request.grant_management_action === 'replace'">This replaces what it may do now.</p>
      </div>
      <div v-for="(d, i) in request.authorization_details" :key="i" class="card" data-test="ask">
        <strong>{{ plain(d).title }}</strong>
        <ul class="plain"><li v-for="l in plain(d).lines" :key="l">{{ l }}</li></ul>
        <p v-if="plain(d).asks">{{ plain(d).asks }}</p>
        <span v-if="plain(d).money" class="badge">simulated payment rail</span>
        <span v-else-if="d.type === 'service_initiation'" class="badge">simulated: the bank does not act on these yet</span>
      </div>
      <button class="primary" type="button" data-test="request-yes" :disabled="busy" @click="decide(request, true)">Allow {{ request.client_name }}</button>
      <button type="button" data-test="request-no" :disabled="busy" @click="decide(request, false)">Don't allow</button>
    </template>

    <template v-else-if="open">
      <div class="topbar"><button class="link" type="button" @click="show(null)">‹ Connected apps</button><span v-if="api.simulated" class="badge">simulated</span></div>
      <h1>{{ open.client_name }}</h1>
      <p class="muted">{{ state(open.state) }} · since {{ day(open.created_at) }} · ends {{ day(open.expires_at) }}</p>
      <div v-for="(d, i) in open.authorization_details" :key="i" class="card">
        <strong>{{ plain(d).title }}</strong>
        <ul class="plain"><li v-for="l in plain(d).lines" :key="l">{{ l }}</li></ul>
        <p v-if="plain(d).asks" class="muted">{{ plain(d).asks }}</p>
      </div>
      <div v-for="m in open.mandates ?? []" :key="m.mandate_id" class="card" data-test="headroom">
        <div class="row"><strong>Left for {{ m.payee }}</strong><span v-if="m.simulated" class="badge">simulated rail</span></div>
        <dl class="kv">
          <dt>Next payment</dt><dd class="num">up to {{ money(m.next_payment_minor, m.currency) }}</dd>
          <dt>This period</dt><dd class="num">{{ money(m.period_minor, m.currency) }}</dd>
          <dt>In all</dt><dd class="num">{{ money(m.total_minor, m.currency) }}</dd>
        </dl>
      </div>
      <template v-if="open.state === LIVE">
        <button v-if="!ending" class="danger" type="button" data-test="end" @click="ending = true">End this access</button>
        <div v-else class="card">
          <p>End what <strong>{{ open.client_name }}</strong> may do, now? Anything waiting is cancelled. To give access again, it has to ask you again.</p>
          <button class="danger" type="button" data-test="end-confirm" :disabled="busy" @click="end(open)">Yes, end it</button>
          <button class="link" type="button" @click="ending = false">Keep it</button>
        </div>
      </template>
      <template v-if="history.length">
        <h2>What happened</h2>
        <div class="card"><ul class="plain"><li v-for="(a, i) in history" :key="i">{{ a.actor === "agent" ? open.client_name : "You" }}: {{ words(a.action) }} <span class="muted">({{ words(a.outcome) }}, {{ when(a.at) }})</span></li></ul></div>
      </template>
    </template>

    <template v-else>
      <div class="topbar"><h1>Connected apps</h1><span v-if="api.simulated" class="badge">simulated</span></div>
      <p class="muted">Agents outside the bank that you let use your account, and what each may do.</p>
      <template v-if="holds.length">
        <h2>Waiting for you</h2>
        <div v-for="h in holds" :key="h.hold_id" class="trusted" :data-test="`hold-${h.hold_id}`" style="margin-bottom: 12px">
          <template v-if="h.kind === 'payment'">
            <strong>{{ h.client_name }} wants to pay {{ money(h.amount_minor, h.currency) }}</strong>
            <p>To {{ h.payee }}, for {{ words(h.category) }}.</p>
          </template>
          <template v-else>
            <strong>{{ h.client_name }} asks the bank to {{ verb(h.verb) }}</strong> <span class="badge">simulated</span>
            <dl class="kv"><template v-for="(v, k) in h.request" :key="k"><dt>{{ words(String(k)) }}</dt><dd>{{ typeof v === "object" ? JSON.stringify(v) : v }}</dd></template></dl>
          </template>
          <p class="muted">Answer by {{ when(h.expires_at) }}, or it lapses.</p>
          <button class="primary" type="button" data-test="hold-yes" :disabled="busy" @click="answer(h, true)">Confirm</button>
          <button type="button" data-test="hold-no" :disabled="busy" @click="answer(h, false)">Decline</button>
        </div>
      </template>
      <button v-for="p in live" :key="p.grant_id" type="button" class="card tap" :data-test="`permission-${p.grant_id}`" @click="show(p.grant_id)">
        <div class="row"><strong>{{ p.client_name }}</strong><span class="badge ok">{{ p.level === "write" ? "can act" : "can look" }}</span></div>
        <div class="muted">{{ p.authorization_details.map((d) => plain(d).title).join(" · ") }}</div>
      </button>
      <p v-if="loaded && !live.length" class="muted">No app has access to your account.</p>
      <template v-if="past.length">
        <h2>Ended</h2>
        <button v-for="p in past" :key="p.grant_id" type="button" class="card tap" @click="show(p.grant_id)">
          <div class="row"><strong>{{ p.client_name }}</strong><span class="badge bad">{{ state(p.state) }}</span></div>
        </button>
      </template>
    </template>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
  </section>
</template>
