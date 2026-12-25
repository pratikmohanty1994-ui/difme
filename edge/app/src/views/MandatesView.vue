<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { money, type BankApi, type Disclosure, type Mandate } from "../bank";
import { confirmOnSurface, type Confirm } from "../trusted";

const props = defineProps<{ bank: BankApi; confirm?: Confirm; focus: string | null }>();
const confirm = props.confirm ?? confirmOnSurface;
const emit = defineEmits<{ close: [] }>();
const list = ref<Mandate[]>([]);
/** Given outside this app: another app on this phone, or an agent that registered it itself. */
const outside = ref<Mandate[]>([]);
const missing = ref<string[]>([]);
const openId = ref<string | null>(props.focus);
const toggles = ref<Disclosure[]>([]);
const confirmRevoke = ref(false);
const message = ref("");
const error = ref("");

const open = computed(() => [...list.value, ...outside.value].find((m) => m.id === openId.value) ?? null);
async function load() {
  const [here, there] = await Promise.allSettled([props.bank.mandates(), props.bank.outsideMandates()]);
  if (here.status === "fulfilled") list.value = here.value;
  if (there.status === "fulfilled") {
    const live = (m: Mandate) => (m.state === "signed" ? 0 : 1);
    outside.value = there.value.filter((m) => !list.value.some((l) => l.id === m.id)).sort((a, b) => live(a) - live(b));
  }
  // an unanswered question is said, never shown as "none"
  missing.value = [
    ...(here.status === "rejected" ? ["We couldn't check the mandates you gave in this app. Try again in a moment."] : []),
    ...(there.status === "rejected" ? ["We couldn't check for mandates given outside this app. Try again in a moment."] : []),
  ];
}
onMounted(load);
watch(open, (m) => { toggles.value = m ? m.disclosures.map((d) => ({ ...d })) : []; confirmRevoke.value = false; }, { immediate: true });
watch(() => props.focus, (f) => { openId.value = f; });

function back() {
  openId.value = null;
  message.value = error.value = "";
  emit("close");
}
async function act(fn: () => Promise<Mandate>, done: string) {
  error.value = message.value = "";
  try {
    await fn();
    await load();
    message.value = done;
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  }
}
const sign = (m: Mandate) => act(async () => props.bank.signMandate(m.id, toggles.value, await confirm("sign-mandate", m.id)), "Signed. The agent can act within these bounds; you can stop it at any time.");
const revoke = (m: Mandate) => act(async () => props.bank.revokeMandate(m.id, await confirm("revoke-mandate", m.id)), "Stopped. Every rail checks this before acting, so the agent can't use it again.");
const pct = (m: Mandate) => Math.min(100, Math.round((100 * m.spent) / m.bounds.cap));
const STATE: Record<Mandate["state"], string> = { proposed: "waiting for you", signed: "active", revoked: "stopped", expired: "expired" };
</script>

