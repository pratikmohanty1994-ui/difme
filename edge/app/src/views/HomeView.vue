<script setup lang="ts">
import { onMounted, ref } from "vue";
import { money, type BankApi, type LoanAccount, type SavingsAccount, type Txn } from "../bank";

const props = defineProps<{ bank: BankApi }>();
const emit = defineEmits<{ go: [tab: "pay" | "ask" | "mandates"] }>();
const profile = ref<{ name: string; kyc: string; simulated: boolean } | null>(null);
const savings = ref<SavingsAccount[]>([]);
const loans = ref<LoanAccount[]>([]);
const open = ref<SavingsAccount | null>(null);
const txns = ref<Txn[]>([]);

onMounted(async () => {
  [profile.value, savings.value, loans.value] = await Promise.all([props.bank.profile(), props.bank.savings(), props.bank.loans()]);
});

async function show(a: SavingsAccount) {
  open.value = a;
  txns.value = await props.bank.transactions(a.id);
}
const total = () => savings.value.reduce((s, a) => s + a.balance, 0);
const signed = (t: Txn) => (t.type === "deposit" || t.type === "transfer-in" ? "+" : "−");
</script>

<template>
  <section class="view">
    <template v-if="open">
      <div class="topbar"><button class="link" type="button" data-test="back" @click="open = null">‹ Accounts</button></div>
      <div class="card">
        <div class="muted">{{ open.productName }} · {{ open.accountNo }}</div>
        <div class="big num" data-test="account-balance">{{ money(open.balance, open.currency) }}</div>
      </div>
      <h2>Transactions</h2>
      <div class="card">
        <ul class="plain" data-test="txns">
          <li v-for="t in txns" :key="t.id" class="row">
            <span>{{ t.description }}<br /><span class="muted">{{ t.date }}</span></span>
            <span class="num">{{ signed(t) }}{{ money(t.amount, open.currency) }}</span>
          </li>
          <li v-if="!txns.length" class="muted">No transactions yet.</li>
        </ul>
      </div>
    </template>
    <template v-else>
      <div class="topbar">
        <h1 v-if="profile">Hello, {{ profile.name.split(" ")[0] }}</h1>
        <span v-if="profile?.simulated" class="badge" title="A simulation answers until the gateway is wired">simulated</span>
      </div>
      <p v-if="profile" class="muted"><span class="badge ok">KYC</span> {{ profile.kyc }}</p>
      <div class="card">
        <div class="muted">Total in savings</div>
        <div class="big num" data-test="total">{{ money(total()) }}</div>
      </div>
      <div class="chips">
        <button type="button" @click="emit('go', 'pay')">Send money</button>
        <button type="button" @click="emit('go', 'ask')">Ask DIFME to do it</button>
        <button type="button" @click="emit('go', 'mandates')">My mandates</button>
      </div>
      <h2>Accounts</h2>
      <button v-for="a in savings" :key="a.id" type="button" class="card tap row" :data-test="`account-${a.id}`" @click="show(a)">
        <span>{{ a.productName }}<br /><span class="muted">{{ a.accountNo }}</span></span>
        <span class="num">{{ money(a.balance, a.currency) }}</span>
      </button>
      <h2>Loans</h2>
      <div v-for="l in loans" :key="l.id" class="card">
        <div class="row"><span>{{ l.productName }}</span><span class="num">{{ money(l.outstanding, l.currency) }}</span></div>
        <div class="muted">Next EMI {{ money(l.nextDue, l.currency) }} on {{ l.nextDueDate }}</div>
        <div class="bar" :aria-label="`repaid ${Math.round(100 - (100 * l.outstanding) / l.principal)}%`"><span :style="{ width: `${100 - (100 * l.outstanding) / l.principal}%` }" /></div>
      </div>
    </template>
  </section>
</template>
