<script setup lang="ts">
// The shopper's agent (ShopBot): ask in words, paste a store link with the price you see, or pick from the catalogue.
// The agent works through the platform (front door, catalogue, agent PSP, exchange, mandates) and shows each step;
// inside the budget the shopper approved it picks the route and buys by itself; anything else waits for the shopper.
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ArrowUp, Bell, ChevronRight, Clock, Gavel, Link2, ShieldCheck, Sparkles } from "@lucide/vue";
import { greeting, useAction, useApp } from "../context";
import { looksLikeLink, parseLink } from "../links";
import type { Ask, Order, Run } from "../model";
import { parseRupees, rupees } from "../money";
import { storeName } from "../stores";
import RunThread from "./RunThread.vue";
import ApproveSheet from "./ApproveSheet.vue";
import StoreMark from "../ui/StoreMark.vue";
import CompareSheet from "./CompareSheet.vue";
import { canReadPages, readPage } from "../page";

const props = defineProps<{ incoming: Ask | null }>();
const emit = defineEmits<{ taken: [] }>();
const app = useApp();
const { busy, error, run: act } = useAction();

const text = ref("");
const title = ref("");
const price = ref("");
const waits = ref(false);
const atMost = ref("");
const runs = ref<Run[] | null>(null);
const selected = ref<string | null>(null);
const approving = ref<Run | null>(null);
const showCatalog = ref(false);
const asks = new Map<string, Ask>();
let poll: ReturnType<typeof setInterval> | undefined;

const stores = computed(() => app.catalog.value?.stores ?? []);
const link = computed(() => (looksLikeLink(text.value) ? parseLink(text.value, stores.value) : null));
const badLink = computed(() => looksLikeLink(text.value) && !link.value);
const priceMinor = computed(() => parseRupees(price.value));
const atMostMinor = computed(() => (waits.value && !link.value ? parseRupees(atMost.value) : null));
const canSend = computed(() => !busy.value && !(waits.value && !link.value && !atMostMinor.value) && (link.value ? !!priceMinor.value : !badLink.value && text.value.trim().length >= 2));
const current = computed(() => runs.value?.find((r) => r.id === selected.value) ?? runs.value?.[0] ?? null);
const earlier = computed(() => (runs.value ?? []).filter((r) => r.id !== current.value?.id).slice(0, 5));
const allowance = computed(() => (app.allowance.value?.status === "ACTIVE" ? app.allowance.value : null));
const first = computed(() => app.profile.value?.name.split(" ")[0] ?? "");

const SUGGEST = ["Smartphone, 256 GB", "Noise-cancelling headphones", "Running shoes"];

watch(link, (l) => { if (l && !title.value) title.value = l.title; });

function put(r: Run) {
  const list = runs.value ?? [];
  runs.value = list.some((x) => x.id === r.id) ? list.map((x) => (x.id === r.id ? r : x)) : [r, ...list];
  selected.value = r.id;
  watchAuction();
}

/** While an auction runs or a price is waited for, look again (the service carries it on either way). */
function watchAuction() {
  clearInterval(poll);
  const state = current.value?.state;
  if (state !== "AUCTION" && state !== "WAITING") return;
  const id = current.value!.id;
  poll = setInterval(async () => {
    const r = await app.api.run(id).catch(() => null);
    if (!r || r.state === state) return;
    if (r.state === "DONE") bought();
    put(r);
  }, state === "AUCTION" ? 400 : 5_000);
}

/** The agent bought it inside the budget: say so, and show what the budget has left. */
function bought() {
  app.toast("Your agent is buying it, inside your budget.");
  void app.api.allowance().then((a) => { app.allowance.value = a; }).catch(() => undefined);
}

async function send(a: Ask) {
  const r = await act(() => app.api.ask(a));
  if (!r) return;
  if (r.state === "DONE") bought();
  asks.set(r.id, a);
  text.value = title.value = price.value = atMost.value = "";
  waits.value = false;
  put(r);
}

