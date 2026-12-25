<script setup lang="ts">
// The agents' tab. At rest it is the shopper's start page: ask, today's best prices, the stores, requests under way.
// A request opens as a chat: what was asked, what the agents found, the ways to buy, and what they do about it.
import { type Component, computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ArrowUp, ArrowRight, BadgeCheck, Bell, ChevronLeft, ChevronRight, Link2, Luggage, PiggyBank, Pill, Receipt, ShieldCheck, ShoppingBag, ShoppingBasket, Smartphone, Wallet } from "@lucide/vue";
import { AGENTS } from "../agents";
import { areaOf } from "../areas";
import { compare } from "../best";
import { readBill } from "../bills";
import { readWish } from "../bookings";
import { KINDS } from "../concierge";
import { greeting, startCardEnrolment, useAction, useApp } from "../context";
import { useLayer } from "../layers";
import { live as known } from "../live";
import { looksLikeLink, parseLink } from "../links";
import type { Ask, CardRef, Order, Run } from "../model";
import { parseRupees, rupees } from "../money";
import { canReadPages, readPage, type PageProduct } from "../page";
import { BOOKING_SITES, PAY_SITES, PHARMACIES, QUICK, storeName } from "../stores";
import DealCard from "../ui/DealCard.vue";
import ProductArt from "../ui/ProductArt.vue";
import StoreMark from "../ui/StoreMark.vue";
import ApproveSheet from "./ApproveSheet.vue";
import CompareSheet from "./CompareSheet.vue";
import RunThread from "./RunThread.vue";
import WatchSheet from "./WatchSheet.vue";

const props = defineProps<{ incoming: Ask | null; shared: string }>();
const emit = defineEmits<{ taken: [] }>();
const app = useApp();
const { busy, error, run: act } = useAction();

const text = ref("");
const title = ref("");
const price = ref("");
const runs = ref<Run[] | null>(null);
const cards = ref<CardRef[]>([]);
const approving = ref<Run | null>(null);
const watching = ref<{ run: Run; bestMinor: number } | null>(null);
const comparing = ref<{ text: string; sort?: "price" | "rating" } | null>(null);
const asks = new Map<string, Ask>();
let poll: ReturnType<typeof setInterval> | undefined;

const stores = computed(() => app.catalog.value?.stores ?? []);
const shopping = computed(() => stores.value.filter((s) => !QUICK.has(s.id) && !BOOKING_SITES.has(s.id) && !PHARMACIES.has(s.id) && !PAY_SITES.has(s.id)));
const quick = computed(() => stores.value.filter((s) => QUICK.has(s.id)));
const link = computed(() => (looksLikeLink(text.value) ? parseLink(text.value, stores.value) : null));
const badLink = computed(() => looksLikeLink(text.value) && !link.value);
const priceMinor = computed(() => parseRupees(price.value));
const canSend = computed(() => !busy.value && (link.value ? !!priceMinor.value : !badLink.value && text.value.trim().length >= 2));
const current = computed(() => runs.value?.find((r) => r.id === app.runId.value) ?? null);
const LIVE = new Set<Run["state"]>(["THINKING", "CHOOSE", "AUCTION", "APPROVE", "WAITING", "NEEDS_ALLOWANCE"]);
const live = computed(() => (runs.value ?? []).filter((r) => LIVE.has(r.state)).slice(0, 3));
const earlier = computed(() => (runs.value ?? []).filter((r) => !LIVE.has(r.state)).slice(0, 4));
const allowance = computed(() => (app.allowance.value?.status === "ACTIVE" ? app.allowance.value : null));
const paused = computed(() => app.allowance.value?.status === "PAUSED");
const first = computed(() => app.profile.value?.name.split(" ")[0] ?? "");
const tracked = computed(() => (app.catalog.value ? compare({ ...app.catalog.value, products: app.catalog.value.products.filter((p) => p.url) }, cards.value.map((c) => c.bank)).map((g) => g.best).slice(0, 8) : []));
const deals = computed(() => (app.catalog.value ? compare({ ...app.catalog.value, products: app.catalog.value.products.filter((p) => !p.url && areaOf(p) === "shopping") }, cards.value.map((c) => c.bank)).map((g) => g.best).filter((b) => b.saveMinor > 0)
  .sort((a, b) => b.saveMinor / b.product.listMinor - a.saveMinor / a.product.listMinor).slice(0, 8) : []));

