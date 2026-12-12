<script setup lang="ts">
// OfferMate's shell: sign-in, first run, the four tabs and the pages and sheets on top of them.
import { computed, onBeforeUnmount, onMounted, provide, ref, watch } from "vue";
import { Bell, Package, ShoppingBag, User, Wallet } from "@lucide/vue";
import type { OfferMateApi } from "./api";
import { APP, ago, type AppContext, type Pick, type Tab } from "./context";
import { ApiError, type Catalog, type Notice, type Profile, type Quote } from "./model";
import Welcome from "./views/Welcome.vue";
import Onboard from "./views/Onboard.vue";
import ShopView from "./views/ShopView.vue";
import OrdersView from "./views/OrdersView.vue";
import EarnView from "./views/EarnView.vue";
import AccountView from "./views/AccountView.vue";
import ProductSheet from "./views/ProductSheet.vue";
import Checkout from "./views/Checkout.vue";
import OrderDetail from "./views/OrderDetail.vue";
import Sheet from "./ui/Sheet.vue";

const props = defineProps<{ api: OfferMateApi }>();
const api = props.api;

const phase = ref<"loading" | "welcome" | "onboard" | "app">("loading");
const profile = ref<Profile | null>(null);
const catalog = ref<Catalog | null>(null);
const tab = ref<Tab>("shop");
const picked = ref<Pick | null>(null);
const quote = ref<Quote | null>(null);
const orderId = ref<string | null>(null);
const notices = ref<Notice[] | null>(null);
const showNotices = ref(false);
const toastText = ref("");
const unread = computed(() => (notices.value ?? []).filter((n) => !n.read).length);
let toastTimer: ReturnType<typeof setTimeout> | undefined;
let poll: ReturnType<typeof setInterval> | undefined;

const ctx: AppContext = {
  api, profile, catalog, tab, unread,
  go(t) { quote.value = null; orderId.value = null; tab.value = t; },
  pick(p) { picked.value = p; },
  openOrder(id) { orderId.value = id; },
  openNotices() { showNotices.value = true; },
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
  notices.value = null;
  quote.value = null;
  orderId.value = null;
  picked.value = null;
  tab.value = "shop";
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
  catalog.value ??= await api.catalog().catch(() => null);
  phase.value = profile.value.name ? "app" : "onboard";
  void loadNotices();
  clearInterval(poll);
  poll = setInterval(loadNotices, 5000);
}

onMounted(async () => {
  if (await api.auth.session().catch(() => false)) await enter();
  else phase.value = "welcome";
});
onBeforeUnmount(() => {
  clearInterval(poll);
  clearTimeout(toastTimer);
});

// a new tab starts at the top
watch([tab, quote, orderId], () => window.scrollTo?.({ top: 0 }));

function quoted(q: Quote) {
  picked.value = null;
  quote.value = q;
}
function ordered(id: string) {
  quote.value = null;
  tab.value = "orders";
  orderId.value = id;
}
// opening the sheet refreshes it; closing it marks what was shown as read
watch(showNotices, async (open) => {
  if (open) await loadNotices();
  else if (unread.value) {
    await api.readNotices().catch(() => undefined);
    await loadNotices();
  }
});

const TABS: { id: Tab; label: string; icon: unknown }[] = [
  { id: "shop", label: "Shop", icon: ShoppingBag },
  { id: "orders", label: "Orders", icon: Package },
  { id: "earn", label: "Earn", icon: Wallet },
  { id: "account", label: "Account", icon: User },
];
</script>

<template>
  <div class="om-app">
    <div v-if="phase === 'loading'" class="om-welcome u-jcenter u-icenter" aria-busy="true">
      <div class="om-skel om-loader" />
    </div>
    <Welcome v-else-if="phase === 'welcome'" :auth="api.auth" @signed-in="enter" />
    <Onboard v-else-if="phase === 'onboard'" @done="phase = 'app'" />
    <template v-else>
      <Checkout v-if="quote" :quote="quote" @back="quote = null" @done="ordered" />
      <OrderDetail v-else-if="orderId" :id="orderId" @back="orderId = null" />
      <template v-else>
        <ShopView v-if="tab === 'shop'" />
        <OrdersView v-else-if="tab === 'orders'" />
        <EarnView v-else-if="tab === 'earn'" />
        <AccountView v-else />
      </template>

      <nav v-if="!quote" class="om-tabs" aria-label="OfferMate">
        <button v-for="t in TABS" :key="t.id" type="button" :aria-current="tab === t.id && !orderId ? 'page' : undefined" @click="ctx.go(t.id)">
          <component :is="t.icon" :size="22" :stroke-width="tab === t.id ? 2.2 : 1.8" />
          {{ t.label }}
        </button>
      </nav>

      <ProductSheet v-if="picked" :pick="picked" @close="picked = null" @quoted="quoted" />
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
    <div v-if="toastText" class="om-toast" role="status">{{ toastText }}</div>
  </div>
</template>