const pageNote = ref("");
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
  price.value = String(found.listMinor / 100);
  pageNote.value = found.rating ? `Rated ${found.rating} by ${found.ratings!.toLocaleString("en-IN")} people at the store.` : "Read from the store's page. Please check the price.";
}

function submit() {
  if (!canSend.value) return;
  if (link.value) void send({ link: link.value.url, title: title.value.trim(), listMinor: priceMinor.value! });
  else void send({ text: text.value.trim(), ...wanted() });
}

const wanted = () => (atMostMinor.value ? { maxPayMinor: atMostMinor.value } : {});

async function stop() {
  const r = await act(() => app.api.stop(current.value!.id));
  if (r) put(r);
}

async function choose(routeId: string) {
  const r = await act(() => app.api.choose(current.value!.id, routeId));
  if (r) put(r);
}

function retry(r: Run) {
  void send(asks.get(r.id) ?? { text: r.ask });
}

async function approved(o: Order) {
  const id = approving.value!.id;
  approving.value = null;
  const r = await app.api.run(id).catch(() => null);
  if (r) put(r);
  app.toast("Approved. Your agent is on it.");
  app.openOrder(o.id);
}

function pick(productId: string) {
  showCatalog.value = false;
  void send({ productId, ...wanted() });
}

onMounted(async () => {
  const list = await act(() => app.api.runs());
  runs.value = [...(list ?? []), ...(runs.value ?? [])].filter((r, i, all) => all.findIndex((x) => x.id === r.id) === i);
  watchAuction();
});
watch(() => props.incoming, (a) => {
  if (!a) return;
  emit("taken");
  void send(a);
}, { immediate: true });
onBeforeUnmount(() => clearInterval(poll));

const STATE_PILL: Record<Run["state"], [string, string]> = {
  THINKING: ["Working", "brand"], WAITING: ["Waiting", "brand"], CHOOSE: ["Choose", "brand"], AUCTION: ["Bidding", "brand"], APPROVE: ["Approve", "warn"],
  DONE: ["Buying", "good"], NEEDS_ALLOWANCE: ["Budget", "warn"], NO_DEAL: ["No deal", ""], UNSUPPORTED: ["Coming soon", ""],
};
const ordersActive = computed(() => (runs.value ?? []).filter((r) => r.state === "DONE").length);
</script>

