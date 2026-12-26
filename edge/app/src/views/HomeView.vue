<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from "vue";
import CrestMark from "../components/CrestMark.vue";
import GoalClimb from "../components/GoalClimb.vue";
import { money, niceDate, type BankApi, type DepositAccount, type LoanAccount, type SavingsAccount, type Txn } from "../bank";
import { startAtTop } from "../scroll";
import { kycStanding, type CredentialApi, type KycStanding } from "../credentials";

const props = defineProps<{ bank: BankApi; credentials?: CredentialApi }>();
const emit = defineEmits<{ go: [tab: "pay" | "ask" | "mandates" | "invest" | "apply"]; account: [open: boolean] }>();
const kyc = ref<KycStanding | null>(null);
const profile = ref<{ name: string; kyc: string; simulated: boolean } | null>(null);
const savings = ref<SavingsAccount[]>([]);
const deposits = ref<DepositAccount[]>([]);
const loans = ref<LoanAccount[]>([]);
const open = ref<SavingsAccount | null>(null);
const txns = ref<Txn[]>([]);

const notice = ref("");
startAtTop(open);
watch(open, (a) => emit("account", a !== null));
onBeforeUnmount(() => emit("account", false));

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
const repaid = (l: LoanAccount) => Math.round(100 - (100 * l.outstanding) / l.principal);
const put = () => total() + deposits.value.reduce((s, d) => s + d.amount, 0);
const DO: { to: "invest" | "pay" | "apply" | "ask"; label: string; test?: string; icon: string }[] = [
  { to: "invest", label: "Invest", test: "go-invest", icon: "M4 19h16M6 16l4-5 4 3 5-8M15 6h4v4" },
  { to: "pay", label: "Send money", icon: "M21 3 10 14M21 3l-7 18-4-7-7-4z" },
  { to: "apply", label: "New account", test: "go-apply", icon: "M3 10 12 4l9 6M5 10v8M10 10v8M14 10v8M19 10v8M3 20h18" },
  { to: "ask", label: "Ask an agent", icon: "M12 3l1.8 4.9L19 9.5l-5.2 1.7L12 16l-1.8-4.8L5 9.5l5.2-1.6zM19 16v4M17 18h4" },
];
const initials = (d: string) => d.replace(/^(Card|From|To):? /, "").slice(0, 1).toUpperCase();
const signed = (t: Txn) => (t.type === "deposit" || t.type === "transfer-in" ? "+" : "−");
</script>

