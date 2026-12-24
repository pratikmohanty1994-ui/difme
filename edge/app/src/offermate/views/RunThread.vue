<script setup lang="ts">
// One request to the shopper's agent, as a thread: what they asked, each step the agent took (a card per service it
// called and what came back), then what happens next: pick a route, watch the auction, approve, or why it stopped.
import { computed, ref, watch, type Component } from "vue";
import { AlertTriangle, CheckCircle2, Clock, Compass, CreditCard, Gavel, Lock, ShieldCheck, Tag } from "@lucide/vue";
import type { Route, Run } from "../model";
import { offerLine, rupees } from "../money";
import { storeName } from "../stores";
import { ago } from "../context";
import { day } from "../dates";
import ProductArt from "../ui/ProductArt.vue";
import StoreMark from "../ui/StoreMark.vue";

const props = defineProps<{ run: Run; busy: boolean }>();
const emit = defineEmits<{ choose: [routeId: string]; stop: []; approve: []; retry: []; allowance: []; track: [orderId: string] }>();

const ICONS: Record<string, Component> = {
  "Front door": Compass, Catalogue: Tag, "Agent PSP": CreditCard, Mandates: ShieldCheck, Exchange: Gavel, Escrow: Lock,
};
const picked = ref<string | undefined>(props.run.recommended);
watch(() => props.run.recommended, (r) => { picked.value ??= r; });

const chosen = computed<Route | undefined>(() => props.run.routes.find((r) => r.id === props.run.chosen));
const award = computed(() => props.run.deal?.award ?? null);
const topScore = computed(() => Math.max(0.001, ...(props.run.deal?.bids ?? []).map((b) => b.score)));
const pct = (score: number) => ({ width: `${Math.round((score / topScore.value) * 100)}%` });
</script>

