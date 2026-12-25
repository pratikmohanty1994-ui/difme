<script setup lang="ts">
// OfferMate's shell: sign-in, first run, the five tabs (the shopper's agents, stores, orders, earning with a
// card, account) and the pages and sheets on top of them.
import { computed, onBeforeUnmount, onMounted, provide, ref, shallowRef, watch } from "vue";
import { Bell, Mic, Package, Sparkles, Store, TrendingUp, User } from "@lucide/vue";
import type { OfferMateApi } from "./api";
import { APP, ago, type AppContext, type Tab } from "./context";
import { follow } from "./commands";
import { demoDevice, type Prompt } from "./demo";
import { defaultDevice, type Device } from "./device";
import { useLayer } from "./layers";
import { bestWay } from "./best";
import { looksLikeLink, parseLink } from "./links";
import { learnStores } from "./stores";
import { kindOf, live, pageKey, track, type PageSeen } from "./live";
import { pageOffers } from "./offers";
import { rupees } from "./money";
import { connectShell } from "./shell";
import { ear } from "./voice";
import { ApiError, type Allowance, type BillReturn, type Ask, type Catalog, type Notice, type Profile } from "./model";
import Welcome from "./views/Welcome.vue";
import Onboard from "./views/Onboard.vue";
import AgentView from "./views/AgentView.vue";
import StoresView from "./views/StoresView.vue";
import StoreView from "./views/StoreView.vue";
import ProductView from "./views/ProductView.vue";
import OrdersView from "./views/OrdersView.vue";
import PartnerView from "./views/PartnerView.vue";
import AccountView from "./views/AccountView.vue";
import BillsView from "./views/BillsView.vue";
import OrderDetail from "./views/OrderDetail.vue";
import AllowanceSheet from "./views/AllowanceSheet.vue";
import MandatesView from "./views/MandatesView.vue";
import PayView from "./views/PayView.vue";
import BookView from "./views/BookView.vue";
import ReportsView from "./views/ReportsView.vue";
import PromptSheet from "./ui/PromptSheet.vue";
import Sheet from "./ui/Sheet.vue";
import VoiceSheet from "./ui/VoiceSheet.vue";

type Page = "order" | "product" | "store" | "bills" | "mandates" | "book" | "pay" | "reports";
const props = defineProps<{ api: OfferMateApi; device?: Device }>();
const api = props.api;

const phase = ref<"loading" | "welcome" | "onboard" | "app">("loading");
const profile = ref<Profile | null>(null);
const catalog = ref<Catalog | null>(null);
const allowance = ref<Allowance | null | undefined>(undefined);
const tab = ref<Tab>("agent");
const incoming = shallowRef<Ask | null>(null);
/** Pages opened on top of a tab, in order; Back returns through them. */
const pages = ref<{ kind: Page; id: string }[]>([]);
const page = computed(() => pages.value[pages.value.length - 1]);
const runId = ref<string | null>(null);
const prompting = shallowRef<{ prompt: Prompt; done(picked: string | null): void } | null>(null);
const notices = ref<Notice[] | null>(null);
const showNotices = ref(false);
const showAllowance = ref(false);
const limitsSaid = ref("");
const hears = ref(false);
const listening = ref(false);
/** What comes in minutes that the start page should show. */
const aisle = ref<"grocery" | "medicine" | null>(null);
let allowanceDone: (() => void) | undefined;
function closeAllowance() {
  showAllowance.value = false;
  allowanceDone?.();
  allowanceDone = undefined;
}
const toastText = ref("");
const unread = computed(() => (notices.value ?? []).filter((n) => !n.read).length);
let toastTimer: ReturnType<typeof setTimeout> | undefined;
let poll: ReturnType<typeof setInterval> | undefined;

const prompt: AppContext["prompt"] = (p) => new Promise((done) => {
  prompting.value = { prompt: p, done(picked) { prompting.value = null; done(picked); } };
});
const open = (kind: Page, id: string) => { pages.value = [...pages.value, { kind, id }]; };
const back = () => { pages.value = pages.value.slice(0, -1); };
// Android's Back: the page on top, then the first tab, then out of the app
useLayer(() => (pages.value.length ? back() : ctx.go("agent")), () => phase.value === "app" && (pages.value.length > 0 || tab.value !== "agent"));

