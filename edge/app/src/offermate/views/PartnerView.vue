<script setup lang="ts">
// The buying partner's agent (Investor AI): verify once with a wallet credential, add a card, set a mandate; the agent
// then bids in the exchange's auctions and buys the orders it wins with the partner's card. The command center shows
// what it won and earned, the partner's standing, and lets them pause, resume or revoke each mandate.
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { BadgeCheck, CreditCard, Gavel, Pause, Play, Plus, ShieldCheck, Wallet, XCircle } from "@lucide/vue";
import { ago, startCardEnrolment, useAction, useApp } from "../context";
import { DAY_MS, istDay } from "../dates";
import type { CardRef, Mandate, Partner, PartnerPurchase } from "../model";
import { rupees } from "../money";
import MandateSheet from "./MandateSheet.vue";
import PurchaseCard from "./PurchaseCard.vue";

const app = useApp();
const { busy, error, run } = useAction();
const partner = ref<Partner | null>(null);
const cards = ref<CardRef[]>([]);
const purchases = ref<PartnerPurchase[]>([]);
const making = ref(false);
const DAYS = 14;
const BAR_PX = 92;
let timer: ReturnType<typeof setInterval> | undefined;

async function load() {
  const [p, c, b] = await Promise.all([app.api.partner(), app.api.cards(), app.api.purchases()]);
  partner.value = p;
  purchases.value = b;
  cards.value = c;
}
onMounted(() => {
  void run(load);
  timer = setInterval(() => void load().catch(() => undefined), 3000);
});
onBeforeUnmount(() => clearInterval(timer));

async function verify() {
  const p = await run(async () => {
    const req = await app.api.startKyc();
    await app.device.present(req.link);
    return app.api.kycResult(req.requestId);
  });
  if (p) {
    partner.value = p;
    app.toast("Verified. Only your age check and masked ID were shared.");
  }
}

async function addCard() {
  const done = await run(() => startCardEnrolment(app));
  if (done) await run(load);
  else if (done === false) app.toast("Finish adding the card on the page that opened, then come back.");
}

/** The partner, not the agent, approves the card mandate: on the card's own page, with their passkey. */
async function approveOnCard(m: Mandate) {
  const url = m.cardApproval?.url;
  if (!url) return;
  if (await run(async () => { await app.device.open(url); return true; })) await run(load);
}

async function setStatus(m: Mandate, status: Mandate["status"]) {
  if (await run(() => app.api.setMandateStatus(m.mandateId, status))) await run(load);
}

function created() {
  making.value = false;
  app.toast("One last step: confirm the card. Your agent starts once you have.");
  void run(load);
}

const live = computed(() => (partner.value?.mandates ?? []).filter((m) => m.status !== "REVOKED"));
const totals = computed(() => {
  const ms = partner.value?.mandates ?? [];
  return {
    yield: ms.reduce((s, m) => s + m.yieldEarnedMinor, 0),
    awards: ms.reduce((s, m) => s + m.awards, 0),
    left: live.value.reduce((s, m) => s + m.budgetLeftMinor, 0),
    deposit: live.value.reduce((s, m) => s + m.depositHeldMinor, 0),
  };
});
/** Net yield per IST day, the last DAYS days, oldest first; bar heights in px (CSSOM, no inline style text). */
const chart = computed(() => {
  const by: Record<string, number> = {};
  for (const m of partner.value?.mandates ?? []) for (const [d, v] of Object.entries(m.yieldByDay)) by[d] = (by[d] ?? 0) + v;
  const days = Array.from({ length: DAYS }, (_, i) => istDay(Date.now() - (DAYS - 1 - i) * DAY_MS));
  const max = Math.max(1, ...days.map((d) => by[d] ?? 0));
  return days.map((d) => ({ d, v: by[d] ?? 0, h: { height: `${Math.max(4, Math.round(((by[d] ?? 0) / max) * BAR_PX))}px` }, label: d.slice(8) }));
});
const share = (m: Mandate) => ({ width: `${Math.round((m.budgetLeftMinor / m.budgetTotalMinor) * 100)}%` });
const STATUS: Record<Mandate["status"], [string, string]> = {
  AWAITING_CARD: ["Confirm your card", "warn"], ACTIVE: ["Looking for orders", "good"], PAUSED: ["Paused", "warn"], REVOKED: ["Ended", ""],
};
</script>

