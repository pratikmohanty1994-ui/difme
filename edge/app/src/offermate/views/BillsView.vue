<script setup lang="ts">
// Bills: the accounts the shopper added, this month's bill of each, and the one monthly limit per account that they agree to
// in their bank's app. Inside it their agents pay every month without asking again; above it the bill is left to them.
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ChevronLeft, Droplets, Plus, ReceiptText, Trash2, Wifi, Zap } from "@lucide/vue";
import { useAction, useApp } from "../context";
import { LIMITS } from "../limits";
import type { Bill, Billers } from "../model";
import { parseRupees, rupees } from "../money";
import Sheet from "../ui/Sheet.vue";

const emit = defineEmits<{ back: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const data = ref<Billers | null>(null);
const adding = ref(false);
const billerId = ref("");
const account = ref("");
const limiting = ref<Bill | null>(null);
const removing = ref<Bill | null>(null);
const limit = ref("");

const load = async () => { data.value = (await app.api.bills().catch(() => null)) ?? data.value; };
// the bank's app was in front, or the agents paid meanwhile
const seen = () => { if (!document.hidden) void load(); };
let poll: ReturnType<typeof setInterval> | undefined;
onMounted(async () => {
  data.value = (await run(() => app.api.bills())) ?? null;
  document.addEventListener("visibilitychange", seen);
  poll = setInterval(() => { if (data.value?.bills.some((b) => b.permission === "ASKED" || b.due?.state === "WAITING" || b.due?.state === "PAYING")) void load(); }, 4000);
});
onBeforeUnmount(() => {
  document.removeEventListener("visibilitychange", seen);
  clearInterval(poll);
});

const biller = computed(() => data.value?.billers.find((b) => b.id === billerId.value));
/** The demo's own account at the biller picked. */
const usual = () => { const me = app.api.demo?.me, b = biller.value; return (me && b && me.accounts[b.category as keyof typeof me.accounts]) || ""; };
watch(billerId, () => { account.value = usual(); });
const minor = computed(() => parseRupees(limit.value));
const fits = computed(() => minor.value !== null && minor.value >= LIMITS.bill.min && minor.value <= LIMITS.bill.max);
const ICONS: Record<string, unknown> = { electricity: Zap, water: Droplets, broadband: Wifi };
const day = (d: string) => new Date(`${d}T00:00:00Z`).toLocaleDateString("en-IN", { day: "numeric", month: "short", timeZone: "UTC" });
const PILL = { DUE: ["Due", "warn"], WAITING: ["Confirm in your bank's app", "warn"], PAYING: ["Being paid", "brand"], PAID: ["Paid", "good"], REFUSED: ["Money going back", "bad"] } as const;

function startAdding() {
  billerId.value = data.value?.billers[0]?.id ?? "";
  account.value = usual();
  adding.value = true;
}
async function add() {
  const b = await run(() => app.api.addBill(billerId.value, account.value.trim()));
  if (!b) return;
  adding.value = false;
  await load();
  if (b.due) askLimit(b);
}
/** Suggests room for a dearer month: the next ₹500 above one and a half times this bill. */
function askLimit(b: Bill) {
  const m = b.limitMinor ?? Math.min(LIMITS.bill.max, Math.ceil(((b.due?.amountMinor ?? LIMITS.bill.min) * 1.5) / 500_00) * 500_00);
  limit.value = (m / 100).toLocaleString("en-IN");
  limiting.value = b;
}
async function setLimit() {
  const b = limiting.value!;
  const ok = await run(async () => {
    const a = await app.api.limitBill(b.id, minor.value!);
    await app.device.openBank(a.approvalUrl);
    return true;
  });
  if (!ok) return;
  limiting.value = null;
  await load();
  if (!app.api.demo) app.toast("Answer in your bank's app, then come back.");
}
async function pay(b: Bill) {
  if (await run(() => app.api.payBill(b.id))) await load();
}
async function remove() {
  const b = removing.value!;
  if (!(await run(async () => { await app.api.removeBill(b.id); return true; }))) return;
  removing.value = null;
  await load();
}
</script>

<template>
  <main class="om-page">
    <button class="om-back" type="button" @click="emit('back')"><ChevronLeft :size="20" />Back</button>
    <header class="mt-8"><h1 class="om-h1 u-f26 m-0">Bills</h1><span class="om-small om-muted">Your agents pay them inside your monthly limit</span></header>
    <p v-if="data?.simulated" class="om-sample" role="note">Simulated: these billers and the bank payments are samples. No real bill is paid and no money moves.</p>
    <p v-if="error && !adding && !limiting && !removing" class="om-error mt-12" role="alert">{{ error }}</p>

    <section v-if="data" class="om-section">
      <div v-if="data.bills.length" class="om-stack">
        <article v-for="b in data.bills" :key="b.id" class="om-card" :aria-label="b.billerName">
          <div class="om-row">
            <span class="om-mark bill1"><component :is="ICONS[b.category] ?? ReceiptText" :size="18" /></span>
            <div class="u-grow u-min0"><b>{{ b.billerName }}</b><br /><span class="om-small om-muted">{{ b.account }}</span></div>
            <button class="om-icon-btn" type="button" :aria-label="`Remove ${b.billerName} ${b.account}`" @click="removing = b"><Trash2 :size="16" /></button>
          </div>
          <div v-if="b.due" class="om-row mt-12">
            <span class="u-grow"><b class="om-num">{{ rupees(b.due.amountMinor) }}</b> <span class="om-small om-muted">{{ b.due.state === "PAID" ? `receipt ${b.due.receipt}` : `by ${day(b.due.dueOn)}` }}</span></span>
            <span class="om-pill" :class="PILL[b.due.state][1]">{{ PILL[b.due.state][0] }}</span>
          </div>
          <p v-else class="om-small om-muted mt-12 mb-0">Nothing is due this month.</p>
          <p v-if="b.due?.reason && b.due.state !== 'PAID'" class="om-hint mt-8 mb-0">{{ b.due.reason }}.</p>
          <p v-if="b.permission === 'ACTIVE'" class="om-hint mt-8 mb-0">Your agents pay up to {{ rupees(b.limitMinor!) }} a month until {{ new Date(b.validUntilMs!).toLocaleDateString("en-IN", { day: "numeric", month: "short", year: "numeric" }) }}.</p>
          <p v-else-if="b.permission === 'ASKED'" class="om-hint mt-8 mb-0">Waiting for your answer in your bank's app.</p>
          <p v-else-if="b.permission === 'ENDED'" class="om-hint mt-8 mb-0">Your limit has ended, so your agents no longer pay this.</p>
          <div v-if="b.due || b.permission === 'ACTIVE'" class="om-row gap-8 mt-12">
            <button v-if="b.permission === 'ACTIVE' && b.due?.state === 'DUE' && b.due.amountMinor <= b.limitMinor!" class="om-btn small" type="button" :disabled="busy" @click="pay(b)">Pay now</button>
            <button class="om-btn small" :class="b.permission === 'ACTIVE' ? 'ghost' : ''" type="button" :disabled="busy" @click="askLimit(b)">{{ b.permission === "ACTIVE" ? "Change limit" : b.permission === "ASKED" ? "Ask again" : "Set monthly limit" }}</button>
          </div>
        </article>
      </div>
      <div v-else class="om-empty"><span class="ring"><ReceiptText :size="26" /></span>Add an account and agree to a monthly limit once. Your agents pay each bill on time.</div>
      <button v-if="data.available" class="om-btn alt mt-16" type="button" @click="startAdding"><Plus :size="18" />Add a bill</button>
      <p v-else class="om-hint mt-16">Paying bills isn't available right now.</p>
    </section>

    <Sheet v-if="adding && data" label="Add a bill" @close="adding = false">
      <h2 class="om-h2 mb-6">Add a bill</h2>
      <p class="om-hint mb-16">The account number goes to the biller and is kept locked. Never enter your Aadhaar number.</p>
      <div class="om-stack mb-16" role="radiogroup" aria-label="Biller">
        <button v-for="b in data.billers" :key="b.id" type="button" class="om-chip" role="radio" :aria-checked="billerId === b.id" :aria-pressed="billerId === b.id" @click="billerId = b.id">{{ b.name }}</button>
      </div>
      <div class="om-field"><label for="om-account">Account number</label><input id="om-account" v-model="account" class="om-input" autocomplete="off" autocapitalize="characters" spellcheck="false" maxlength="30" /></div>
      <p v-if="biller" class="om-hint">It looks like this: {{ biller.accountFormat }}.</p>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
      <button class="om-btn mt-8" type="button" :disabled="busy || !biller || account.trim().length < 4" @click="add">See the bill</button>
    </Sheet>

    <Sheet v-if="limiting" label="Monthly limit" @close="limiting = null">
      <h2 class="om-h2 mb-6">Your monthly limit</h2>
      <p class="om-hint mb-16">{{ limiting.billerName }}, {{ limiting.account }}. This month's bill is {{ limiting.due ? rupees(limiting.due.amountMinor) : "not in yet" }}.</p>
      <div class="om-field"><label for="om-limit">Pay up to, each month (₹)</label><input id="om-limit" v-model="limit" class="om-input" inputmode="decimal" autocomplete="off" /></div>
      <p class="om-card tint om-small m-0">You agree once, in your bank's app. After that your agents pay this one account, once a month, never above the limit, for a year. You can end it here or at your bank any time.</p>
      <p v-if="!fits" class="om-hint">Choose from {{ rupees(LIMITS.bill.min) }} to {{ rupees(LIMITS.bill.max) }}.</p>
      <p v-if="error" class="om-error mt-12" role="alert">{{ error }}</p>
      <button class="om-btn mt-16" type="button" :disabled="busy || !fits" @click="setLimit">Continue in your bank's app</button>
    </Sheet>

    <Sheet v-if="removing" label="Remove this bill" @close="removing = null">
      <h2 class="om-h2 mb-6">Remove this bill?</h2>
      <p class="om-hint mb-16">Your agents stop paying {{ removing.billerName }} {{ removing.account }}, and the permission at your bank ends.</p>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
      <button class="om-btn" type="button" :disabled="busy" @click="remove">Remove</button>
    </Sheet>
  </main>
</template>
