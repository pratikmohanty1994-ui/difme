<script setup lang="ts">
// Account: profile, addresses, payouts, notifications, sign out, and what OfferMate is.
import { onMounted, ref } from "vue";
import { Bell, ChevronRight, CreditCard, Info, LogOut, MapPin, Plus, ShieldCheck, Trash2, Wallet } from "@lucide/vue";
import { useAction, useApp } from "../context";
import type { Address } from "../model";
import AddressForm from "../ui/AddressForm.vue";

const app = useApp();
const { error, run } = useAction();
const addresses = ref<Address[] | null>(null);
const adding = ref(false);
onMounted(async () => {
  const a = await run(() => app.api.addresses());
  if (a) addresses.value = a;
});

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
        <div class="om-small om-muted">{{ app.profile.value?.phoneMasked }}</div>
        <div class="om-row gap-6 mt-6">
          <span v-if="app.profile.value?.shopper" class="om-pill brand">Shopper</span>
          <span v-if="app.profile.value?.earner" class="om-pill">Earner</span>
        </div>
      </div>
    </section>
    <p v-if="error" class="om-error mt-14" role="alert">{{ error }}</p>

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
        <button type="button" class="om-li" @click="app.go('earn')">
          <Wallet :size="20" class="om-muted" />
          <span class="grow"><span class="title">UPI ID for payouts</span><br /><span class="sub">{{ app.profile.value?.upiId ?? "Not set" }}</span></span>
          <ChevronRight :size="18" class="om-muted" />
        </button>
        <button type="button" class="om-li" @click="app.go('earn')">
          <CreditCard :size="20" class="om-muted" />
          <span class="grow"><span class="title">Cards and agent</span><br /><span class="sub">Cards you earn with, limits, pause</span></span>
          <ChevronRight :size="18" class="om-muted" />
        </button>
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
          <p class="om-muted mt-4 mb-0">Payments are held in escrow until delivery. Card numbers stay with our payment partner. Addresses are shown to a cardholder only while they place your order. We never ask for your Aadhaar number, OTPs from your bank, or your PIN.</p>
        </div>
      </div>
    </section>

    <button class="om-btn alt om-section" type="button" @click="app.signOut()"><LogOut :size="18" /> Log out</button>
    <p class="om-small om-muted om-row u-jcenter gap-6 mt-16"><Info :size="14" /> OfferMate by Kaveq DIFME Solutions · Buy it for Me</p>
  </main>
</template>
