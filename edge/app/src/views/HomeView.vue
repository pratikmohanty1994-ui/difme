<script setup lang="ts">
import { onMounted, ref } from "vue";
import { money, type BankApi, type DepositAccount, type LoanAccount, type SavingsAccount, type Txn } from "../bank";
import { kycStanding, type CredentialApi, type KycStanding } from "../credentials";

const props = defineProps<{ bank: BankApi; credentials?: CredentialApi }>();
const emit = defineEmits<{ go: [tab: "pay" | "ask" | "mandates" | "invest" | "apply"] }>();
const kyc = ref<KycStanding | null>(null);
const profile = ref<{ name: string; kyc: string; simulated: boolean } | null>(null);
const savings = ref<SavingsAccount[]>([]);
const deposits = ref<DepositAccount[]>([]);
const loans = ref<LoanAccount[]>([]);
const open = ref<SavingsAccount | null>(null);
const txns = ref<Txn[]>([]);

const notice = ref("");

onMounted(async () => {
  try {
    [profile.value, savings.value, deposits.value, loans.value] = await Promise.all([props.bank.profile(), props.bank.savings(), props.bank.deposits(), props.bank.loans()]);
  } catch (e) {
    // a signed-in applicant without an account yet (the facade's 404) can still open one from here
    notice.value = e instanceof Error ? e.message : String(e);
    return;
  }
  // the KYC standing comes from the customer's own BankAccountVC, held in the wallet
  if (props.credentials) kyc.value = kycStanding((await props.credentials.list()).credentials);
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
        <div><strong class="muted" data-test="brand">CrestMate</strong><h1 v-if="profile">Hello, {{ profile.name.split(" ")[0] }}</h1></div>
        <span v-if="profile?.simulated" class="badge" title="A simulation answers until the gateway is wired">simulated</span>
      </div>
      <p v-if="notice" class="muted" data-test="notice">{{ notice }}. To open an account, choose “Open an account”.</p>
      <p v-if="profile && profile.kyc && !kyc" class="muted"><span class="badge ok">KYC</span> {{ profile.kyc }}</p>
      <div v-if="kyc" class="card" data-test="kyc">
        <div class="row"><span><span class="badge" :class="{ ok: !kyc.capped }">KYC</span> {{ kyc.label }}</span><span v-if="kyc.simulated" class="badge">simulated</span></div>
        <p v-if="kyc.capped" class="muted" data-test="kyc-upgrade">
          Balance up to {{ kyc.balanceCap !== null ? money(kyc.balanceCap) : "a limit" }} until you complete full KYC<template v-if="kyc.upgradeDue"> by {{ kyc.upgradeDue }}</template>.
          A short video call with the bank and an eSign lift the limits; after that date the account is frozen until you do.
        </p>
      </div>
      <div class="card">
        <div class="muted">Total in savings</div>
        <div class="big num" data-test="total">{{ money(total()) }}</div>
      </div>
      <div class="chips">
        <button type="button" @click="emit('go', 'pay')">Send money</button>
        <button type="button" @click="emit('go', 'ask')">Ask DIFME to do it</button>
        <button type="button" @click="emit('go', 'mandates')">My mandates</button>
        <button type="button" data-test="go-invest" @click="emit('go', 'invest')">Invest</button>
        <button type="button" data-test="go-apply" @click="emit('go', 'apply')">Open an account</button>
      </div>
      <h2>Accounts</h2>
      <button v-for="a in savings" :key="a.id" type="button" class="card tap row" :data-test="`account-${a.id}`" @click="show(a)">
        <span>{{ a.productName }}<br /><span class="muted">{{ a.accountNo }}</span></span>
        <span class="num">{{ money(a.balance, a.currency) }}</span>
      </button>
      <template v-if="deposits.length">
        <h2>Deposits</h2>
        <div v-for="d in deposits" :key="d.id" class="card row" :data-test="`deposit-${d.id}`">
          <span>{{ d.productName }}<br /><span class="muted">{{ d.accountNo }} · matures {{ d.maturesOn }}</span></span>
          <span class="num">{{ money(d.amount, d.currency) }}</span>
        </div>
      </template>
      <h2>Loans</h2>
      <div v-for="l in loans" :key="l.id" class="card">
        <div class="row"><span>{{ l.productName }}</span><span class="num">{{ money(l.outstanding, l.currency) }}</span></div>
        <div class="muted">Next EMI {{ money(l.nextDue, l.currency) }} on {{ l.nextDueDate }}</div>
        <div class="bar" :aria-label="`repaid ${Math.round(100 - (100 * l.outstanding) / l.principal)}%`"><span :style="{ width: `${100 - (100 * l.outstanding) / l.principal}%` }" /></div>
      </div>
    </template>
  </section>
</template>
