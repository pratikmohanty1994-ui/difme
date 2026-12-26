<script setup lang="ts">
// Account: profile, the agent's allowance, cards (at the agent PSP), addresses, this device, notifications, sign out.
import { onMounted, ref } from "vue";
import { Bell, ChevronRight, ReceiptText, CreditCard, Fingerprint, Info, LogOut, MapPin, Plus, ShieldCheck, Trash2 } from "@lucide/vue";
import { startCardEnrolment, useAction, useApp } from "../context";
import type { Address, Billers, CardRef } from "../model";
import { bankCard, rupees } from "../money";
import AddressForm from "../ui/AddressForm.vue";
import LegalSheet from "./LegalSheet.vue";

const app = useApp();
const { error, run } = useAction();
const addresses = ref<Address[] | null>(null);
const cards = ref<CardRef[] | null>(null);
const adding = ref(false);
const legal = ref(false);
const bills = ref<Billers | null>(null);
onMounted(async () => {
  const [a, c] = (await run(() => Promise.all([app.api.addresses(), app.api.cards()]))) ?? [null, null];
  addresses.value = a;
  cards.value = c;
  bills.value = await app.api.bills().catch(() => null);
});

async function addCard() {
  const done = await run(() => startCardEnrolment(app));
  if (done) cards.value = (await run(() => app.api.cards())) ?? cards.value;
  else if (done === false) app.toast("Finish adding the card on the page that opened, then come back.");
}
async function removeCard(ref: string) {
  if (await run(async () => { await app.api.removeCard(ref); return true; })) cards.value = (cards.value ?? []).filter((c) => c.ref !== ref);
}
const DEVICE = {
  tee: "Only this phone can approve for you, with your fingerprint.",
  simulated: "Demo: the fingerprint screens are simulated.",
  none: "Approvals happen in the OfferMate app on your phone.",
};

function startOver() {
  app.api.demo!.reset();
  window.location.reload();
}
async function remove(id: string) {
  if ((await run(async () => { await app.api.removeAddress(id); return true; }))) addresses.value = await app.api.addresses();
}
async function makeDefault(id: string) {
  const a = await run(() => app.api.makeDefault(id));
  if (a) addresses.value = a;
}
function added(a: Address) {
  addresses.value = [...(addresses.value ?? []), a];
  adding.value = false;
}
</script>

