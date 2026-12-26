<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { money, parseAmount, type BankApi, type Beneficiary, type SavingsAccount } from "../bank";

const props = defineProps<{ bank: BankApi }>();
const accounts = ref<SavingsAccount[]>([]);
const beneficiaries = ref<Beneficiary[]>([]);
const from = ref<number | null>(null);
const to = ref<number | null>(null);
const amount = ref("1000");
const note = ref("");
const message = ref("");
const error = ref("");
const busy = ref(false);

async function load() {
  [accounts.value, beneficiaries.value] = await Promise.all([props.bank.savings(), props.bank.beneficiaries()]);
  from.value ??= accounts.value[0]?.id ?? null;
  to.value ??= beneficiaries.value[0]?.id ?? null;
}
onMounted(load);
const payee = computed(() => beneficiaries.value.find((b) => b.id === to.value));
const short = (minor: number) => money(minor).replace(/\.00$/, "");
const typed = () => { const m = parseAmount(amount.value); return Number.isFinite(m) && m > 0 ? short(m) : ""; };

async function send() {
  error.value = message.value = "";
  const minor = parseAmount(amount.value);
  if (!Number.isFinite(minor) || minor <= 0) { error.value = "enter an amount like 1500 or 1500.50"; return; }
  busy.value = true;
  try {
    const t = await props.bank.transfer(from.value!, to.value!, minor, note.value);
    message.value = `Sent ${money(t.amount)}. ${t.description}.`;
    note.value = "";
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
    <form aria-label="transfer" @submit.prevent="send">
      <div class="people" role="radiogroup" aria-label="to">
        <button v-for="b in beneficiaries" :key="b.id" type="button" role="radio" :aria-checked="b.id === to" :data-test="`to-${b.id}`" @click="to = b.id; message = ''">
          <span class="face" aria-hidden="true">{{ b.name.slice(0, 1) }}</span><strong>{{ b.name.replace(/ \(.*/, "") }}</strong><span class="muted">{{ b.bank }}</span>
        </button>
      </div>
      <div class="card">
        <label for="amount" class="mid">Amount</label>
        <div class="amount">₹<input id="amount" v-model="amount" name="amount" inputmode="decimal" required /></div>
        <div class="chips centre"><button v-for="a in [500, 1000, 5000, 10000]" :key="a" type="button" :aria-pressed="amount === String(a)" @click="amount = String(a)">{{ short(a * 100) }}</button></div>
        <label for="from">From</label>
        <select id="from" v-model="from" name="from" required>
          <option v-for="a in accounts" :key="a.id" :value="a.id">{{ a.productName }} · {{ money(a.balance, a.currency) }}</option>
        </select>
        <label for="note">Note, if you like</label>
        <input id="note" v-model="note" name="note" maxlength="60" />
        <button class="primary" type="submit" :disabled="busy || to === null">Send {{ typed() }}<template v-if="payee"> to {{ payee.name.replace(/ \(.*/, "") }}</template></button>
        <p v-if="payee" class="muted mid">{{ payee.name }} · {{ payee.bank }} {{ payee.accountNo }} · limit {{ short(payee.transferLimit) }}</p>
      </div>
    </form>
    <p v-if="message" class="card" role="status">{{ message }}</p>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
  </section>
</template>

<style scoped>
.people { display: flex; gap: 10px; overflow-x: auto; margin: 18px -18px 0; padding: 4px 18px 8px; scrollbar-width: none; }
.people button { flex: none; width: 128px; display: grid; justify-items: center; gap: 2px; padding: 16px 8px; border-radius: 22px; background: var(--surface); box-shadow: var(--lift); }
.people button[aria-checked="true"] { box-shadow: inset 0 0 0 2px var(--brand); }
.people .muted { font-size: .76rem; font-weight: 500; }
.face { display: grid; place-items: center; width: 52px; height: 52px; margin-bottom: 6px; border-radius: 50%; font-size: 1.25rem; font-weight: 700; color: #fff; background: linear-gradient(150deg, #5872d6, #24408e); }
.people button:nth-child(2n) .face { background: linear-gradient(150deg, #e59a6a, #a14f6c); }
.mid { text-align: center; }
</style>