<template>
  <section class="view">
    <template v-if="open">
      <div class="topbar"><button class="link" type="button" @click="back">‹ Mandates</button><span v-if="open.simulated" class="badge">simulated</span></div>
      <h1>{{ open.title }}</h1>

      <div v-if="open.state === 'proposed'" class="trusted" data-test="trusted-surface">
        <strong>Trusted surface</strong>
        <p class="muted">Only you can confirm this, on this device. No agent can sign for you; your device key signs, and the legal e-signature is started only from here.</p>
        <h2 style="color: inherit">What you share</h2>
        <div v-for="d in toggles" :key="d.claim" class="toggle">
          <span>{{ d.label }} <span class="muted">({{ d.value }})</span><span v-if="d.required" class="muted"> · needed</span></span>
          <input v-model="d.shared" type="checkbox" :aria-label="`share ${d.label}`" :data-test="`share-${d.claim}`" />
        </div>
      </div>

      <div class="card">
        <dl class="kv">
          <dt>Agent</dt><dd>{{ open.agent.name }}</dd>
          <dt>Status</dt><dd><span class="badge" :class="{ ok: open.state === 'signed', bad: open.state === 'revoked' }" data-test="state">{{ STATE[open.state] }}</span></dd>
          <dt>Per order</dt><dd class="num">up to {{ money(open.bounds.maxOrder) }}</dd>
          <dt v-if="open.bounds.monthlyCap">Per month</dt><dd v-if="open.bounds.monthlyCap" class="num">{{ money(open.bounds.monthlyCap) }}</dd>
          <dt>Overall cap</dt><dd class="num">{{ money(open.bounds.cap) }}</dd>
          <template v-for="(v, k) in open.bounds.extra" :key="k"><dt>{{ String(k).replace(/_/g, " ") }}</dt><dd>{{ v }}</dd></template>
          <dt>Expires</dt><dd>{{ open.expires }}</dd>
        </dl>
        <div class="muted" style="margin-top: 10px">Used {{ money(open.spent) }} of {{ money(open.bounds.cap) }}</div>
        <div class="bar"><span :style="{ width: `${pct(open)}%` }" /></div>
      </div>

      <h2 v-if="open.documents.length">Documents you agree to</h2>
      <div v-if="open.documents.length" class="card">
        <ul class="plain"><li v-for="d in open.documents" :key="d.name">{{ d.name }}<div class="hash">SHA-256 {{ d.sha256 }}</div></li></ul>
      </div>
      <p v-if="open.stepUps.length" class="muted">You'll be asked again for: {{ open.stepUps.join(", ").replace(/_/g, " ") }}.</p>
      <div v-if="open.esign" class="card"><div class="muted">e-signature (mock signing service)</div><div class="hash">input hash {{ open.esign.inputHash }}</div></div>

      <button v-if="open.state === 'proposed'" class="primary" type="button" data-test="sign" @click="sign(open)">Confirm and sign</button>
      <template v-if="open.state === 'signed'">
        <button v-if="!confirmRevoke" class="danger" type="button" data-test="kill" @click="confirmRevoke = true">Stop this mandate</button>
        <div v-else class="card">
          <p>Stop <strong>{{ open.title }}</strong> now? The agent loses access at once. This can't be undone; you'd sign a new mandate instead.</p>
          <button class="danger" type="button" data-test="kill-confirm" @click="revoke(open)">Yes, stop it</button>
          <button class="link" type="button" @click="confirmRevoke = false">Keep it</button>
        </div>
      </template>
      <p v-if="message" role="status">{{ message }}</p>
      <p v-if="error" role="alert" class="error">{{ error }}</p>
    </template>

    <template v-else>
      <h1>Mandates</h1>
      <p class="muted">What your agents may do for you, within limits you set. Stop any of them at any time.</p>
      <button v-for="m in list" :key="m.id" type="button" class="card tap" :data-test="`mandate-${m.vertical}`" @click="openId = m.id">
        <div class="row"><strong>{{ m.title }}</strong><span class="badge" :class="{ ok: m.state === 'signed', bad: m.state === 'revoked' }">{{ STATE[m.state] }}</span></div>
        <div class="muted">{{ m.agent.name }} · used {{ money(m.spent) }} of {{ money(m.bounds.cap) }}</div>
        <div class="bar"><span :style="{ width: `${pct(m)}%` }" /></div>
      </button>
      <template v-if="outside.length">
        <h2>Given outside this app</h2>
        <p class="muted">Signed with this phone's key, in another app or for an agent that isn't DIFME's.</p>
        <button v-for="m in outside" :key="m.id" type="button" class="card tap" :data-test="`outside-${m.vertical}`" @click="openId = m.id">
          <div class="row"><strong>{{ m.title }}</strong><span class="badge" :class="{ ok: m.state === 'signed', bad: m.state === 'revoked' }">{{ STATE[m.state] }}</span></div>
          <div class="muted">{{ m.agent.name }} · used {{ money(m.spent) }} of {{ money(m.bounds.cap) }}</div>
          <div class="bar"><span :style="{ width: `${pct(m)}%` }" /></div>
        </button>
      </template>
      <p v-for="t in missing" :key="t" role="alert" class="error">{{ t }}</p>
      <p v-if="!list.length && !outside.length && !missing.length" class="muted">No mandates yet. Ask DIFME to do something for you.</p>
    </template>
  </section>
</template>
