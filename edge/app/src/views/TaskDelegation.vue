<script setup lang="ts">
// The market route against the real exchange (ADR-038 B7): the customer first sets a limit (an open mandate signed on
// this device; every funding is checked against it), then drafts at the front door, read the audit, sign the audited
// spec on this device, then award, fund from the customer's own savings account, follow the receipts, or take the
// refund after expiry. Every step is a tap by the customer; nothing here signs or pays on its own.
import { computed, onMounted, ref } from "vue";
import { money, parseAmount, toMinor, type BankApi, type SavingsAccount } from "../bank";
import type { Decision, Delegation, Limit, LimitDraft, TaskView, Template } from "../delegation";

const props = defineProps<{ delegation: Delegation; bank: BankApi; now?: () => number }>();
const now = () => (props.now ?? Date.now)();

const templates = ref<Template[]>([]);
const limit = ref<Limit | null>(null);
const limitDraft = ref<LimitDraft | null>(null);
const perTask = ref("");
const total = ref("");
const limitDays = ref(90);
const ready = ref(false);
const accounts = ref<SavingsAccount[]>([]);
const chosen = ref("");
const objective = ref("");
const params = ref<Record<string, number>>({});
const bond = ref("0");
const days = ref(7);
const decision = ref<Decision | null>(null);
const task = ref<TaskView | null>(null);
const validations = ref<unknown[]>([]);
const fromAccount = ref(0);
const error = ref("");
const busy = ref(false);

const template = computed(() => templates.value.find((t) => key(t) === chosen.value));
const expired = computed(() => !!task.value && now() / 1000 > task.value.expires_at);
const ended = computed(() => !!task.value && ["COMPLETED", "REJECTED", "EXPIRED"].includes(task.value.state));

function key(t: Template) {
  return `${t.pack}/${t.template}`;
}

function pick() {
  const t = template.value;
  params.value = t ? Object.fromEntries(Object.entries(t.params).map(([k, p]) => [k, p.min])) : {};
}

async function step(f: () => Promise<void>) {
  error.value = "";
  busy.value = true;
  try {
    await f();
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  } finally {
    busy.value = false;
  }
}

onMounted(() =>
  step(async () => {
    [templates.value, limit.value, accounts.value] = await Promise.all([props.delegation.templates(), props.delegation.limit(), props.bank.savings()]);
    ready.value = true;
    accounts.value = accounts.value.filter((a) => a.active);
    fromAccount.value = accounts.value[0]?.id ?? 0;
  }),
);

const draftLimit = () =>
  step(async () => {
    const most = parseAmount(perTask.value), all = parseAmount(total.value);
    if (!(most > 0) || !(all >= most)) throw new Error("the total is at least the most for one task");
    limitDraft.value = await props.delegation.draftLimit(most, all, limitDays.value);
  });
const approveLimit = () =>
  step(async () => {
    limit.value = await props.delegation.approveLimit(limitDraft.value!);
    limitDraft.value = null;
  });
const revokeLimit = () =>
  step(async () => {
    limit.value = await props.delegation.revokeLimit(limit.value!.mandate_id);
    decision.value = null;
  });

const draft = () =>
  step(async () => {
    const t = template.value;
    if (!t) throw new Error("choose what kind of work this is");
    task.value = null;
    decision.value = await props.delegation.draft({
      openMandateId: limit.value!.mandate_id, objective: objective.value.trim(), pack: t.pack, template: t.template,
      params: { ...params.value }, bondMinor: toMinor(bond.value || "0"), expiresAt: Math.floor(now() / 1000) + days.value * 86_400,
    });
  });

const open = () =>
  step(async () => {
    task.value = await props.delegation.open(decision.value!);
  });
const refresh = () =>
  step(async () => {
    const r = await props.delegation.task(task.value!.task_id);
    task.value = r.task;
    validations.value = r.validations;
  });
const award = () =>
  step(async () => {
    task.value = await props.delegation.award(task.value!.task_id);
  });
const fund = () =>
  step(async () => {
    task.value = await props.delegation.fund(task.value!, fromAccount.value);
    limit.value = await props.delegation.limit();
  });