<template>
  <main class="om-page">
    <header class="om-top">
      <div><div class="hello">Your card's offers, working for others</div><h1 class="name m-0">Earn</h1></div>
      <span v-if="partner?.kyc.verified" class="om-pill good"><BadgeCheck :size="14" />Verified</span>
    </header>
    <p v-if="error" class="om-error" role="alert">{{ error }}</p>
    <div v-if="!partner" class="om-stack" aria-busy="true"><div class="om-skel h-200" /><div class="om-skel h-110" /></div>

    <!-- getting started -->
    <template v-else-if="!partner.kyc.verified || !partner.mandates.length">
      <div class="om-hero mb-16">
        <div class="label">Buying Partner AI</div>
        <div class="big u-f28 mt-6">Earn on every order your agent wins</div>
        <p class="u-dim om-small mt-8 mb-0">Shoppers without your bank's card want its discount. Your agent buys for them with your card. After delivery you get your money back, plus your earning.</p>
      </div>
      <div class="om-card">
        <ol class="om-steps">
          <li :class="{ done: partner.kyc.verified, now: !partner.kyc.verified }">
            <span class="bullet"><Wallet :size="15" /></span>
            <span class="om-stack gap-6 u-min0">
              <b>Verify with your wallet</b>
              <span class="om-small om-muted">Share that you're an adult and a masked ID from your wallet credential. Never your Aadhaar number.</span>
              <button v-if="!partner.kyc.verified" class="om-btn small u-self-start mt-4" type="button" :disabled="busy || app.device.kind === 'none'" @click="verify">Verify</button>
            </span>
          </li>
          <li :class="{ done: cards.length > 0, now: partner.kyc.verified && !cards.length }">
            <span class="bullet"><CreditCard :size="15" /></span>
            <span class="om-stack gap-6 u-min0">
              <b>Add your card</b>
              <span class="om-small om-muted">On the card network's own page, with your passkey. We keep a token, never the number.</span>
              <span v-for="c in cards" :key="c.ref" class="om-small u-bold">{{ c.bank }} · {{ c.network }} •• {{ c.last4 }}</span>
              <button v-if="partner.kyc.verified" class="om-btn small alt u-self-start mt-4" type="button" :disabled="busy" @click="addCard">{{ cards.length ? "Add another" : "Add a card" }}</button>
            </span>
          </li>
          <li :class="{ now: partner.kyc.verified && cards.length > 0 }">
            <span class="bullet"><Gavel :size="15" /></span>
            <span class="om-stack gap-6 u-min0">
              <b>Set your limits</b>
              <span class="om-small om-muted">How much, the most for one order, the least you want to earn, and your own rules. A 5% deposit is held while it runs and comes back after.</span>
              <button v-if="partner.kyc.verified && cards.length" class="om-btn small u-self-start mt-4" type="button" @click="making = true">Set limits</button>
            </span>
          </li>
        </ol>
      </div>
      <p v-if="app.device.kind === 'none'" class="om-sample">Verify in the OfferMate app on your phone: your wallet is there.</p>
    </template>

    <!-- command center -->
    <template v-else>
      <div class="om-hero">
        <div class="om-row between"><span class="label">Earned so far</span><span class="om-pill">{{ partner.tier === "COLD_START" ? "New partner" : partner.tier === "ENTERPRISE" ? "Enterprise" : "Established" }}</span></div>
        <div class="big">{{ rupees(totals.yield) }}</div>
        <div class="om-grid3 mt-14">
          <div class="om-stat"><span class="v">{{ totals.awards }}</span><span class="k">orders won</span></div>
          <div class="om-stat"><span class="v">{{ partner.verifiedDeliveries }}</span><span class="k">delivered</span></div>
          <div class="om-stat"><span class="v">{{ partner.reputation == null ? "—" : partner.reputation.toFixed(2) }}</span><span class="k">reputation</span></div>
        </div>
      </div>

      <section v-if="purchases.length" class="om-section">
        <h2 class="om-h3 mb-12">Yours to buy now</h2>
        <div class="om-stack"><PurchaseCard v-for="b in purchases" :key="b.id" :purchase="b" @changed="run(load)" /></div>
      </section>

      <section class="om-section">
        <div class="om-section-head"><h2 class="om-h3">Last {{ DAYS }} days</h2><span class="om-small om-muted">earned per day</span></div>
        <div class="om-card">
          <div class="om-bars" role="img" :aria-label="`Earned over the last ${DAYS} days`">
            <div v-for="b in chart" :key="b.d"><div class="bar" :class="{ soft: !b.v }" :style="b.h" /><span>{{ b.label }}</span></div>
          </div>
        </div>
      </section>

      <div class="om-grid2 mt-12">
        <div class="om-card"><div class="om-stat"><span class="v">{{ rupees(totals.left) }}</span><span class="k">left to spend</span></div></div>
        <div class="om-card"><div class="om-stat"><span class="v">{{ rupees(totals.deposit) }}</span><span class="k">deposit held</span></div></div>
      </div>

      <section class="om-section">
        <div class="om-section-head"><h2 class="om-h3">Your cards at work</h2><span class="om-row gap-8"><button class="om-btn ghost small" type="button" @click="app.openMandates()">Manage</button><button class="om-btn small" type="button" @click="making = true"><Plus :size="16" />New</button></span></div>
        <div class="om-stack">
          <div v-for="m in partner.mandates" :key="m.mandateId" class="om-card" :class="{ 'u-off': m.status === 'REVOKED' }">
            <div class="om-row between">
              <span class="om-row gap-8"><span class="om-mark u-cardart"><CreditCard :size="18" /></span><span><b>{{ m.card.bank }} •• {{ m.card.last4 }}</b><br /><span class="om-small om-muted">Day {{ m.ageDays + 1 }} of {{ m.validityDays }}</span></span></span>
              <span class="om-pill" :class="STATUS[m.status][1]">{{ STATUS[m.status][0] }}</span>
            </div>
            <div class="om-progress mt-14" role="img" :aria-label="`${rupees(m.budgetLeftMinor)} of ${rupees(m.budgetTotalMinor)} left`"><span :style="share(m)" /></div>
            <div class="om-row between om-small om-muted mt-6"><span>{{ rupees(m.budgetLeftMinor) }} left of {{ rupees(m.budgetTotalMinor) }}</span><span>≤ {{ rupees(m.maxPerOrderMinor) }} an order</span></div>
            <div class="om-grid3 mt-12">
              <div class="om-stat"><span class="v u-f18">{{ m.awards }}</span><span class="k">won</span></div>
              <div class="om-stat"><span class="v u-f18">{{ rupees(m.yieldEarnedMinor) }}</span><span class="k">earned</span></div>
              <div class="om-stat"><span class="v u-f18">{{ m.minYieldPct }}%</span><span class="k">least to earn</span></div>
            </div>
            <div v-if="m.status !== 'REVOKED'" class="om-grid2 mt-14">
              <button v-if="m.status === 'AWAITING_CARD'" class="om-btn small" type="button" :disabled="busy" @click="approveOnCard(m)"><CreditCard :size="16" />Confirm the card</button>
              <button v-else-if="m.status === 'ACTIVE'" class="om-btn small alt" type="button" :disabled="busy" @click="setStatus(m, 'PAUSED')"><Pause :size="16" />Pause</button>
              <button v-else class="om-btn small alt" type="button" :disabled="busy" @click="setStatus(m, 'ACTIVE')"><Play :size="16" />Resume</button>
              <button class="om-btn small danger" type="button" :disabled="busy" @click="setStatus(m, 'REVOKED')"><XCircle :size="16" />End</button>
            </div>
          </div>
        </div>
      </section>

      <section class="om-section">
        <h2 class="om-h3 mb-12">What your agent did</h2>
        <div class="om-card pt-4 pb-4">
          <div v-if="partner.activity.length" class="om-list">
            <div v-for="(a, i) in partner.activity.slice(0, 12)" :key="i" class="om-li">
              <span class="grow"><span class="om-small">{{ a.text }}</span><br /><span class="sub">{{ ago(a.atMs) }}</span></span>
              <span v-if="a.yieldMinor" class="u-good u-bold om-num">+{{ rupees(a.yieldMinor) }}</span>
            </div>
          </div>
          <div v-else class="om-li"><ShieldCheck :size="18" class="u-brand" /><span class="om-small">Your agent is looking for orders. Wins show up here.</span></div>
        </div>
      </section>
    </template>

    <MandateSheet v-if="making && partner" :notice="partner.notice" @close="making = false" @created="created" />
  </main>
</template>