const device = props.device ?? defaultDevice(api.auth.kind === "sample");
const ctx: AppContext = {
  api, profile, catalog, allowance, tab, unread, runId, prompt, hears,
  device: device.kind === "simulated" && api.demo ? demoDevice(device, api, prompt) : device,
  go(t) {
    if (t === "agent" && tab.value === "agent" && !pages.value.length) runId.value = null;
    pages.value = [];
    tab.value = t;
  },
  ask(a) {
    pages.value = [];
    tab.value = "agent";
    incoming.value = a;
  },
  async look(p) {
    const store = catalog.value && parseLink(p.url, catalog.value.stores)?.store;
    if (!store || !api.demo) return ctx.ask({ link: p.url, title: p.title, listMinor: p.listMinor });
    const t = track(p, store);
    await loadCatalog();
    if (page.value?.kind !== "product" || page.value.id !== t.id) open("product", t.id);
  },
  openProduct(id) { open("product", id); },
  openStore(id) { open("store", id); },
  openBills() { open("bills", ""); },
  openBooking(wish) { open("book", JSON.stringify(wish)); },
  openPay(sort) { open("pay", sort); },
  openReports(book) { open("reports", book); },
  openAllowance(edit, done, said) {
    if (!edit && allowance.value && ["ACTIVE", "PAUSED"].includes(allowance.value.status)) return ctx.openMandates();
    allowanceDone = done;
    limitsSaid.value = said ?? "";
    showAllowance.value = true;
  },
  openMandates() { if (page.value?.kind !== "mandates") open("mandates", ""); },
  openOrder(id) { open("order", id); },
  openNotices() { showNotices.value = true; },
  openVoice() { listening.value = true; },
  follow(c) {
    follow(c, ctx, {
      minutes(a) { ctx.go("agent"); runId.value = null; aisle.value = a; },
      back() { if (pages.value.length) back(); else if (runId.value) runId.value = null; else ctx.go("agent"); },
    });
  },
  toast(text) {
    toastText.value = text;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => (toastText.value = ""), 3200);
  },
  async refreshProfile() { profile.value = await api.me(); },
  async signOut() {
    await api.auth.signOut();
    reset();
    phase.value = "welcome";
  },
};
provide(APP, ctx);

function reset() {
  clearInterval(poll);
  profile.value = null;
  allowance.value = undefined;
  notices.value = null;
  pages.value = [];
  runId.value = null;
  incoming.value = null;
  showAllowance.value = listening.value = false;
  tab.value = "agent";
}

async function loadNotices() {
  try {
    notices.value = await api.notices();
  } catch (e) {
    if (e instanceof ApiError && e.status === 401) {
      reset();
      phase.value = "welcome";
    }
  }
}

async function enter() {
  phase.value = "loading";
  try {
    profile.value = await api.me();
  } catch {
    phase.value = "welcome";
    return;
  }
  if (!catalog.value) await loadCatalog();
  allowance.value = await api.allowance().catch(() => null);
  phase.value = profile.value.name ? "app" : "onboard";
  void loadNotices();
  clearInterval(poll);
  poll = setInterval(loadNotices, 5000);
}

/** Whether to show the microphone. The phone's own side may still be starting, so an unanswered question is asked again. */
async function canHear() {
  for (let i = 0, e = ear(); e && i < 20 && !gone; i++) {
    const s = await e.status().catch(() => null);
    if (s) { hears.value = s.can; return; }
    await new Promise((r) => setTimeout(r, 500));
  }
}
let gone = false;

onMounted(async () => {
  void canHear();
  const answer = bankAnswer();
  if (await api.auth.session().catch(() => false)) await enter();
  else phase.value = "welcome";
  if (!answer || !profile.value) return;
  try {
    const b = await api.finishBill(answer);
    ctx.toast(b.permission === "ACTIVE" ? "Your limit is set. You can go back to the OfferMate app." : "You said no, so nothing changed.");
  } catch (e) {
    ctx.toast(e instanceof ApiError ? e.message : "That didn't work. Set the limit again.");
  }
  if (phase.value === "app") ctx.openBills();
});

/** The bank's app sends the shopper back to this site's /bills page (ADR-043). Its one-time code leaves the address at once. */
function bankAnswer(): BillReturn | null {
  if (api.auth.kind !== "web" || window.location.pathname !== "/bills") return null;
  const q = new URLSearchParams(window.location.search), state = q.get("state"), iss = q.get("iss"), code = q.get("code");
  window.history.replaceState(null, "", "/");
  return state && iss ? { state, iss, ...(code && { code }) } : null;
}

/** What another app shared: the store link in it goes to the agents, who ask for the price if the page doesn't say. */
const shared = ref("");
connectShell({
  shared(text) {
    const url = /https:\/\/\S+/.exec(text)?.[0];
    if (!url || !looksLikeLink(url)) return ctx.toast("Share a product's link from a store.");
    shared.value = url;
    ctx.go("agent");
    runId.value = null;
  },
  seen(p) {
    const w = seenWay(p);
    if (w && api.demo) track(p, w.product.store);
    return w && w.saveMinor ? { title: `Pay ${w.how === "partner" ? "at most " : ""}${rupees(w.payMinor)}, save ${rupees(w.saveMinor)}`, detail: p.title }
      : { title: "No offer takes this lower today", detail: p.title };
  },
  buy(p) {
    if (phase.value === "app") void ctx.look(p);
  },
});
function seenWay(p: PageSeen) {
  const c = catalog.value, l = c && parseLink(p.url, c.stores);
  if (!c || !l) return null;
  const url = pageKey(p.url), offers = [...c.offers.filter((o) => o.page !== url), ...pageOffers(p.offers, l.store, url)];
  return bestWay({ id: "", name: p.title, store: l.store, listMinor: p.listMinor, url, deliveryMinor: p.deliveryMinor, ...kindOf(p.title) }, { ...c, offers }, banks.value);
}
/** The budget comes first: it is what lets the agents buy. */
function onboarded() {
  phase.value = "app";
  if (tab.value === "agent" && device.kind !== "none") showAllowance.value = true;
}
const banks = ref<string[]>([]);
async function loadCatalog() {
  const c = await api.catalog().catch(() => null);
  if (!c) return;
  learnStores(c.stores);
  catalog.value = c;
}
// new offers, a price just seen or the instalment choice change what everything costs
watch(() => [live.feed, live.tracked, live.emi], () => { if (catalog.value) void loadCatalog(); });
watch([tab, page], async () => { if (phase.value === "app") banks.value = (await api.cards().catch(() => [])).map((c) => c.bank); }, { immediate: true });
onBeforeUnmount(() => {
  gone = true;
  clearInterval(poll);
  clearTimeout(toastTimer);
});

