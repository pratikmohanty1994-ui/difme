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
const EXAMPLES = [
  "Start a ₹5,000 monthly SIP in an index fund",
  "Pay my electricity bill every month",
  "Build a small app that tracks my shop's stock",
  "Make a steel bracket to this drawing",
  "Prove my sorting function always terminates",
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
      <textarea id="intent" v-model="intent" name="intent" rows="3" required />
      <button class="primary" type="submit" :disabled="busy">Ask</button>
    </form>
    <div class="chips" aria-label="examples">
      <button v-for="e in EXAMPLES" :key="e" type="button" @click="ask(e)">{{ e }}</button>
    </div>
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
    </template>
  </section>
</template>
