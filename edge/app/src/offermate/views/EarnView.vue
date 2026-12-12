<script setup lang="ts">
// Earn. By default the earner's agent places orders with their card on file, within the rules they set (an exchange
// mandate they can pause or revoke). When no agent can place an order, it shows up under Requests to place by hand.
import { computed, onMounted, ref } from "vue";
import { Bot, CreditCard, Hand, Info, Pause, Play, Plus, ShieldCheck, Trash2, Wallet } from "@lucide/vue";
import { useAction, useApp } from "../context";
import { parseRupees, rupees } from "../money";
import type { Claim, EarnRules, EarnSummary, Earnings, ManualRequest, StoreId } from "../model";
import StoreMark from "../ui/StoreMark.vue";
import AddCardSheet from "./AddCardSheet.vue";
import ClaimSheet from "./ClaimSheet.vue";

const app = useApp();
const { busy, error, run } = useAction();
const sum = ref<EarnSummary | null>(null);
const requests = ref<ManualRequest[]>([]);
const claims = ref<Claim[]>([]);
const earnings = ref<Earnings | null>(null);
const view = ref<"auto" | "requests" | "payouts">("auto");
const adding = ref(false);
const open = ref<Claim | null>(null);
const rules = ref<EarnRules | null>(null);
const perOrder = ref("");
const monthly = ref("");
const upi = ref(app.profile.value?.upiId ?? "");
const pan = ref("");

function take(s: EarnSummary) {
  sum.value = s;
  rules.value = s.rules && { ...s.rules, stores: [...s.rules.stores] };
  perOrder.value = s.rules ? String(s.rules.perOrderMaxMinor / 100) : "";
  monthly.value = s.rules ? String(s.rules.monthlyLimitMinor / 100) : "";
}
async function load() {
  await run(async () => {
    take(await app.api.earn());
    [requests.value, claims.value, earnings.value] = await Promise.all([app.api.requests(), app.api.claims(), app.api.earnings()]);
  });
}
onMounted(load);

const active = computed(() => claims.value.find((c) => c.state === "CLAIMED") ?? null);
const stores = computed(() => app.catalog.value?.stores ?? []);
/** The tallest bar, in px (the chart is 120px with its labels). */
const BAR_PX = 92;
const chart = computed(() => {
  const items = [...(earnings.value?.items ?? [])].reverse().slice(-7);
  const max = Math.max(1, ...items.map((i) => i.earnMinor));
  return items.map((i) => ({ ...i, h: Math.max(6, Math.round((i.earnMinor / max) * BAR_PX)) }));
});

async function added(s: EarnSummary) {
  adding.value = false;
  take(s);
  await app.refreshProfile();
  app.toast("Card added. Your agent is ready.");
  requests.value = (await app.api.requests().catch(() => requests.value));
}
async function save(next: Partial<EarnRules>, done: string) {
  if (!rules.value) return;
  const r = { ...rules.value, perOrderMaxMinor: parseRupees(perOrder.value) ?? 0, monthlyLimitMinor: parseRupees(monthly.value) ?? 0, ...next };
  const s = await run(() => app.api.setRules(r));
  if (s) {
    take(s);
    app.toast(done);
  }
}
function toggleStore(id: StoreId) {
  if (!rules.value) return;
  const has = rules.value.stores.includes(id);
  void save({ stores: has ? rules.value.stores.filter((s) => s !== id) : [...rules.value.stores, id] }, "Stores updated");
}
async function removeCard(id: string) {
  const s = await run(() => app.api.removeCard(id));
  if (s) take(s);
}
async function claim(id: string) {
  const c = await run(() => app.api.claim(id));
  if (c) {
    open.value = c;
    claims.value = [c, ...claims.value];
    requests.value = requests.value.filter((r) => r.id !== id);
  }
}
async function setPayout() {
  const p = await run(() => app.api.setPayout(upi.value));
  if (p) {
    app.profile.value = p;
    app.toast("Payouts will go to " + p.upiId);
  }
}
async function setPan() {
  const p = await run(() => app.api.setPan(pan.value));
  if (p) {
    app.profile.value = p;
    pan.value = "";
    app.toast("PAN saved");
  }
}
</script>