<template>
  <section class="view">
    <template v-if="open">
      <div class="topbar"><button class="link" type="button" data-test="back" @click="open = null">‹ Accounts</button></div>
      <div class="hero plainhero">
        <div class="muted">{{ open.productName }} · {{ open.accountNo }}</div>
        <div class="big num" data-test="account-balance">{{ money(open.balance, open.currency) }}</div>
      </div>
      <h2>Transactions</h2>
      <div class="card list" data-test="txns">
        <div v-for="t in txns" :key="t.id" class="item">
          <span class="dot" :class="{ good: signed(t) === '+' }" aria-hidden="true">{{ initials(t.description) }}</span>
          <span class="grow"><strong>{{ t.description }}</strong><br /><span class="muted">{{ niceDate(t.date) }}</span></span>
          <span class="num" :class="{ in: signed(t) === '+' }">{{ signed(t) }}{{ money(t.amount, open.currency) }}</span>
        </div>
        <p v-if="!txns.length" class="muted">No transactions yet.</p>
      </div>
    </template>
    <template v-else>
      <div class="topbar">
        <div class="brand"><CrestMark /><strong data-test="brand">CrestMate</strong></div>
        <span v-if="profile?.simulated" class="badge" title="A simulation answers until the gateway is wired">simulated</span>
      </div>
      <h1 v-if="profile">Hello, {{ profile.name.split(" ")[0] }}</h1>
      <p v-if="notice" class="card" data-test="notice">{{ notice }}. To open an account, choose “New account”.</p>
      <GoalClimb v-if="!notice" :saved="put()">
        <div class="muted">Total in savings</div>
        <div class="big num" data-test="total">{{ money(total()) }}</div>
      </GoalClimb>
      <div class="do">
        <button v-for="d in DO" :key="d.to" type="button" :data-test="d.test" @click="emit('go', d.to)">
          <span class="dot"><svg viewBox="0 0 24 24" aria-hidden="true"><path :d="d.icon" /></svg></span>{{ d.label }}
        </button>
      </div>
      <p v-if="profile && profile.kyc && !kyc" class="muted kyc"><span class="badge ok">KYC</span> {{ profile.kyc }}</p>
      <div v-if="kyc" class="card" data-test="kyc">
        <div class="row"><span><span class="badge" :class="{ ok: !kyc.capped }">KYC</span> {{ kyc.label }}</span><span v-if="kyc.simulated" class="badge">simulated</span></div>
        <p v-if="kyc.capped" class="muted" data-test="kyc-upgrade">
          Balance up to {{ kyc.balanceCap !== null ? money(kyc.balanceCap) : "a limit" }} until you complete full KYC<template v-if="kyc.upgradeDue"> by {{ niceDate(kyc.upgradeDue) }}</template>.
          A short video call with the bank and an eSign lift the limits; after that date the account is frozen until you do.
        </p>
      </div>
      <template v-if="savings.length">
        <h2>Accounts</h2>
        <div class="card list">
          <button v-for="(a, i) in savings" :key="a.id" type="button" class="item" :data-test="`account-${a.id}`" @click="show(a)">
            <span class="dot"><svg viewBox="0 0 24 24" aria-hidden="true"><path :d="i ? 'M4 8h16v11H4zM9 8V5h6v3M4 13h16' : 'M4 9c0-2 3-4 8-4s8 2 8 4-3 4-8 4-8-2-8-4zM4 9v6c0 2 3 4 8 4s8-2 8-4V9'" /></svg></span>
            <span class="grow"><strong>{{ a.productName }}</strong><br /><span class="muted">•• {{ a.accountNo.slice(-3) }}</span></span>
            <span class="num">{{ money(a.balance, a.currency) }}</span>
          </button>
        </div>
      </template>
      <template v-if="deposits.length">
        <h2>Deposits</h2>
        <div class="card list">
          <div v-for="d in deposits" :key="d.id" class="item" :data-test="`deposit-${d.id}`">
            <span class="dot gold"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 11V8a6 6 0 0 1 12 0v3M5 11h14v9H5zM12 15v2" /></svg></span>
            <span class="grow"><strong>{{ d.productName }}</strong><br /><span class="muted">matures {{ niceDate(d.maturesOn) }}</span></span>
            <span class="num">{{ money(d.amount, d.currency) }}</span>
          </div>
        </div>
      </template>
      <template v-if="loans.length">
        <h2>Loans</h2>
        <div v-for="l in loans" :key="l.id" class="card">
          <div class="row"><strong>{{ l.productName }}</strong><span class="num"><strong>{{ money(l.outstanding, l.currency) }}</strong></span></div>
          <div class="bar" role="img" :aria-label="`repaid ${repaid(l)}%`"><span :style="{ width: `${repaid(l)}%` }" /></div>
          <div class="row muted under"><span>{{ repaid(l) }}% repaid</span><span v-if="l.nextDueDate">Next EMI {{ money(l.nextDue, l.currency) }} · {{ niceDate(l.nextDueDate) }}</span></div>
        </div>
      </template>
    </template>
  </section>
</template>

<style scoped>
.brand { display: flex; align-items: center; gap: 10px; font-size: 1.02rem; letter-spacing: -.02em; }
.do { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 6px; margin: 20px 0 14px; }
.do button { display: flex; flex-direction: column; align-items: center; gap: 8px; padding: 0; background: none; border-radius: 18px; font-size: .78rem; line-height: 1.2; }
.do .dot { width: 58px; height: 58px; border-radius: 20px; background: var(--surface); box-shadow: var(--lift); }
.do svg { width: 25px; height: 25px; }
.kyc { display: flex; align-items: center; justify-content: center; gap: 8px; margin: 0; }
.plainhero { padding: 26px 22px; background: radial-gradient(110% 130% at 100% 0, #8a5a8c 0, transparent 58%), linear-gradient(160deg, #29336e, #0f1737); }
.in { color: var(--good); }
.under { margin-top: 10px; }
</style>
