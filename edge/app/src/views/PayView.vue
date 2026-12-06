<script setup lang="ts">
import { onMounted, ref } from "vue";
import { money, parseAmount, type BankApi, type Beneficiary, type SavingsAccount } from "../bank";

const props = defineProps<{ bank: BankApi }>();
const accounts = ref<SavingsAccount[]>([]);
const beneficiaries = ref<Beneficiary[]>([]);
const from = ref<number | null>(null);
const to = ref<number | null>(null);
const amount = ref("");
const note = ref("");
const message = ref("");
const error = ref("");
const busy = ref(false);

async function load() {
  [accounts.value, beneficiaries.value] = await Promise.all([props.bank.savings(), props.bank.beneficiaries()]);
  from.value ??= accounts.value[0]?.id ?? null;
}
onMounted(load);

async function send() {
  error.value = message.value = "";
  const minor = parseAmount(amount.value);
  if (!Number.isFinite(minor) || minor <= 0) { error.value = "enter an amount like 1500 or 1500.50"; return; }
  busy.value = true;
  try {
    const t = await props.bank.transfer(from.value!, to.value!, minor, note.value);
    message.value = `Sent ${money(t.amount)}. ${t.description}.`;
    amount.value = note.value = "";
    await load();
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <section class="view">
    <h1>Send money</h1>
    <p class="muted">Account to account. Cards stay on the card rails; this never uses UPI.</p>
    <form class="card" aria-label="transfer" @submit.prevent="send">
      <label for="from">From</label>
      <select id="from" v-model="from" name="from" required>
        <option v-for="a in accounts" :key="a.id" :value="a.id">{{ a.productName }} · {{ money(a.balance, a.currency) }}</option>
      </select>
      <label for="to">To</label>
      <select id="to" v-model="to" name="to" required>
        <option :value="null" disabled>Choose a beneficiary</option>
        <option v-for="b in beneficiaries" :key="b.id" :value="b.id">{{ b.name }} · {{ b.bank }} {{ b.accountNo }}</option>
      </select>
      <label for="amount">Amount (₹)</label>
      <input id="amount" v-model="amount" name="amount" inputmode="decimal" placeholder="0.00" required />
      <label for="note">Note</label>
      <input id="note" v-model="note" name="note" maxlength="60" />
      <button class="primary" type="submit" :disabled="busy || to === null">Send</button>
    </form>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
    <h2>Beneficiaries</h2>
    <div class="card">
      <ul class="plain">
        <li v-for="b in beneficiaries" :key="b.id" class="row">
          <span>{{ b.name }}<br /><span class="muted">{{ b.bank }} · {{ b.accountNo }}</span></span>
          <span class="muted num">limit {{ money(b.transferLimit) }}</span>
        </li>
      </ul>
    </div>
  </section>
</template>