<template>
  <main class="om-page">
    <header class="om-top"><h1 class="om-h1 u-f26 m-0">Earn</h1>
      <span v-if="rules" class="om-pill" :class="rules.status === 'ACTIVE' ? 'good' : 'warn'">{{ rules.status === "ACTIVE" ? "Agent on" : "Paused" }}</span>
    </header>

    <div v-if="!sum" class="om-stack" aria-busy="true"><div class="om-skel h-140 u-r24" /><div class="om-skel h-200" /></div>

    <template v-else-if="!sum.cards.length">
      <section class="om-hero">
        <div class="label">Earn with your credit card</div>
        <div class="big u-f28 u-tight mt-6">Your card's bank offers can pay you.</div>
        <div class="u-dim u-f14 mt-8">Earn {{ 30 }}% of every discount your card unlocks for a shopper.</div>
      </section>
      <section class="om-section om-card">
        <ol class="om-steps">
          <li class="now"><span class="bullet">1</span><div><b>Add your card</b><div class="om-small om-muted">In our payment partner's secure form. We never see the number.</div></div></li>
          <li><span class="bullet">2</span><div><b>Set your limits</b><div class="om-small om-muted">Per order, per month, which stores. Pause any time.</div></div></li>
          <li><span class="bullet">3</span><div><b>Your agent places orders</b><div class="om-small om-muted">The shopper has already paid into escrow. You get your money back plus your earning after delivery.</div></div></li>
        </ol>
      </section>
      <button class="om-btn mt-20" type="button" @click="adding = true"><Plus :size="18" /> Add a card</button>
    </template>

    <template v-else>
      <section class="om-hero" aria-label="Your earnings">
        <div class="label">Earned so far</div>
        <div class="big">{{ rupees(sum.earnedMinor) }}</div>
        <div class="om-row mt-10 gap-18 u-f14">
          <span><span class="u-dim">On the way</span><br /><b class="om-num">{{ rupees(sum.onTheWayMinor) }}</b></span>
          <span><span class="u-dim">Orders</span><br /><b class="om-num">{{ sum.ordersPlaced }}</b></span>
        </div>
      </section>

      <div class="om-seg om-section mt-18" role="tablist" aria-label="Earn">
        <button type="button" role="tab" :aria-selected="view === 'auto'" @click="view = 'auto'">Agent</button>
        <button type="button" role="tab" :aria-selected="view === 'requests'" @click="view = 'requests'">Requests<template v-if="requests.length"> · {{ requests.length }}</template></button>
        <button type="button" role="tab" :aria-selected="view === 'payouts'" @click="view = 'payouts'">Payouts</button>
      </div>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>

      <template v-if="view === 'auto'">
        <div class="om-section-head"><h2 class="om-h2">Your cards</h2><button class="om-btn ghost small" type="button" @click="adding = true"><Plus :size="16" /> Add</button></div>
        <div class="om-stack">
          <div v-for="k in sum.cards" :key="k.id" class="om-card">
            <div class="om-row">
              <span class="om-mark u-cardart"><CreditCard :size="20" /></span>
              <div class="u-grow"><b>{{ k.bank }}</b><div class="om-small om-muted">{{ k.network }} •••• {{ k.last4 }}</div></div>
              <button class="om-icon-btn" type="button" :aria-label="`Remove ${k.bank} card ending ${k.last4}`" @click="removeCard(k.id)"><Trash2 :size="18" /></button>
            </div>
            <div class="om-row between om-small om-muted mt-12 mb-6"><span>Used this month</span><span class="om-num">{{ rupees(k.usedMinor) }} of {{ rupees(k.monthlyLimitMinor) }}</span></div>
            <div class="om-progress"><span :style="{ width: `${Math.min(100, (k.usedMinor / k.monthlyLimitMinor) * 100)}%` }" /></div>
          </div>
        </div>

        <template v-if="rules">
          <div class="om-section-head om-section"><h2 class="om-h2">Your agent's rules</h2></div>
          <div class="om-card">
            <div class="om-row u-top mb-14"><Bot :size="20" class="u-brand" />
              <span class="om-small om-muted">Your agent bids for orders within these rules and pays with your card. It never approves anyone's payment or shares your card.</span>
            </div>
            <div class="om-grid2">
              <div class="om-field"><label for="om-rper">Per order up to (₹)</label><input id="om-rper" v-model="perOrder" class="om-input om-num" inputmode="numeric" /></div>
              <div class="om-field"><label for="om-rmon">Per month up to (₹)</label><input id="om-rmon" v-model="monthly" class="om-input om-num" inputmode="numeric" /></div>
            </div>
            <p class="om-label mt-0 mb-8">Stores</p>
            <div class="om-row u-wrap gap-8 mb-14">
              <button v-for="s in stores" :key="s.id" class="om-chip" type="button" :aria-pressed="rules.stores.includes(s.id)" @click="toggleStore(s.id)">{{ s.name }}</button>
            </div>
            <button type="button" class="om-option mb-14" role="switch" :aria-checked="rules.manual" @click="save({ manual: !rules.manual }, rules.manual ? 'Requests hidden' : 'Requests on')">
              <Hand :size="20" class="om-muted" />
              <span class="u-grow"><b>Also show requests</b><br /><span class="om-small om-muted">Orders your agent can't place, for you to place by hand</span></span>
              <span class="om-radio" />
            </button>
            <div class="om-grid2">
              <button class="om-btn alt" type="button" :disabled="busy" @click="save({ status: rules.status === 'ACTIVE' ? 'PAUSED' : 'ACTIVE' }, rules.status === 'ACTIVE' ? 'Agent paused' : 'Agent on')">
                <component :is="rules.status === 'ACTIVE' ? Pause : Play" :size="18" /> {{ rules.status === "ACTIVE" ? "Pause" : "Resume" }}
              </button>
              <button class="om-btn" type="button" :disabled="busy" @click="save({}, 'Rules saved')">Save rules</button>
            </div>
          </div>
        </template>
      </template>

      <template v-else-if="view === 'requests'">
        <button v-if="active" type="button" class="om-card tap u-ring mb-14" @click="open = active">
          <div class="om-row between"><b>Your order to place</b><span class="om-pill brand">Open</span></div>
          <div class="om-small om-muted mt-4">{{ active.request.product }} · deliver to {{ active.deliverTo.city }}</div>
        </button>
        <div v-if="requests.length" class="om-stack">
          <div v-for="r in requests" :key="r.id" class="om-card">
            <div class="om-row">
              <StoreMark :store="r.store" />
              <div class="u-grow u-min0"><b>{{ r.product }}</b><div class="om-small om-muted">{{ r.bank }} · {{ rupees(r.orderMinor) }} · {{ r.city }}</div></div>
            </div>
            <div class="om-row between mt-14">
              <span><span class="om-small om-muted">You earn</span><br /><b class="om-num u-good u-f18">{{ rupees(r.earnMinor) }}</b></span>
              <button class="om-btn small" type="button" :disabled="busy || !!active" @click="claim(r.id)">Place it · {{ r.claimMinutes }} min</button>
            </div>
          </div>
        </div>
        <div v-else class="om-empty"><span class="ring"><Hand :size="26" /></span>
          {{ rules?.manual ? "No requests for your cards right now. We'll let you know." : "Turn on “Also show requests” under Agent to see them." }}
        </div>
        <p class="om-small om-muted om-row mt-16 u-top"><Info :size="16" class="u-none" /> The shopper's address is shown only after you claim, and only until you place it. Use a card of the offer's bank; the amount can't be more than the request.</p>
      </template>

      <template v-else>
        <div class="om-card">
          <div class="om-section-head mb-4"><h2 class="om-h2">Per order</h2></div>
          <div v-if="chart.length" class="om-bars" role="img" :aria-label="`Earnings on your last ${chart.length} orders`">
            <div v-for="c in chart" :key="c.orderId"><div class="bar" :class="{ soft: c.state === 'ON_THE_WAY' }" :style="{ height: `${c.h}px` }" /><span class="om-num">{{ rupees(c.earnMinor) }}</span></div>
          </div>
          <p v-else class="om-small om-muted">Your earnings show up here after your first order.</p>
        </div>

        <div class="om-card om-section">
          <div class="om-row mb-12"><Wallet :size="20" class="u-brand" /><h2 class="om-h2">UPI ID for payouts</h2></div>
          <div v-if="app.profile.value?.payoutVerified" class="om-row between"><b>{{ app.profile.value.upiId }}</b><span class="om-pill good"><ShieldCheck :size="12" /> In your name</span></div>
          <div class="om-field mt-12 mb-10"><label for="om-upi2">{{ app.profile.value?.upiId ? "Change UPI ID" : "UPI ID" }}</label>
            <input id="om-upi2" v-model="upi" class="om-input" autocapitalize="none" spellcheck="false" placeholder="name@bank" /></div>
          <button class="om-btn alt" type="button" :disabled="busy" @click="setPayout">Verify and save</button>
          <p class="om-hint mt-10 mb-0">Payouts go only to a UPI ID in your own name.</p>
        </div>

        <div class="om-card om-section">
          <h2 class="om-h2 mb-6">PAN</h2>
          <p class="om-small om-muted mt-0 mb-12">Needed before payouts: TDS is deducted from rewards as the law requires.</p>
          <div v-if="app.profile.value?.panMasked" class="om-row between"><b class="om-num">{{ app.profile.value.panMasked }}</b><span class="om-pill good">Saved</span></div>
          <template v-else>
            <div class="om-field"><label for="om-pan">PAN</label><input id="om-pan" v-model="pan" class="om-input" autocapitalize="characters" maxlength="10" spellcheck="false" /></div>
            <button class="om-btn alt" type="button" :disabled="busy || pan.length !== 10" @click="setPan">Save PAN</button>
          </template>
        </div>

        <div class="om-card om-section">
          <h2 class="om-h2 mb-4">History</h2>
          <div class="om-list">
            <div v-for="e in earnings?.items ?? []" :key="e.orderId" class="om-li">
              <span class="grow"><span class="title">{{ e.product }}</span><br /><span class="sub">{{ e.state === "EARNED" ? "Earned" : "On the way, after delivery" }}</span></span>
              <b class="om-num" :class="{ 'u-good': e.state === 'EARNED' }">+{{ rupees(e.earnMinor) }}</b>
            </div>
            <div v-for="p in earnings?.payouts ?? []" :key="p.id" class="om-li">
              <span class="grow"><span class="title">Paid to {{ p.upiId }}</span><br /><span class="sub">TDS {{ rupees(p.tdsMinor) }}</span></span>
              <b class="om-num">{{ rupees(p.amountMinor) }}</b>
            </div>
            <p v-if="!earnings?.items.length && !earnings?.payouts.length" class="om-small om-muted">Nothing yet.</p>
          </div>
        </div>
      </template>
    </template>

    <AddCardSheet v-if="adding" @close="adding = false" @added="added" />
    <ClaimSheet v-if="open && sum" :claim="open" :cards="sum.cards" @close="open = null" @changed="load" />
  </main>
</template>
