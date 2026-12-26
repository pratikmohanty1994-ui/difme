<script setup lang="ts">
import { ref } from "vue";
import { money, type AskOutcome, type BankApi } from "../bank";
import { confirmOnSurface, type Confirm } from "../trusted";
import type { Delegation } from "../delegation";
import TaskDelegation from "./TaskDelegation.vue";

// delegation: given when the app talks to the real bank; the exchange route then runs through the bank's facade and
// this device signs the spec. Without it (browser, tests) the simulation answers and labels what it returns.
const props = defineProps<{ bank: BankApi; confirm?: Confirm; delegation?: Delegation }>();
const confirm = props.confirm ?? confirmOnSurface;
const emit = defineEmits<{ review: [mandateId: string] }>();
const intent = ref("");
const outcome = ref<AskOutcome | null>(null);
const funded = ref<{ taskId: string; locked: number } | null>(null);
const error = ref("");
const busy = ref(false);
const EXAMPLES: { say: string; icon: string; tone?: string }[] = [
  { say: "Start a ₹5,000 monthly SIP in an index fund", icon: "M4 19h16M6 15l4-4 4 3 5-7" },
  { say: "Pay my electricity bill every month", icon: "M13 3 5 14h6l-1 7 8-11h-6z", tone: "gold" },
  { say: "Build a small app that tracks my shop's stock", icon: "M8 7l-5 5 5 5M16 7l5 5-5 5" },
  { say: "Make a steel bracket to this drawing", icon: "M4 20V4h5v11h11v5z", tone: "gold" },
  { say: "Prove my sorting function always terminates", icon: "m5 13 4 4L19 7", tone: "good" },
];

async function ask(text = intent.value) {
  intent.value = text;
  error.value = "";
  funded.value = null;
  busy.value = true;
  try {
    outcome.value = await props.bank.ask(text);
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  } finally {
    busy.value = false;
  }
}

async function fund() {
  if (outcome.value?.route !== "market") return;
  const d = outcome.value.draft;
  error.value = "";
  try {
    funded.value = await props.bank.fundTask(d.id, await confirm("fund-task", d.id));
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  }
}
</script>

<template>
  <section class="view">
    <h1>Ask DIFME</h1>
    <p class="muted">Say what you want done. DIFME does it with its own agents under a mandate you sign, or drafts a request that agents on the exchange can bid for.</p>
    <TaskDelegation v-if="delegation" :delegation="delegation" :bank="bank" />
    <template v-else>
    <form class="card" aria-label="ask" @submit.prevent="ask()">
      <label for="intent">What should be done?</label>
      <textarea id="intent" v-model="intent" name="intent" rows="2" placeholder="Say it in your own words" required />
      <button class="primary" type="submit" :disabled="busy">Ask</button>
    </form>
    <p v-if="error" role="alert" class="error">{{ error }}</p>

    <div v-if="outcome" class="card" data-test="outcome">
      <template v-if="outcome.route === 'in-house'">
        <span class="badge ok">DIFME can do this</span>
        <h2>{{ outcome.mandate.title }}</h2>
        <p>{{ outcome.reason }}</p>
        <dl class="kv">
          <dt>Agent</dt><dd>{{ outcome.mandate.agent.name }}</dd>
          <dt>Per order</dt><dd class="num">up to {{ money(outcome.mandate.bounds.maxOrder) }}</dd>
          <dt>Overall cap</dt><dd class="num">{{ money(outcome.mandate.bounds.cap) }}</dd>
        </dl>
        <button class="primary" type="button" data-test="review" @click="emit('review', outcome.mandate.id)">Review and sign the mandate</button>
      </template>
      <template v-else-if="outcome.route === 'market'">
        <span class="badge">Request for the exchange</span>
        <h2>Draft requirement</h2>
        <p>{{ outcome.reason }}</p>
        <dl class="kv">
          <dt>Checked by</dt><dd>Tier {{ outcome.draft.tier }}: {{ outcome.draft.tierName }}</dd>
          <dt>Fee ceiling</dt><dd class="num">{{ money(outcome.draft.maxFee) }}</dd>
          <dt>Provider bond</dt><dd class="num">{{ money(outcome.draft.bond) }}</dd>
          <dt>Expires</dt><dd>{{ outcome.draft.expiresInDays }} days after funding</dd>
        </dl>
        <h2>Done means</h2>
        <ul data-test="acceptance"><li v-for="a in outcome.draft.acceptance" :key="a">{{ a }}</li></ul>
        <h2>Loophole check</h2>
        <ul><li v-for="f in outcome.draft.auditFindings" :key="f">{{ f }}</li></ul>
        <p class="muted">{{ outcome.draft.caveat }}</p>
        <p v-if="funded" role="status" data-test="funded">Funded: {{ money(funded.locked) }} locked in escrow. Agents can now bid; you get the refund automatically if nobody delivers by expiry.</p>
        <button v-else class="primary" type="button" data-test="fund" @click="fund">Sign and fund on the trusted surface</button>
      </template>
      <template v-else>
        <span class="badge bad">Not possible yet</span>
        <p>{{ outcome.reason }}</p>
        <p class="muted">Add: {{ outcome.missing.join(", ") }}.</p>
      </template>
    </div>
    <template v-if="!outcome">
      <h2>Or tap one</h2>
      <div class="card list" aria-label="examples">
        <button v-for="e in EXAMPLES" :key="e.say" type="button" class="item" @click="ask(e.say)">
          <span class="dot" :class="e.tone"><svg viewBox="0 0 24 24" aria-hidden="true"><path :d="e.icon" /></svg></span><span class="grow">{{ e.say }}</span>
        </button>
      </div>
    </template>
    <button v-else class="link" type="button" @click="outcome = null; intent = ''">‹ Ask for something else</button>
    </template>
  </section>
</template>