<template>
  <main class="om-page">
    <header class="om-top">
      <div>
        <div class="hello">{{ greeting() }}{{ first ? `, ${first}` : "" }}</div>
        <div class="name">Your agent</div>
      </div>
      <button class="om-icon-btn" type="button" :aria-label="app.unread.value ? `Notifications, ${app.unread.value} new` : 'Notifications'" @click="app.openNotices()">
        <Bell :size="20" /><span v-if="app.unread.value" class="dot" />
      </button>
    </header>

    <form class="om-card om-composer" @submit.prevent="submit">
      <label for="om-ask" class="om-eyebrow">What should I buy for you?</label>
      <div class="om-row gap-8">
        <input id="om-ask" v-model="text" class="om-input u-grow u-min0" placeholder="Headphones, or paste a product link" maxlength="300" autocomplete="off" enterkeyhint="send" />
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
      <p v-else-if="badLink" class="om-hint m-0">Paste a link from Amazon, Flipkart, Myntra or Meesho.</p>
      <div v-else class="om-scroll-x pb-0">
        <button v-for="s in SUGGEST" :key="s" type="button" class="om-chip" @click="send({ text: s, ...wanted() })" :disabled="waits && !atMostMinor">{{ s }}</button>
        <button type="button" class="om-chip" @click="showCatalog = true">Compare prices</button>
      </div>
      <template v-if="!looksLikeLink(text)">
        <button v-if="!waits" type="button" class="om-btn ghost small" @click="waits = true"><Clock :size="15" class="u-none" /> Wait for a lower price</button>
        <div v-else class="om-field mb-0">
          <label for="om-ask-max">Buy when I pay at most (₹)</label>
          <input id="om-ask-max" v-model="atMost" class="om-input" inputmode="decimal" placeholder="20,000" autocomplete="off" />
          <p class="om-hint mt-8 mb-0">Then ask, or pick a product. Your agent looks again every 30 minutes, also while the app is closed.</p>
        </div>
      </template>
    </form>

    <button class="om-strip mt-12" :class="{ warn: !allowance }" type="button" @click="app.openAllowance()">
      <ShieldCheck :size="20" :class="allowance ? 'u-good' : ''" />
      <span class="u-grow u-min0">
        <template v-if="allowance"><b>Budget {{ rupees(allowance.perOrderMaxMinor) }}</b> an order · {{ rupees(allowance.monthlyMaxMinor - allowance.spentMinor) }} left this month<template v-if="allowance.budget?.cardStatus === 'WAITING'"><br /><span class="om-small">Approve it with your card to let your agent buy</span></template></template>
        <template v-else><b>Give your agent a budget</b><br /><span class="om-small">Approve it once, and it buys for you inside it</span></template>
      </span>
      <ChevronRight :size="18" />
    </button>

    <p v-if="error" class="om-error mt-12" role="alert">{{ error }}</p>

    <section class="om-section">
      <div v-if="runs === null" class="om-stack"><div class="om-skel h-90" /><div class="om-skel h-140" /></div>
      <RunThread v-else-if="current" :key="current.id" :run="current" :busy="busy" @choose="choose" @stop="stop" @approve="approving = current" @retry="retry(current)"
                 @allowance="app.openAllowance()" @track="app.openOrder" />
      <div v-else class="om-card">
        <h3 class="om-h3 mb-12">How your agent buys</h3>
        <div class="om-stack gap-18">
          <div class="om-row u-top"><span class="om-mark u-bg-brand"><Sparkles :size="18" /></span><span><b>Tell it what you want</b><br /><span class="om-small om-muted">It finds the bank offer that saves you most on Amazon, Flipkart, Myntra or Meesho.</span></span></div>
          <div class="om-row u-top"><span class="om-mark u-bg-ink"><Gavel :size="18" /></span><span><b>Partners bid in 50 ms</b><br /><span class="om-small om-muted">No card for that offer? People who hold one bid to buy it for you; the best deal wins.</span></span></div>
          <div class="om-row u-top"><span class="om-mark u-avatar"><ShieldCheck :size="18" /></span><span><b>You approve a budget, once</b><br /><span class="om-small om-muted">Inside it your agent buys without asking again. Your card is charged when the shop takes payment, and the money stays in escrow until delivery and the 7-day dispute window. Your address goes only to the winner.</span></span></div>
        </div>
      </div>
    </section>

    <section v-if="earlier.length" class="om-section">
      <div class="om-section-head"><h2 class="om-h3">Earlier</h2><span v-if="ordersActive" class="om-small om-muted">{{ ordersActive }} bought</span></div>
      <div class="om-card pb-4 pt-4">
        <div class="om-list">
          <button v-for="r in earlier" :key="r.id" type="button" class="om-li" @click="r.orderId ? app.openOrder(r.orderId) : (selected = r.id)">
            <span class="grow"><span class="title u-ellipsis">{{ r.ask }}</span><br /><span class="sub">{{ r.product ? `${storeName(r.product.store)} · ${rupees(r.product.listMinor)}` : r.note }}</span></span>
            <span class="om-pill" :class="STATE_PILL[r.state][1]">{{ STATE_PILL[r.state][0] }}</span>
          </button>
        </div>
      </div>
    </section>

    <p v-if="app.catalog.value?.sample" class="om-sample">Sample: the stores, offers, partners and auction here are simulated. No money moves.</p>

    <ApproveSheet v-if="approving" :run="approving" @close="approving = null" @approved="approved" />
    <CompareSheet v-if="showCatalog" :text="text" @close="showCatalog = false" @pick="pick" />
  </main>
</template>