<template>
  <main class="om-page">
    <header class="om-top"><h1 class="om-h1 u-f26 m-0">Account</h1></header>
    <section class="om-card om-row">
      <span class="om-mark lg u-avatar">{{ (app.profile.value?.name ?? "?").charAt(0).toUpperCase() }}</span>
      <div class="u-grow">
        <div class="om-h2">{{ app.profile.value?.name }}</div>
        <div v-if="app.profile.value?.phoneMasked" class="om-small om-muted">{{ app.profile.value.phoneMasked }}</div>
      </div>
    </section>
    <p v-if="error" class="om-error mt-14" role="alert">{{ error }}</p>

    <section class="om-section">
      <button type="button" class="om-strip" @click="app.openMandates()">
        <ShieldCheck :size="20" :class="app.allowance.value?.status === 'ACTIVE' ? 'u-good' : ''" />
        <span class="u-grow"><b>Mandates</b><br /><span class="om-small om-muted">{{
          app.allowance.value?.status === "PAUSED" ? "Paused: your agents buy nothing" : app.allowance.value?.status === "ACTIVE" ? `${rupees(app.allowance.value.perOrderMaxMinor)} an order, ${rupees(app.allowance.value.monthlyMaxMinor)} a month` : "What your agents may buy, for you and for others" }}</span></span>
        <ChevronRight :size="18" class="om-muted" />
      </button>
      <button v-if="bills && (bills.available || bills.bills.length)" type="button" class="om-strip mt-8" @click="app.openBills()">
        <ReceiptText :size="20" />
        <span class="u-grow"><b>Bills</b> <span v-if="bills.simulated" class="om-pill ml-4">Simulated</span><br /><span class="om-small om-muted">{{
          bills.bills.length ? `${bills.bills.length} account${bills.bills.length > 1 ? "s" : ""}, ${bills.bills.filter((b) => b.permission === "ACTIVE").length} paid by your agents` : "Electricity, water and broadband, paid by your agents" }}</span></span>
        <ChevronRight :size="18" class="om-muted" />
      </button>
    </section>

    <section class="om-section" aria-label="Cards">
      <div class="om-section-head"><h2 class="om-h2">Cards</h2>
        <button class="om-btn ghost small" type="button" @click="addCard"><Plus :size="16" /> Add</button>
      </div>
      <div class="om-card om-list px-18 pt-2 pb-2">
        <div v-for="c in cards ?? []" :key="c.ref" class="om-li">
          <span class="om-mark u-cardart"><CreditCard :size="18" /></span>
          <span class="grow"><span class="title">{{ c.bank }}</span><br /><span class="sub">{{ c.network }} •• {{ c.last4 }}</span></span>
          <button class="om-icon-btn" type="button" :aria-label="`Remove ${bankCard(c.bank)} ending ${c.last4}`" @click="removeCard(c.ref)"><Trash2 :size="16" /></button>
        </div>
        <p v-if="cards && !cards.length" class="om-small om-muted pt-14 pb-14 m-0">No cards yet. They're added on the card network's own page, with your passkey.</p>
      </div>
    </section>

    <section class="om-section" aria-label="Addresses">
      <div class="om-section-head"><h2 class="om-h2">Addresses</h2>
        <button v-if="!adding" class="om-btn ghost small" type="button" @click="adding = true"><Plus :size="16" /> Add</button>
      </div>
      <div v-if="adding" class="om-card"><AddressForm @saved="added" @cancel="adding = false" /></div>
      <div v-else class="om-card om-list px-18 pt-2 pb-2">
        <div v-for="a in addresses ?? []" :key="a.id" class="om-li">
          <MapPin :size="20" class="om-muted" />
          <span class="grow">
            <span class="title">{{ a.label }}</span> <span v-if="a.isDefault" class="om-pill good ml-4">Default</span><br />
            <span class="sub">{{ a.name }}, {{ a.line }}, {{ a.city }} {{ a.pincode }}</span>
          </span>
          <button v-if="!a.isDefault" class="om-btn ghost small" type="button" @click="makeDefault(a.id)">Default</button>
          <button class="om-icon-btn" type="button" :aria-label="`Remove ${a.label} address`" @click="remove(a.id)"><Trash2 :size="16" /></button>
        </div>
        <p v-if="addresses && !addresses.length" class="om-small om-muted pt-14 pb-14 m-0">No saved addresses yet.</p>
      </div>
    </section>

    <section class="om-section">
      <div class="om-card om-list px-18 pt-2 pb-2">
        <div class="om-li">
          <Fingerprint :size="20" class="om-muted" />
          <span class="grow"><span class="title">This device</span><br /><span class="sub">{{ DEVICE[app.device.kind] }}</span></span>
        </div>
        <button type="button" class="om-li" @click="app.openNotices()">
          <Bell :size="20" class="om-muted" />
          <span class="grow"><span class="title">Notifications</span><br /><span class="sub">{{ app.unread.value ? `${app.unread.value} new` : "All caught up" }}</span></span>
          <ChevronRight :size="18" class="om-muted" />
        </button>
      </div>
    </section>

    <section class="om-section om-card">
      <div class="om-row u-top"><ShieldCheck :size="20" class="u-good u-none" />
        <div class="om-small">
          <b>How we keep you safe</b>
          <p class="om-muted mt-4 mb-0">Your agents buy only inside the budget you approved, and send only to the address in it. Anything else takes your tap on this phone. Your card is held, then charged when the shop takes payment. The money stays in escrow until delivery and the 7-day dispute window. Card numbers stay with the card company; we never see them. Your address goes only to the partner who wins your order. We never ask for your Aadhaar number, bank OTPs or PIN.</p>
        </div>
      </div>
    </section>

    <button class="om-btn ghost om-section" type="button" @click="legal = true">Terms, privacy and help</button>
    <button class="om-btn alt mt-8" type="button" @click="app.signOut()"><LogOut :size="18" /> Log out</button>
    <p class="om-small om-muted om-row u-jcenter gap-6 mt-16"><Info :size="14" /> OfferMate by Kaveq DIFME Solutions · Buy, book and pay it for me</p>
    <section v-if="app.api.demo" class="om-card tint mt-16 u-center">
      <b>This is a demo</b><p class="om-small om-muted mt-4 mb-0">Bank offers are read live from the banks. Orders, cards, buying partners and products marked Example are made up, and no money moves. What you enter stays on this phone.</p>
      <button class="om-btn ghost small" type="button" @click="startOver">Start the demo over</button>
    </section>
    <LegalSheet v-if="legal" @close="legal = false" />
  </main>
</template>