// a new page starts at the top
watch([tab, page, runId], () => window.scrollTo?.({ top: 0 }));

// opening the sheet refreshes it; closing it marks what was shown as read
watch(showNotices, async (open) => {
  if (open) await loadNotices();
  else if (unread.value) {
    await api.readNotices().catch(() => undefined);
    await loadNotices();
  }
});

const TABS: { id: Tab; label: string; icon: unknown }[] = [
  { id: "agent", label: "Agents", icon: Sparkles },
  { id: "stores", label: "Stores", icon: Store },
  { id: "orders", label: "Orders", icon: Package },
  { id: "partner", label: "Earn", icon: TrendingUp },
  { id: "account", label: "Account", icon: User },
];
</script>

<template>
  <div class="om-app">
    <div v-if="phase === 'loading'" class="om-splash" aria-busy="true" aria-label="Opening OfferMate"><span class="om-logo"><Sparkles :size="34" /></span></div>
    <Welcome v-else-if="phase === 'welcome'" :auth="api.auth" :me="api.demo?.me" @signed-in="enter" />
    <Onboard v-else-if="phase === 'onboard'" @done="onboarded" />
    <template v-else>
      <OrderDetail v-if="page?.kind === 'order'" :id="page.id" :key="page.id" @back="back" />
      <ProductView v-else-if="page?.kind === 'product'" :id="page.id" :key="page.id" @back="back" />
      <BillsView v-else-if="page?.kind === 'bills'" @back="back" />
      <MandatesView v-else-if="page?.kind === 'mandates'" @back="back" />
      <BookView v-else-if="page?.kind === 'book'" :key="page.id" :wish="JSON.parse(page.id)" @back="back" />
      <PayView v-else-if="page?.kind === 'pay'" :key="page.id" :sort="page.id as never" @back="back" />
      <ReportsView v-else-if="page?.kind === 'reports'" :key="page.id" :book="page.id === 'others' ? 'others' : 'own'" @back="back" />
      <StoreView v-else-if="page?.kind === 'store'" :id="page.id" :key="page.id" @back="back" />
      <template v-else>
        <AgentView v-if="tab === 'agent'" :incoming="incoming" :shared="shared" :aisle="aisle" @taken="incoming = null; shared = ''; aisle = null" />
        <StoresView v-else-if="tab === 'stores'" />
        <OrdersView v-else-if="tab === 'orders'" />
        <PartnerView v-else-if="tab === 'partner'" />
        <AccountView v-else />
      </template>

      <nav v-if="page?.kind !== 'product'" class="om-tabs" aria-label="OfferMate">
        <button v-for="t in TABS" :key="t.id" type="button" :aria-current="tab === t.id ? 'page' : undefined" @click="ctx.go(t.id)">
          <component :is="t.icon" :size="22" :stroke-width="tab === t.id ? 2.2 : 1.8" />
          {{ t.label }}
        </button>
      </nav>

      <button v-if="hears && page?.kind !== 'product' && !(tab === 'agent' && !page)" class="om-mic-float" type="button" aria-label="Speak to OfferMate" @click="ctx.openVoice()"><Mic :size="24" /></button>
      <VoiceSheet v-if="listening && ear()" :ear="ear()!" @close="listening = false" />
      <AllowanceSheet v-if="showAllowance" :said="limitsSaid" @close="closeAllowance" />
      <Sheet v-if="showNotices" label="Notifications" @close="showNotices = false">
        <h2 class="om-h2 mb-8">Notifications</h2>
        <div v-if="notices?.length" class="om-list">
          <div v-for="n in notices" :key="n.id" class="om-li">
            <span class="om-mark" :class="n.read ? 'u-read' : 'u-unread'"><Bell :size="18" /></span>
            <span class="grow"><span class="title" :class="{ 'u-normal': n.read }">{{ n.text }}</span><br /><span class="sub">{{ ago(n.atMs) }}</span></span>
          </div>
        </div>
        <div v-else class="om-empty"><span class="ring"><Bell :size="26" /></span>Nothing new. Updates on your orders show up here.</div>
      </Sheet>
    </template>
    <PromptSheet v-if="prompting" :prompt="prompting.prompt" @done="prompting.done" />
    <div v-if="toastText" class="om-toast" role="status">{{ toastText }}</div>
  </div>
</template>