const refund = () =>
  step(async () => {
    task.value = await props.delegation.refund(task.value!.task_id);
    await refresh();
  });
</script>

<template>
  <section aria-label="exchange request">
    <template v-if="ready && !limit">
      <form v-if="!limitDraft" class="card" aria-label="limit" @submit.prevent="draftLimit">
        <h2>First, set your limit</h2>
        <p class="muted">DIFME can lock money for work on the exchange only within this limit. You can revoke it at any time.</p>
        <label for="per-task">Most for one task (₹)</label>
        <input id="per-task" v-model="perTask" inputmode="decimal" required />
        <label for="total">Most in total (₹)</label>
        <input id="total" v-model="total" inputmode="decimal" required />
        <label for="limit-days">Lasts (days)</label>
        <input id="limit-days" v-model.number="limitDays" type="number" min="1" max="365" required />
        <button class="primary" type="submit" :disabled="busy">Review</button>
      </form>
      <div v-else class="card" data-test="limit-review">
        <h2>Your limit</h2>
        <dl class="kv">
          <dt>One task</dt><dd class="num">up to {{ money(limitDraft.mandate.policy_constraints.max_order_minor, limitDraft.mandate.policy_constraints.currency) }}</dd>
          <dt>In total</dt><dd class="num">up to {{ money(limitDraft.mandate.policy_constraints.cap_minor, limitDraft.mandate.policy_constraints.currency) }}</dd>
          <dt>Until</dt><dd>{{ new Date(limitDraft.mandate.exp * 1000).toLocaleDateString() }}</dd>
        </dl>
        <p>{{ limitDraft.terms }}</p>
        <button class="primary" type="button" data-test="approve-limit" :disabled="busy" @click="approveLimit">Approve and sign on this device</button>
        <button type="button" :disabled="busy" @click="limitDraft = null">Change</button>
      </div>
    </template>

    <div v-if="limit" class="card" data-test="limit">
      <dl class="kv">
        <dt>Left of your limit</dt><dd class="num">{{ money(limit.left_minor, limit.currency) }} of {{ money(limit.total_minor, limit.currency) }}</dd>
        <dt>One task</dt><dd class="num">up to {{ money(limit.per_task_minor, limit.currency) }}</dd>
        <dt>Until</dt><dd>{{ new Date(limit.expires_at * 1000).toLocaleDateString() }}</dd>
      </dl>
      <button type="button" data-test="revoke-limit" :disabled="busy" @click="revokeLimit">Revoke</button>
    </div>

    <form v-if="limit" class="card" aria-label="draft" @submit.prevent="draft">
      <label for="objective">What should be done?</label>
      <textarea id="objective" v-model="objective" rows="3" maxlength="4000" required />
      <label for="template">Kind of work</label>
      <select id="template" v-model="chosen" required @change="pick">
        <option value="" disabled>Choose</option>
        <option v-for="t in templates" :key="key(t)" :value="key(t)">{{ t.title }} (checked at tier {{ t.tier }})</option>
      </select>
      <template v-if="template">
        <template v-for="(p, name) in template.params" :key="name">
          <label :for="`p-${name}`">{{ p.description }}</label>
          <input :id="`p-${name}`" v-model.number="params[name]" type="number" :min="p.min" :max="p.max" step="1" required />
        </template>
      </template>
      <label for="bond">Provider's bond (₹)</label>
      <input id="bond" v-model="bond" inputmode="decimal" pattern="\d+(\.\d{1,2})?" required />
      <label for="days">Expires after (days)</label>
      <input id="days" v-model.number="days" type="number" min="1" max="30" required />
      <button class="primary" type="submit" :disabled="busy">Draft the request</button>
    </form>
    <p v-if="error" role="alert" class="error">{{ error }}</p>

    <div v-if="decision && !task" class="card" data-test="decision">
      <template v-if="decision.status === 'draft' && decision.spec">
        <span class="badge ok">Audited draft</span>
        <p>{{ decision.reason }}</p>
        <dl class="kv">
          <dt>Fee ceiling</dt><dd class="num">{{ money(decision.spec.max_fee_minor, decision.spec.currency) }}</dd>
          <dt>Provider bond</dt><dd class="num">{{ money(decision.spec.collateral_bond_minor, decision.spec.currency) }}</dd>
          <dt>Checked at</dt><dd>Tier {{ decision.spec.verification.tier }}</dd>
          <dt>Expires</dt><dd>{{ new Date(decision.spec.expires_at * 1000).toLocaleString() }}</dd>
          <dt>Digest</dt><dd><code>{{ decision.spec_digest }}</code></dd>
        </dl>
        <ul v-if="decision.audit?.findings.length"><li v-for="f in decision.audit.findings" :key="f">{{ f }}</li></ul>
        <p class="muted">{{ decision.audit?.caveat }}</p>
        <button class="primary" type="button" data-test="sign" :disabled="busy" @click="open">Sign on this device and open</button>
      </template>
      <template v-else-if="decision.status === 'needs_changes'">
        <span class="badge bad">Needs changes</span>
        <p>{{ decision.reason }}</p>
        <ul data-test="counterexamples"><li v-for="c in decision.audit?.counterexamples ?? []" :key="c.id">{{ c.description }}</li></ul>
      </template>
      <template v-else>
        <span class="badge bad">{{ decision.route === "in_house" ? "DIFME's own agents do this" : "Not possible yet" }}</span>
        <p>{{ decision.reason }}</p>
        <p v-if="decision.missing.length" class="muted">Add: {{ decision.missing.join(", ") }}.</p>
      </template>
    </div>

    <div v-if="task" class="card" data-test="task">
      <span class="badge" :class="{ ok: task.state === 'COMPLETED', bad: task.state === 'REJECTED' || task.state === 'EXPIRED' }">{{ task.state }}</span>
      <dl class="kv">
        <dt>Task</dt><dd><code>{{ task.task_id }}</code></dd>
        <dt>Provider</dt><dd>{{ task.provider ?? "bids are sealed until the window closes" }}</dd>
        <dt v-if="task.fee_minor != null">Agreed fee</dt><dd v-if="task.fee_minor != null" class="num" data-test="agreed-fee">{{ money(task.fee_minor) }}</dd>
        <dt>Fee ceiling</dt><dd class="num">{{ money(task.max_fee_minor) }}</dd>
        <dt v-if="task.paid_minor">Paid</dt><dd v-if="task.paid_minor" class="num">{{ money(task.paid_minor) }}</dd>
        <dt v-if="task.refunded_minor">Refunded</dt><dd v-if="task.refunded_minor" class="num">{{ money(task.refunded_minor) }}</dd>
        <dt v-if="task.slashed_minor">Bond to you</dt><dd v-if="task.slashed_minor" class="num">{{ money(task.slashed_minor) }}</dd>
        <dt v-if="task.receipt_id">Receipt</dt><dd v-if="task.receipt_id"><code>{{ task.receipt_id }}</code></dd>
      </dl>
      <p v-if="validations.length" data-test="validations">{{ validations.length }} verification record(s).</p>
      <button v-if="task.state === 'OPEN' && !task.provider" type="button" data-test="award" :disabled="busy" @click="award">Award to the best bid</button>
      <div v-else-if="task.state === 'OPEN'" class="stack">
        <label for="from">Lock the fee ceiling on</label>
        <select id="from" v-model.number="fromAccount">
          <option v-for="a in accounts" :key="a.id" :value="a.id">{{ a.productName }} {{ a.accountNo }} ({{ money(a.balance, a.currency) }})</option>
        </select>
        <button class="primary" type="button" data-test="fund" :disabled="busy || !fromAccount" @click="fund">Lock {{ money(task.max_fee_minor) }} and fund</button>
        <p class="muted">The amount is held on your account, not moved; only what the provider is paid leaves it once the work is verified.</p>
      </div>
      <button v-if="!ended && expired" type="button" data-test="refund" :disabled="busy" @click="refund">Take the refund</button>
      <button type="button" data-test="refresh" :disabled="busy" @click="refresh">Refresh</button>
    </div>
  </section>
</template>