/** What comes in minutes, each at its best price. */
const aisle = ref<"grocery" | "medicine">("grocery");
const AISLES = [["grocery", "Groceries"], ["medicine", "Medicines"]] as const;
const nearby = computed(() => (aisle.value === "grocery" ? quick.value : stores.value.filter((s) => PHARMACIES.has(s.id))));
const minutes = computed(() => (app.catalog.value ? compare({ ...app.catalog.value, products: app.catalog.value.products.filter((p) => areaOf(p) === "quick" && p.kind === aisle.value) }, cards.value.map((c) => c.bank)).map((g) => g.best).slice(0, 8) : []));

function minutesOf(kind: "grocery" | "medicine") {
  aisle.value = kind;
  void nextTick(() => document.getElementById("om-minutes")?.scrollIntoView({ behavior: "smooth" }));
}
const TILES: { name: string; icon: Component; open: () => void }[] = [
  { name: "Shopping", icon: ShoppingBag, open: () => app.go("stores") },
  { name: "Groceries", icon: ShoppingBasket, open: () => minutesOf("grocery") },
  { name: "Medicines", icon: Pill, open: () => minutesOf("medicine") },
  ...KINDS.filter((k) => k.id !== "trip").map((k) => ({ name: k.name, icon: k.icon, open: () => app.openBooking({ sort: k.id }) })),
  { name: "Recharges", icon: Smartphone, open: () => app.openPay("mobile") },
  { name: "Bills", icon: Receipt, open: () => app.openPay("electricity") },
];
const SUGGEST = ["Fly to Goa on Saturday for 2", "Dinner tonight for 2", "Recharge my mobile", "Noise-cancelling headphones", "Smartphone, 256 GB", "Running shoes", "Smart TV"];

const close = () => { app.runId.value = null; error.value = ""; };
useLayer(close, () => !!current.value);
watch(link, (l) => { if (l && !title.value) title.value = l.title; });

function put(r: Run, open = true) {
  const list = runs.value ?? [];
  runs.value = list.some((x) => x.id === r.id) ? list.map((x) => (x.id === r.id ? r : x)) : [r, ...list];
  if (open) app.runId.value = r.id;
  follow();
}

/** Looks again while something is moving: often for bids and a countdown, now and then for a price or the start page. */
function follow() {
  clearInterval(poll);
  const r = current.value;
  if (!r) {
    if (live.value.length) poll = setInterval(refresh, 5_000);
    return;
  }
  const soon = r.state === "AUCTION" || (r.state === "CHOOSE" && !!r.goesAtMs);
  if (!soon && r.state !== "WAITING") return;
  poll = setInterval(async () => {
    const next = await app.api.run(r.id).catch(() => null);
    if (!next || app.runId.value !== r.id || (next.state === r.state && next.goesAtMs === r.goesAtMs)) return;
    if (next.state === "DONE") bought();
    put(next);
  }, soon ? 400 : 5_000);
}
watch(() => app.runId.value, follow);

async function refresh() {
  runs.value = (await app.api.runs().catch(() => null)) ?? runs.value;
  follow();
}

/** Bought inside the budget: say so, and show what the budget has left. */
function bought() {
  app.toast("Your agents are buying it, inside your budget.");
  void app.api.allowance().then((a) => { app.allowance.value = a; }).catch(() => undefined);
}

async function send(a: Ask) {
  const r = await act(() => app.api.ask(a));
  if (!r) return;
  if (r.state === "DONE") bought();
  asks.set(r.id, a);
  text.value = title.value = price.value = "";
  put(r);
  window.scrollTo?.({ top: 0 });
}

