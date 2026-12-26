<script setup lang="ts">
import { onMounted, ref, watch } from "vue";
import { claimLabel, claimValue, credentials as defaultApi, kindLabel, type Credential, type CredentialApi, type Offer, type PresentationRequest } from "../credentials";
import PresentationConsent from "../components/PresentationConsent.vue";

/** link: an offer link handed in from outside: resolved at once. code: the demo's transaction code, filled in. */
const props = defineProps<{ api?: CredentialApi; link?: string; code?: string }>();
const api = props.api ?? defaultApi;

const held = ref<Credential[]>([]);
const pending = ref(0);
const openId = ref<string | null>(null);
const link = ref("");
const offer = ref<Offer | null>(null);
const asked = ref<PresentationRequest | null>(null);
const code = ref("");
const message = ref("");
const error = ref("");
const busy = ref(false);
const confirmDelete = ref(false);

async function refresh() {
  const r = await api.list();
  held.value = r.credentials;
  pending.value = r.pending;
}

async function run(fn: () => Promise<string>) {
  busy.value = true;
  error.value = message.value = "";
  try {
    message.value = await fn();
    await refresh();
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  } finally {
    busy.value = false;
  }
}

const resolve = () => run(async () => {
  if (link.value.trim().startsWith("openid4vp://")) asked.value = await api.openRequest(link.value.trim());
  else {
    offer.value = await api.offer(link.value);
    code.value = props.code ?? "";
  }
  return "";
});

const share = (approve: boolean) => run(async () => {
  try {
    const r = approve ? await api.answerRequest() : await api.declineRequest();
    return approve ? `Shared with ${asked.value?.verifier}.${r.simulated ? " (simulated)" : ""}` : "Nothing was shared.";
  } finally {
    asked.value = null;
    link.value = "";
  }
});

const accept = () => run(async () => {
  const r = await api.accept(code.value);
  offer.value = null;
  link.value = code.value = "";
  const issued = r.filter((x) => x.result === "Issued").length;
  return issued === r.length ? "Added to your wallet." : "The bank will issue it once your checks are done. We'll fetch it when it's ready.";
});

const poll = () => run(async () => {
  const r = await api.poll();
  const issued = r.filter((x) => x.result === "Issued").length;
  return issued ? `${issued} credential(s) arrived.` : "Not issued yet.";
});

const remove = (c: Credential) => run(async () => {
  await api.remove(c.id);
  openId.value = null;
  confirmDelete.value = false;
  return `Removed ${kindLabel(c.kind)} from this device.`;
});

const date = (s: number) => new Date(s * 1000).toISOString().slice(0, 10);
const open = () => held.value.find((c) => c.id === openId.value) ?? null;

onMounted(refresh);
/** A link from a deep link, a QR code or the bank's own flow. */
function take(l: string) {
  // a request on the screen is never swapped for another under the holder's finger
  if (asked.value) { error.value = "Answer this request first, then open the new link again."; return; }
  link.value = l;
  openId.value = null;
  offer.value = null;
  void resolve();
}
watch(() => props.link, (l) => { if (l) take(l); }, { immediate: true });

/** Back on the phone: out of an open credential or an offer. A request is answered with its own buttons. */
function back(): boolean {
  if (asked.value) return true;
  if (!openId.value && !offer.value) return false;
  openId.value = offer.value = null;
  confirmDelete.value = false;
  return true;
}
defineExpose({ take, back });
</script>

<template>
  <section class="view">
    <template v-if="open()">
      <div class="topbar">
        <button class="link" type="button" @click="openId = null; confirmDelete = false">‹ Credentials</button>
        <span v-if="open()!.simulated" class="badge">simulated</span>
      </div>
      <h1>{{ kindLabel(open()!.kind) }}</h1>
      <div class="card">
        <dl class="kv" data-test="claims">
          <template v-for="c in open()!.claims" :key="c.name"><dt>{{ claimLabel(c.name) }}</dt><dd>{{ claimValue(c.value, c.name) }}</dd></template>
        </dl>
      </div>
      <p class="muted">Issued by {{ open()!.issuer }} on {{ date(open()!.issuedAt) }}<span v-if="open()!.expiresAt">, valid until {{ date(open()!.expiresAt!) }}</span>.
        You choose which of these to share each time; the rest stay on this device.</p>
      <p v-if="open()!.simulated" class="muted">A sample: a real one is bound to a key in your phone's secure hardware, so that a copy of it elsewhere is useless.</p>
      <p v-else class="muted">Bound to a key made for this credential in your phone's secure hardware: a copy of it elsewhere is useless.</p>
      <button v-if="!confirmDelete" class="danger" type="button" data-test="remove" @click="confirmDelete = true">Remove from this device</button>
      <div v-else class="card">
        <p>Remove it? The bank can issue it again; nothing is cancelled with the bank.</p>
        <button class="danger" type="button" data-test="remove-confirm" :disabled="busy" @click="remove(open()!)">Remove</button>
        <button type="button" @click="confirmDelete = false">Keep</button>
      </div>
    </template>

    <template v-else>
      <div class="topbar"><h1>Credentials</h1></div>
      <div v-if="!held.length" class="card empty" data-test="empty">
        <span class="dot"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 6h16v13H4zM8 11h4M8 15h7M16 11h.01" /></svg></span>
        <strong>No credentials yet</strong>
        <p class="muted">When the bank opens an account or you sign a mandate, it sends you a link to add the credential here.</p>
      </div>
      <button v-for="c in held" :key="c.id" class="card tap" type="button" :data-test="`cred-${c.kind}`" @click="openId = c.id; message = error = ''">
        <div class="row"><strong>{{ kindLabel(c.kind) }}</strong><span v-if="c.simulated" class="badge">simulated</span></div>
        <div class="muted">{{ c.claims.length }} details · issued {{ date(c.issuedAt) }}</div>
      </button>
      <div v-if="pending" class="card" data-test="pending">
        <div class="row"><span>{{ pending }} on its way</span><button type="button" :disabled="busy" data-test="poll" @click="poll">Check now</button></div>
      </div>

      <PresentationConsent v-if="asked" :request="asked" :busy="busy" @approve="share(true)" @decline="share(false)" />
      <form v-else-if="!offer" aria-label="add a credential" @submit.prevent="resolve">
        <h2>Add a credential or answer a request</h2>
        <slot />
        <details class="paste">
          <summary>Paste a link instead</summary>
          <label>Paste a link <input v-model="link" name="link" placeholder="openid-credential-offer://… or openid4vp://…" autocomplete="off" required /></label>
          <button type="submit" :disabled="busy">Continue</button>
        </details>
      </form>
      <form v-else class="trusted" aria-label="accept the credential" data-test="offer" @submit.prevent="accept">
        <p><strong>{{ offer.names.join(", ") }}</strong></p>
        <p class="muted">from {{ offer.issuer }}</p>
        <label v-if="offer.txCode">{{ offer.txCode.description ?? "Code from your bank" }}
          <input v-model="code" name="code" :inputmode="offer.txCode.inputMode === 'numeric' ? 'numeric' : 'text'" :maxlength="offer.txCode.length ?? undefined" autocomplete="one-time-code" required />
        </label>
        <button class="primary" type="submit" :disabled="busy">Add to wallet</button>
        <button type="button" @click="offer = null">Not now</button>
      </form>
    </template>

    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
  </section>
</template>