<template>
  <article class="om-thread" :aria-label="`Request: ${run.ask}`">
    <p class="om-bubble m-0">{{ run.ask }}</p>

    <div v-if="run.product" class="om-card flat om-row">
      <ProductArt :kind="run.product.kind" small />
      <div class="u-grow u-min0">
        <div class="u-bold u-ellipsis">{{ run.product.name }}</div>
        <div class="om-small om-muted om-row gap-6 mt-2"><StoreMark :store="run.product.store" class="xs" />{{ storeName(run.product.store) }} · {{ rupees(run.product.listMinor) }}</div>
      </div>
    </div>

    <ol class="om-tools" aria-label="What your agent did">
      <li v-for="s in run.steps" :key="s.id" class="om-tool" :class="{ warn: !s.ok }">
        <span class="ic" aria-hidden="true"><component :is="ICONS[s.service] ?? Compass" :size="17" /></span>
        <div class="u-min0">
          <div class="svc">{{ s.service }}</div>
          <div class="t">{{ s.title }}</div>
          <div class="d">{{ s.detail }}</div>
          <div v-if="s.facts?.length" class="facts">
            <div v-for="[k, v] in s.facts" :key="k"><span>{{ k }}</span><b>{{ v }}</b></div>
          </div>
        </div>
      </li>
    </ol>

    <!-- pick a route -->
    <section v-if="run.state === 'CHOOSE'" class="om-card" aria-label="Ways to buy">
      <h3 class="om-h3 mb-12">How should I buy it?</h3>
      <div class="om-stack" role="radiogroup" aria-label="Ways to buy">
        <button v-for="rt in run.routes" :key="rt.id" type="button" class="om-option" role="radio" :aria-checked="picked === rt.id" @click="picked = rt.id">
          <span class="om-radio" />
          <span class="u-grow u-min0">
            <span class="om-row between gap-8">
              <span class="u-bold">{{ rt.kind === "own-card" ? `Your ${rt.card?.bank} card` : `A partner's ${rt.offer.bank} card` }}</span>
              <span v-if="rt.id === run.recommended" class="om-pill brand">Best</span>
            </span>
            <span class="om-small om-muted">{{ offerLine(rt.offer) }}</span><br />
            <template v-if="rt.kind === 'own-card'">
              <span class="om-small">You pay <b class="om-num">{{ rupees(rt.payAtMostMinor) }}</b> · save <b class="u-good om-num">{{ rupees(rt.saveAtLeastMinor) }}</b></span><br />
              <span class="om-small om-muted">Your agent pays with a one-time card credential</span>
            </template>
            <template v-else>
              <span class="om-small">You pay at most <b class="om-num">{{ rupees(rt.payAtMostMinor) }}</b> · save at least <b class="u-good om-num">{{ rupees(rt.saveAtLeastMinor) }}</b></span><br />
              <span class="om-small om-muted">Partners bid; your card is held, then charged when the shop takes payment</span>
            </template>
          </span>
        </button>
      </div>
      <button class="om-btn mt-16" type="button" :disabled="!picked || busy" @click="emit('choose', picked!)">Go with this</button>
    </section>

    <!-- the auction is running -->
    <section v-else-if="run.state === 'AUCTION' || run.state === 'THINKING'" class="om-card" aria-live="polite">
      <div class="om-live"><span class="pulse" />{{ run.state === "AUCTION" ? "Partners are bidding" : "Working on it" }}</div>
      <div class="om-stack mt-14 gap-8" aria-hidden="true">
        <div class="om-skel h-72" />
      </div>
    </section>

    <!-- waiting for the shopper's price -->
    <section v-else-if="run.state === 'WAITING' && run.watch" class="om-card tint" aria-label="Waiting for your price">
      <div class="om-row u-top"><Clock :size="20" class="u-brand" /><span><b>Waiting until you pay {{ rupees(run.watch.maxPayMinor) }} or less</b><br />
        <span class="om-small om-muted">Your agent keeps looking until {{ day(run.watch.untilMs) }}. Last looked {{ ago(run.watch.checkedAtMs) }}. You can close the app.</span></span></div>
      <button class="om-btn small alt mt-14" type="button" :disabled="busy" @click="emit('stop')">Stop waiting</button>
    </section>

    <!-- the deal, waiting for the shopper -->
    <section v-else-if="run.state === 'APPROVE' && chosen" class="om-card" aria-label="The deal">
      <template v-if="award && run.deal">
        <div class="om-row between mb-6">
          <h3 class="om-h3">Auction #{{ run.deal.auctionId }}</h3>
          <span class="om-pill good">Closed in 50 ms</span>
        </div>
        <div class="om-list">
          <div v-for="(b, i) in run.deal.bids" :key="b.nodeRef" class="om-bid" :class="{ win: i === 0 }">
            <span class="rank">{{ i + 1 }}</span>
            <span class="u-min0">
              <span class="om-row gap-6"><b>Partner #{{ b.nodeRef }}</b><span v-if="b.tier === 'COLD_START'" class="om-pill">New</span><span v-if="i === 0" class="om-pill brand">Won</span></span>
              <span class="om-score"><span :style="pct(b.score)" /></span>
            </span>
            <span class="u-right om-small"><b class="om-num">{{ rupees(b.askMinor) }}</b><br /><span class="om-muted om-num">score {{ b.score.toFixed(3) }}</span></span>
          </div>
        </div>
        <hr class="om-divider" />
        <div class="om-kv"><span>Price at the store</span><span>{{ rupees(award.split.listMinor) }}</span></div>
        <div class="om-kv"><span>{{ chosen.offer.bank }} offer</span><span class="good">−{{ rupees(award.split.discountMinor) }}</span></div>
        <div class="om-kv"><span>Partner's yield</span><span>+{{ rupees(award.split.yieldMinor) }}</span></div>
        <div class="om-kv"><span>OfferMate fee</span><span>+{{ rupees(award.split.feeMinor) }}</span></div>
        <div class="om-kv total"><span>You pay</span><span>{{ rupees(award.split.bMinor) }}</span></div>
        <div class="om-kv"><span>You save</span><span class="good">{{ rupees(award.split.buyerSavesMinor) }}</span></div>
        <p class="om-hint mt-8 mb-0">Partner #{{ award.winner.nodeRef }} puts {{ rupees(award.collateralMinor) }} of its deposit at stake. If its card is declined, the next partner buys it. The shop's bill will be in the partner's name.</p>
      </template>
      <template v-else-if="chosen.kind === 'own-card'">
        <h3 class="om-h3 mb-6">Ready to buy</h3>
        <div class="om-kv"><span>Price at the store</span><span>{{ rupees(chosen.payAtMostMinor + chosen.discountMinor) }}</span></div>
        <div class="om-kv"><span>{{ chosen.offer.bank }} offer</span><span class="good">−{{ rupees(chosen.discountMinor) }}</span></div>
        <div class="om-kv total"><span>You pay</span><span>{{ rupees(chosen.payAtMostMinor) }}</span></div>
        <p v-if="chosen.card" class="om-hint mt-8 mb-0">With your {{ chosen.card.network }} card ending {{ chosen.card.last4 }}.</p>
      </template>
      <button class="om-btn mt-16" type="button" :disabled="busy" @click="emit('approve')"><Lock :size="18" />Review and approve</button>
    </section>

    <section v-else-if="run.state === 'DONE'" class="om-card u-bg-good flat">
      <div class="om-row"><CheckCircle2 :size="22" class="u-good" /><b>Your agent is on it.</b></div>
      <button v-if="run.orderId" class="om-btn alt mt-14" type="button" @click="emit('track', run.orderId)">Track the order</button>
    </section>

    <section v-else-if="run.state === 'NEEDS_ALLOWANCE'" class="om-card tint">
      <div class="om-row u-top"><ShieldCheck :size="20" class="u-brand" /><span>{{ run.note }}</span></div>
      <div class="om-grid2 mt-14">
        <button class="om-btn small" type="button" @click="emit('allowance')">Set a budget</button>
        <button class="om-btn small alt" type="button" :disabled="busy" @click="emit('retry')">Ask again</button>
      </div>
    </section>

    <section v-else class="om-card tint">
      <div class="om-row u-top">
        <AlertTriangle :size="20" class="u-none" />
        <span class="om-stack gap-6 u-min0">
          <span v-if="run.state === 'UNSUPPORTED'"><span class="om-pill brand">Coming soon</span></span>
          <span>{{ run.note }}</span>
        </span>
      </div>
    </section>
  </article>
</template>
