<script setup lang="ts">
// Every mandate the person gave their agents, in two separate books: what their agent may buy for them, and what their
// buying agent may buy for other shoppers with their card. Each is followed from its signing to its end: approve with the
// card, pause, resume, change, renew, end, and what was bought under it. Every step is confirmed on this phone.
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { BadgeCheck, ChartColumn, ChevronLeft, ChevronRight, CreditCard, Pause, Pencil, Play, Plus, ReceiptText, RefreshCw, ShieldCheck, UsersRound, XCircle } from "@lucide/vue";
import { useAction, useApp } from "../context";
import { day, daysLeft } from "../budgetRules";
import type { AllowanceRecord, CardRef, Mandate, Partner } from "../model";
import { rupees } from "../money";
import Sheet from "../ui/Sheet.vue";
import LifeLine from "../ui/LifeLine.vue";
import MandateDetail from "./MandateDetail.vue";
import MandateSheet from "./MandateSheet.vue";
import { ownLife, ownState, PARTNER_STATE, partnerLife, SOON_DAYS } from "./mandateState";

const emit = defineEmits<{ back: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const book = ref<"own" | "others">("own");
const records = ref<AllowanceRecord[] | null>(null);
const partner = ref<Partner | null>(null);
const cards = ref<CardRef[]>([]);
const openRecord = ref<string | null>(null);
const openPartner = ref<number | null>(null);
const making = ref(false);
/** What the person is about to end; nothing ends on one tap. */
const ending = ref<{ kind: "own"; id: string } | { kind: "others"; m: Mandate } | null>(null);

async function load() {
  const [r, p, c] = await Promise.all([app.api.allowances(), app.api.partner(), app.api.cards()]);
  records.value = r;
  partner.value = p;
  cards.value = c;
}
const again = () => void load().catch(() => undefined);
let timer: ReturnType<typeof setInterval> | undefined;
onMounted(() => {
  void run(load);
  window.addEventListener("focus", again);
  timer = setInterval(again, 5000);
});
onBeforeUnmount(() => {
  window.removeEventListener("focus", again);
  clearInterval(timer);
});

const now = ref(Date.now());
const current = computed(() => { const r = records.value?.[0]; return r && ["ACTIVE", "PAUSED"].includes(r.allowance.status) ? r : null; });
const past = computed(() => (records.value ?? []).filter((r) => r !== current.value));
const state = (r: AllowanceRecord) => ownState(r.allowance, now.value);
const cardOf = (ref?: string) => cards.value.find((c) => c.ref === ref);
const left = computed(() => (current.value ? Math.max(0, current.value.allowance.monthlyMaxMinor - current.value.allowance.spentMinor) : 0));
const pct = (part: number, whole: number) => ({ width: `${whole ? Math.min(100, Math.round((part / whole) * 100)) : 0}%` });
const ends = computed(() => (current.value ? daysLeft(current.value.allowance.expiresAtMs, now.value) : 0));
const live = computed(() => (partner.value?.mandates ?? []).filter((m) => m.status !== "REVOKED"));
const done = computed(() => (partner.value?.mandates ?? []).filter((m) => m.status === "REVOKED"));
const shownRecord = computed(() => records.value?.find((r) => r.allowance.mandateId === openRecord.value));
const shownPartner = computed(() => partner.value?.mandates.find((m) => m.mandateId === openPartner.value));
const noPhone = computed(() => app.device.kind === "none");

async function pause(r: AllowanceRecord, on: boolean) {
  const id = r.allowance.mandateId;
  const a = await run(async () => {
    const proof = await app.device.confirm(on ? "pause" : "resume", id);
    return on ? app.api.pauseAllowance(id, proof) : app.api.resumeAllowance(id, proof);
  });
  if (!a) return;
  app.allowance.value = a;
  app.toast(on ? "Paused. Your agents buy nothing until you resume." : "Your budget is on again.");
  await run(load);
}
async function approveOnCard(url?: string | null) {
  if (!url) return;
  await run(() => app.device.open(url));
  await run(async () => { app.allowance.value = await app.api.allowance(); await load(); });
}
async function setStatus(m: Mandate, status: Mandate["status"]) {
  if (await run(() => app.api.setMandateStatus(m.mandateId, status))) await run(load);
}
async function end() {
  const e = ending.value;
  if (!e) return;
  if (e.kind === "own") {
    const a = await run(async () => app.api.revokeAllowance(e.id, await app.device.confirm("revoke", e.id)));
    if (!a) return;
    app.allowance.value = a;
  } else if (!(await run(() => app.api.setMandateStatus(e.m.mandateId, "REVOKED")))) return;
  ending.value = null;
  app.toast("Ended. Your agent can't use it any more.");
  await run(load);
}
function change() {
  app.openAllowance(true, () => void run(load));
}
function made() {
  making.value = false;
  void run(load);
}
</script>

<template>
  <main class="om-page">
    <button type="button" class="om-back" @click="emit('back')"><ChevronLeft :size="18" />Back</button>
    <header class="om-row between mt-8 mb-16"><div><h1 class="om-h1 u-f26 m-0">Mandates</h1><span class="om-small om-muted">What your agents may buy, and how long for</span></div><button type="button" class="om-btn small alt fit" @click="app.openReports(book)"><ChartColumn :size="16" />Reports</button></header>

    <div class="om-seg" role="tablist" aria-label="Whose purchases">
      <button type="button" role="tab" :aria-selected="book === 'own'" @click="book = 'own'">For myself</button>
      <button type="button" role="tab" :aria-selected="book === 'others'" @click="book = 'others'">For other shoppers</button>
    </div>
    <p v-if="error && !ending" class="om-error" role="alert">{{ error }}</p>
    <div v-if="!records || !partner" class="om-stack" aria-busy="true"><div class="om-skel h-200" /><div class="om-skel h-110" /></div>

    <div v-else-if="book === 'own'" role="tabpanel" aria-label="For myself">
      <article v-if="current" class="om-hero" :class="{ 'om-hero-off': current.allowance.status === 'PAUSED' }" data-test="own-mandate">
        <div class="om-row between"><span class="label">Left this month</span><span class="om-pill">{{ state(current).label }}</span></div>
        <div class="big mt-6">{{ rupees(left) }}</div>
        <div class="om-progress on-dark mt-12" role="img" :aria-label="`${rupees(current.allowance.spentMinor)} of ${rupees(current.allowance.monthlyMaxMinor)} used this month`"><span :style="pct(current.allowance.spentMinor, current.allowance.monthlyMaxMinor)" /></div>
        <div class="om-row between u-dim om-small mt-6"><span>{{ rupees(current.allowance.spentMinor) }} used of {{ rupees(current.allowance.monthlyMaxMinor) }}</span><span>until {{ day(current.allowance.expiresAtMs) }}</span></div>
        <div class="om-grid3 mt-16">
          <div class="om-stat"><span class="v">{{ rupees(current.allowance.perOrderMaxMinor) }}</span><span class="k">an order, at most</span></div>
          <div class="om-stat"><span class="v">{{ current.purchases.length }}</span><span class="k">{{ current.purchases.length === 1 ? "purchase" : "purchases" }}</span></div>
          <div class="om-stat"><span class="v">•• {{ cardOf(current.allowance.budget?.cardRef)?.last4 ?? "–" }}</span><span class="k">{{ cardOf(current.allowance.budget?.cardRef)?.bank ?? "no card" }}</span></div>
        </div>
      </article>
      <template v-if="current">
        <div class="om-card mt-12"><LifeLine v-bind="ownLife(current)" /></div>
        <p v-if="state(current).next" class="om-strip mt-12" :class="{ warn: state(current).warn }" role="status">
          <ShieldCheck :size="20" /><span class="u-grow">{{ state(current).next }}</span>
          <button v-if="current.allowance.budget?.approvalUrl" type="button" class="om-btn small fit" :disabled="busy" @click="approveOnCard(current.allowance.budget.approvalUrl)">Approve</button>
        </p>
        <p v-if="ends <= SOON_DAYS" class="om-strip warn mt-12" role="status"><RefreshCw :size="20" /><span class="u-grow">Ends in {{ ends }} {{ ends === 1 ? "day" : "days" }}. Renew it so your agents can go on.</span><button type="button" class="om-btn small fit" @click="change">Renew</button></p>
        <div class="om-acts mt-12">
          <button v-if="current.allowance.status === 'ACTIVE'" type="button" :disabled="busy || noPhone" @click="pause(current, true)"><span><Pause :size="20" /></span>Pause</button>
          <button v-else type="button" class="on" :disabled="busy || noPhone" @click="pause(current, false)"><span><Play :size="20" /></span>Resume</button>
          <button type="button" :disabled="noPhone" @click="change"><span><Pencil :size="20" /></span>Change</button>
          <button type="button" @click="openRecord = current.allowance.mandateId"><span><ReceiptText :size="20" /></span>Details</button>
          <button type="button" class="bad" :disabled="busy || noPhone" @click="ending = { kind: 'own', id: current.allowance.mandateId }"><span><XCircle :size="20" /></span>End</button>
        </div>
      </template>
      <div v-else class="om-card om-empty">
        <span class="ring"><ShieldCheck :size="26" /></span>
        <b>No mandate for your own shopping</b>
        <p class="om-small om-muted mt-4">Say what your agents may buy, how much and until when. They keep to it, and you can stop them at any time.</p>
        <button type="button" class="om-btn mt-8" @click="app.openAllowance(true, again)"><Plus :size="18" />Set a budget</button>
      </div>

      <section v-if="past.length" class="om-section" aria-label="Earlier mandates">
        <h2 class="om-h3 mb-6">Earlier</h2>
        <div class="om-card om-list pt-4 pb-4">
          <button v-for="r in past" :key="r.allowance.mandateId" type="button" class="om-li" @click="openRecord = r.allowance.mandateId">
            <span class="grow"><b>{{ rupees(r.allowance.perOrderMaxMinor) }} an order</b><br /><span class="om-small om-muted">{{ day(r.signedAtMs) }} · {{ rupees(r.totalUsedMinor) }} used</span></span>
            <span class="om-pill">{{ state(r).label }}</span><ChevronRight :size="18" class="om-muted" />
          </button>
        </div>
      </section>
      <button type="button" class="om-strip mt-16" @click="app.openBills()"><ReceiptText :size="20" /><span class="u-grow"><b>Bill payments</b><br /><span class="om-small om-muted">A monthly limit for each account, agreed in your bank's app</span></span><ChevronRight :size="18" class="om-muted" /></button>
    </div>

    <div v-else role="tabpanel" aria-label="For other shoppers">
      <template v-if="live.length">
        <article v-for="m in live" :key="m.mandateId" class="om-card mb-12" data-test="partner-mandate">
          <div class="om-row between">
            <span class="om-row gap-8"><span class="om-mark u-cardart"><CreditCard :size="18" /></span><span><b>{{ m.card.bank }} •• {{ m.card.last4 }}</b><br /><span class="om-small om-muted">Day {{ m.ageDays + 1 }} of {{ m.validityDays }}</span></span></span>
            <span class="om-pill" :class="PARTNER_STATE[m.status].tone">{{ PARTNER_STATE[m.status].label }}</span>
          </div>
          <div class="om-stat mt-14"><span class="v u-f26">{{ rupees(m.budgetLeftMinor) }}</span><span class="k">left of {{ rupees(m.budgetTotalMinor) }} to buy for others</span></div>
          <div class="om-progress mt-8" role="img" :aria-label="`${rupees(m.budgetTotalMinor - m.budgetLeftMinor)} of ${rupees(m.budgetTotalMinor)} used`"><span :style="pct(m.budgetTotalMinor - m.budgetLeftMinor, m.budgetTotalMinor)" /></div>
          <LifeLine class="mt-16" v-bind="partnerLife(m, now)" />
          <button v-if="m.status === 'AWAITING_CARD' && m.cardApproval" type="button" class="om-btn mt-14" :disabled="busy" @click="approveOnCard(m.cardApproval.url)"><BadgeCheck :size="18" />Confirm the card</button>
          <div class="om-acts mt-14">
            <button v-if="m.status === 'PAUSED'" type="button" class="on" :disabled="busy" @click="setStatus(m, 'ACTIVE')"><span><Play :size="20" /></span>Resume</button>
            <button v-else type="button" :disabled="busy || m.status !== 'ACTIVE'" @click="setStatus(m, 'PAUSED')"><span><Pause :size="20" /></span>Pause</button>
            <button type="button" @click="openPartner = m.mandateId"><span><ReceiptText :size="20" /></span>Details</button>
            <button type="button" class="bad" :disabled="busy" @click="ending = { kind: 'others', m }"><span><XCircle :size="20" /></span>End</button>
          </div>
        </article>
        <button type="button" class="om-btn alt" @click="making = true"><Plus :size="18" />Add another card</button>
      </template>
      <div v-else class="om-card om-empty">
        <span class="ring"><UsersRound :size="26" /></span>
        <b>You aren't buying for others</b>
        <p class="om-small om-muted mt-4">Let your card's offers work for other shoppers and earn on each order. It has its own limit, apart from your own shopping.</p>
        <button v-if="partner.kyc.verified && cards.length" type="button" class="om-btn mt-8" @click="making = true"><Plus :size="18" />Set a card budget</button>
        <button v-else type="button" class="om-btn mt-8" @click="app.go('partner')">See how it works</button>
      </div>
      <section v-if="done.length" class="om-section" aria-label="Earlier mandates">
        <h2 class="om-h3 mb-6">Earlier</h2>
        <div class="om-card om-list pt-4 pb-4">
          <button v-for="m in done" :key="m.mandateId" type="button" class="om-li" @click="openPartner = m.mandateId">
            <span class="grow"><b>{{ m.card.bank }} •• {{ m.card.last4 }}</b><br /><span class="om-small om-muted">{{ m.awards }} won · {{ rupees(m.yieldEarnedMinor) }} earned</span></span>
            <span class="om-pill">Ended</span><ChevronRight :size="18" class="om-muted" />
          </button>
        </div>
      </section>
    </div>
    <p class="om-hint mt-16">The two are kept apart. What your agent spends for you never uses up what it may spend for others, and the other way round.</p>

    <MandateDetail v-if="shownRecord || shownPartner" :record="shownRecord" :partner="shownPartner" :cards="cards" @close="openRecord = null; openPartner = null" />
    <MandateSheet v-if="making && partner" :notice="partner.notice" @close="making = false" @created="made" />
    <Sheet v-if="ending" label="End this mandate" @close="ending = null; error = ''">
      <h2 class="om-h2 mb-8">End this mandate?</h2>
      <p class="mt-4">Your agent stops at once and the approval on your card is cancelled. Orders already placed go on. This can't be undone, but you can set a new one.</p>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
      <button type="button" class="om-btn danger" :disabled="busy" @click="end">End it now</button>
      <button type="button" class="om-btn ghost mt-4" @click="ending = null; error = ''">Keep it</button>
    </Sheet>
  </main>
</template>