const pageNote = ref("");
/** What the phone read on the link's page: its offers, rating and code go with the product. */
const page = ref<(PageProduct & { url: string }) | null>(null);
watch(text, () => { pageNote.value = ""; });

/** The shopper asks: their phone opens the page of the link once and fills in what it says. */
async function readFromPage() {
  const l = link.value;
  if (!l) return;
  pageNote.value = "";
  const found = await act(() => readPage(l.url).then((p) => p ?? "none", (e: unknown) => (typeof e === "string" ? e : "none")));
  if (!found || link.value?.url !== l.url) return;
  if (typeof found === "string") {
    pageNote.value = `${found === "none" ? "The page doesn't say its price in a way your phone can read." : found} Type the price you see.`;
    return;
  }
  title.value = found.name;
  page.value = { ...found, url: l.url };
  price.value = String(found.listMinor / 100);
  pageNote.value = found.rating ? `Rated ${found.rating} by ${found.ratings!.toLocaleString("en-IN")} people at the store.` : "Read from the store's page. Please check the price.";
}

/** What isn't a purchase goes straight to its screen: "my orders", "budget", "open Blinkit". */
function shortcut(t: string): boolean {
  const open = /^(?:open|go to|visit)\s+(.+)$/i.exec(t)?.[1].toLowerCase().replace(/\s+/g, "");
  const store = open && stores.value.find((s) => s.name.toLowerCase().replace(/\s+/g, "") === open);
  const bill = store ? null : readBill(t), wish = store || bill ? null : readWish(t);
  if (store) app.openStore(store.id);
  else if (bill) app.openPay(bill);
  else if (wish) app.openBooking(wish);
  else if (/^(my |show |track )*(orders?|deliver(y|ies))$/i.test(t)) app.go("orders");
  else if (/^(my |set |change |show |pause |resume |end )*(budget|mandates?)$/i.test(t)) app.openAllowance();
  else return false;
  text.value = "";
  return true;
}

function submit() {
  if (!canSend.value) return;
  const t = text.value.trim();
  if (link.value) {
    const seen = { url: link.value.url, title: title.value.trim() || link.value.title || "Product from your link", listMinor: priceMinor.value! };
    text.value = title.value = price.value = "";
    void app.look(page.value?.url === seen.url ? { ...page.value, ...seen } : seen);
  }
  else if (!shortcut(t)) void send({ text: t });
}

async function stop() {
  const r = await act(() => app.api.stop(current.value!.id));
  if (r) put(r);
}

async function choose(routeId: string) {
  const r = await act(() => app.api.choose(current.value!.id, routeId));
  if (r) put(r);
}

function again(r: Run): Ask {
  const b = r.product?.booking;
  return b ? { productId: b.productId, date: b.date, people: b.people, ...(b.nights && { nights: b.nights }) } : asks.get(r.id) ?? { text: r.ask };
}

/** "I have this card": it is added on the card company's page, then the request starts again with it. */
async function addCard(bank: string) {
  const r = current.value!;
  const done = await act(() => startCardEnrolment(app, bank));
  if (done === undefined) return;
  if (!done) return app.toast("Finish adding the card on the page that opened, then ask again.");
  cards.value = await app.api.cards().catch(() => cards.value);
  await app.api.stop(r.id).catch(() => undefined);
  await send(again(r));
}

async function watchPrice(maxPayMinor: number) {
  const r = watching.value!.run, a = again(r);
  watching.value = null;
  if (r.state === "CHOOSE") await app.api.stop(r.id).catch(() => undefined);
  if (!("link" in a)) await send({ ...a, maxPayMinor });
}

async function approved(o: Order) {
  const id = approving.value!.id;
  approving.value = null;
  const r = await app.api.run(id).catch(() => null);
  if (r) put(r);
  app.toast("Approved. Your agents are on it.");
  app.openOrder(o.id);
}

onMounted(async () => {
  void app.api.cards().then((c) => { cards.value = c; }).catch(() => undefined);
  const list = await act(() => app.api.runs());
  runs.value = [...(runs.value ?? []), ...(list ?? [])].filter((r, i, all) => all.findIndex((x) => x.id === r.id) === i);
  follow();
});
watch(() => props.incoming, (a) => {
  if (!a) return;
  emit("taken");
  void send(a);
}, { immediate: true });
watch(() => props.shared, (url) => {
  if (!url) return;
  text.value = url;
  emit("taken");
  if (canReadPages()) void nextTick(readFromPage);
}, { immediate: true });
onBeforeUnmount(() => clearInterval(poll));

const PILL: Record<Run["state"], [string, string]> = {
  THINKING: ["Working", "brand"], WAITING: ["Watching the price", "brand"], CHOOSE: ["Pick a way to buy", "warn"], AUCTION: ["Partners are bidding", "brand"], APPROVE: ["Needs your approval", "warn"],
  DONE: ["Bought", "good"], NEEDS_ALLOWANCE: ["Needs a budget", "warn"], NO_DEAL: ["Not bought", ""], UNSUPPORTED: ["Coming soon", ""],
};
</script>

<template>
  <main class="om-page" :class="{ chat: current }">
    <header v-if="current" class="om-top"><button class="om-back" type="button" @click="close"><ChevronLeft :size="20" />Your agents</button></header>
    <header v-else class="om-top">
      <div>
        <div class="hello">{{ greeting() }}{{ first ? `, ${first}` : "" }}</div>
        <h1 class="name m-0">Your AI agents</h1>
      </div>
      <button class="om-icon-btn" type="button" :aria-label="app.unread.value ? `Notifications, ${app.unread.value} new` : 'Notifications'" @click="app.openNotices()">
        <Bell :size="20" /><span v-if="app.unread.value" class="dot" />
      </button>
    </header>

    <RunThread v-if="current" :key="current.id" :run="current" :busy="busy" :cards="cards" @choose="choose" @stop="stop" @approve="approving = current" @retry="send(again(current))"
               @allowance="app.openAllowance()" :paused="paused" @track="app.openOrder" @add-card="addCard" @compare="(sort) => (comparing = { text: current!.product!.name, sort })"
               @watch="(bestMinor) => (watching = { run: current!, bestMinor })" />
    <p v-if="error" class="om-error mt-12" role="alert">{{ error }}</p>

    <form class="om-composer" :class="current ? 'docked' : 'om-card'" @submit.prevent="submit">
      <label for="om-ask" :class="current ? 'om-sr' : 'om-eyebrow'">What can we get for you?</label>
      <div class="om-row gap-8">
        <input id="om-ask" v-model="text" class="om-input u-grow u-min0" :placeholder="current ? 'Ask for something else' : 'A product, a trip or a link'" maxlength="300" autocomplete="off" enterkeyhint="send" />
        <button class="om-send" type="submit" aria-label="Ask your agent" :disabled="!canSend"><ArrowUp :size="22" /></button>
      </div>
      <template v-if="link">
        <div class="om-row gap-8 om-small"><Link2 :size="16" class="u-brand" />A product on <StoreMark :store="link.store" class="xs" /><b>{{ storeName(link.store) }}</b></div>
        <div class="om-grid2">
          <div class="om-field mb-0">
            <label for="om-ask-title">Product</label>
            <input id="om-ask-title" v-model="title" class="om-input" maxlength="80" />
          </div>
          <div class="om-field mb-0">
            <label for="om-ask-price">Price you see (₹)</label>
            <input id="om-ask-price" v-model="price" class="om-input" inputmode="decimal" placeholder="69,999" />
          </div>
        </div>
        <button v-if="canReadPages()" type="button" class="om-btn ghost small" :disabled="busy" @click="readFromPage">Read it from the page</button>
        <p v-if="pageNote" class="om-hint m-0" role="status">{{ pageNote }}</p>
      </template>
      <p v-else-if="badLink" class="om-hint m-0">We don't know that store yet. Paste a link from one of the stores below.</p>
      <div v-else-if="!current" class="om-scroll-x inset pb-0">
        <button type="button" class="om-chip" @click="comparing = { text }">Compare prices</button>
        <button v-for="s in SUGGEST" :key="s" type="button" class="om-chip" @click="text = s; submit()">{{ s }}</button>
      </div>
    </form>

    <template v-if="!current">
      <button class="om-strip mt-12" :class="{ warn: !allowance }" type="button" @click="app.openAllowance()">
        <ShieldCheck :size="22" :class="allowance ? 'u-good' : ''" />
        <span class="u-grow u-min0">
          <template v-if="allowance"><b>Budget {{ rupees(allowance.perOrderMaxMinor) }}</b> an order<br /><span class="om-small om-muted">{{ allowance.budget?.cardStatus === "WAITING" ? "Approve it with your card to let your agents buy" : `${rupees(allowance.monthlyMaxMinor - allowance.spentMinor)} left this month` }}</span></template>
          <template v-else-if="paused"><b>Your budget is paused</b><br /><span class="om-small">Resume it to let your agents buy</span></template>
          <template v-else><b>Set your budget</b><br /><span class="om-small">Once. Then your agents buy without asking each time</span></template>
        </span>
        <ChevronRight :size="18" />
      </button>

      <section v-if="live.length" class="om-section" aria-label="Under way">
        <h2 class="om-h3 mb-12">Under way</h2>
        <div class="om-stack">
          <button v-for="r in live" :key="r.id" type="button" class="om-card tap om-row" @click="app.runId.value = r.id">
            <ProductArt :kind="r.product?.kind ?? 'other'" small />
            <span class="u-grow u-min0"><span class="om-li-title">{{ r.product?.name ?? r.ask }}</span><span class="om-pill mt-4" :class="PILL[r.state][1]">{{ PILL[r.state][0] }}</span></span><ChevronRight :size="18" class="om-muted" />
          </button>
        </div>
      </section>

      <section v-if="tracked.length" class="om-section" aria-label="Prices you follow">
        <div class="om-section-head"><h2 class="om-h3">Prices you follow</h2><button type="button" class="om-link" @click="app.go('stores')">Live offers</button></div>
        <div class="om-scroll-x"><DealCard v-for="b in tracked" :key="b.product.id" :best="b" @open="app.openProduct(b.product.id)" /></div>
      </section>

      <section class="om-section om-card" aria-label="Concierge">
        <h2 class="om-h3">One concierge for everything you pay for</h2>
        <p class="om-hint mt-4 mb-14">Pick one, or just say it above. Every coupon and card offer is counted.</p>
        <div class="om-tiles">
          <button v-for="t in TILES" :key="t.name" type="button" class="om-tile" @click="t.open()"><span class="om-mark lg book"><component :is="t.icon" :size="24" /></span>{{ t.name }}</button>
        </div>
        <button type="button" class="om-strip mt-16" @click="app.openBooking({ sort: 'trip' })"><Luggage :size="22" class="u-brand" /><span class="u-grow"><b>Plan a whole trip</b><br /><span class="om-small om-muted">Travel, hotel, dinner and cabs in one go, inside your budget</span></span><ChevronRight :size="18" /></button>
      </section>

      <section class="om-section om-dual" aria-label="Two ways to gain">
        <button type="button" class="save" @click="app.openReports('own')"><PiggyBank :size="22" /><b>Save on what you buy</b><span>Your agents find the lowest price and pay it for you</span><i>See your savings<ArrowRight :size="14" /></i></button>
        <button type="button" class="earn" @click="app.go('partner')"><Wallet :size="22" /><b>Earn on what others buy</b><span>Your card's unused offers save someone money. You get a share</span><i>Start earning<ArrowRight :size="14" /></i></button>
      </section>

      <section v-if="deals.length" class="om-section" :aria-label="app.catalog.value?.sample ? 'Try it with an example' : 'Best prices today'">
        <div class="om-section-head"><h2 class="om-h3">{{ app.catalog.value?.sample ? "Try it with an example" : "Best prices today" }}</h2><button type="button" class="om-link" @click="comparing = { text: '' }">See all</button></div>
        <div class="om-scroll-x"><DealCard v-for="b in deals" :key="b.product.id" :best="b" @open="app.openProduct(b.product.id)" /></div>
      </section>

      <section v-if="quick.length" class="om-section" aria-label="In minutes">
        <div id="om-minutes" class="om-section-head"><h2 class="om-h3">In minutes</h2><button type="button" class="om-link" @click="comparing = { text: aisle === 'grocery' ? 'Groceries' : 'Medicines' }">Compare all</button></div>
        <div class="om-row gap-8 mb-12" role="group" aria-label="What"><button v-for="[id, name] in AISLES" :key="id" type="button" class="om-chip" :aria-pressed="aisle === id" @click="aisle = id">{{ name }}</button></div>
        <div class="om-scroll-x"><DealCard v-for="b in minutes" :key="b.product.id" :best="b" @open="app.openProduct(b.product.id)" /></div>
        <div class="om-tiles mt-16"><button v-for="s in nearby" :key="s.id" type="button" class="om-tile" @click="app.openStore(s.id)"><StoreMark :store="s.id" size="lg" />{{ s.name }}</button></div>
        <p v-if="aisle === 'medicine'" class="om-hint mt-12 mb-0">Health goods anyone may buy. Prescription medicines need your prescription, so you order those at the pharmacy yourself.</p>
      </section>

      <section class="om-section om-card" aria-label="Shop in the real store">
        <h2 class="om-h3">Shop in the real store</h2>
        <p class="om-hint mt-4 mb-14">Your agents follow along and show what they can save.</p>
        <div class="om-tiles"><button v-for="s in shopping" :key="s.id" type="button" class="om-tile" @click="app.openStore(s.id)"><StoreMark :store="s.id" size="lg" />{{ s.name }}</button></div>
      </section>

      <section v-if="runs && !runs.length" class="om-section om-card" aria-label="How it works">
        <h2 class="om-h3 mb-14">Four AI agents work for you</h2>
        <div class="om-stack gap-18">
          <div v-for="a in AGENTS" :key="a.id" class="om-row u-top"><span class="om-mark" :class="a.id"><component :is="a.icon" :size="18" /></span><span><b>{{ a.name }}</b><br /><span class="om-small om-muted">{{ a.does }}</span></span></div>
        </div>
      </section>

      <section v-if="earlier.length" class="om-section" aria-label="Earlier">
        <h2 class="om-h3 mb-12">Earlier</h2>
        <div class="om-card pb-4 pt-4 om-list">
          <button v-for="r in earlier" :key="r.id" type="button" class="om-li" @click="r.orderId ? app.openOrder(r.orderId) : (app.runId.value = r.id)">
            <span class="grow"><span class="om-li-title">{{ r.product?.name ?? r.ask }}</span><span class="sub">{{ r.product ? `${storeName(r.product.store)} · ${rupees(r.product.listMinor)}` : "Not a purchase yet" }}</span></span>
            <span class="om-pill" :class="PILL[r.state][1]">{{ PILL[r.state][0] }}</span>
          </button>
        </div>
      </section>
      <p class="om-hint om-row gap-8 mt-24"><BadgeCheck :size="16" class="u-none" />{{ app.catalog.value?.sample ? `Demo: no order is placed and no money moves. ${known.feed ? "Bank offers are live; only products marked Example are made up." : "Products marked Example are made up."}` : "Independent of the stores shown here." }}</p>
    </template>

    <ApproveSheet v-if="approving" :run="approving" @close="approving = null" @approved="approved" />
    <WatchSheet v-if="watching" :name="watching.run.product!.name" :best-minor="watching.bestMinor" :busy="busy" @close="watching = null" @watch="watchPrice" />
    <CompareSheet v-if="comparing" :text="comparing.text" :sort="comparing.sort" @close="comparing = null" />
  </main>
</template>
