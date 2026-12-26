<script setup lang="ts">
// How purchases work, what OfferMate keeps about a person, and who to write to. The words say only what the service
// does (offermate-svc's tables and flows); the operator's published terms and grievance contact come from the build
// (VITE_OFFERMATE_TERMS_URL, VITE_OFFERMATE_GRIEVANCE), and the screen says so when a build has none.
import Sheet from "../ui/Sheet.vue";

const emit = defineEmits<{ close: [] }>();
const termsUrl = String(import.meta.env.VITE_OFFERMATE_TERMS_URL ?? "");
const grievance = String(import.meta.env.VITE_OFFERMATE_GRIEVANCE ?? "");

const KEPT = [
  "Your name and a masked phone number.",
  "Your delivery addresses, encrypted. One goes only to whoever buys your order: the partner, or the store.",
  "For each card: the bank, the network, the first six and last four digits, and a reference. Never the full number.",
  "Your requests, orders, budgets and notifications.",
  "If you earn as a partner: that you are a verified adult and a code that stands for you. Never your Aadhaar number.",
];
</script>

<template>
  <Sheet label="Terms, privacy and help" @close="emit('close')">
    <h2 class="om-h2 mb-12">Terms, privacy and help</h2>

    <h3 class="om-h3 mb-8">How a purchase works</h3>
    <ul class="om-small m-0">
      <li class="mt-6">You approve a budget once, on your phone and with your card. Inside it your agent buys without asking again, and tells you each time.</li>
      <li class="mt-6">A partner buys the item with their own card and has it delivered to you. The shop's bill is in the partner's name.</li>
      <li class="mt-6">Your card is held first, then charged when the shop takes payment. The money stays in escrow until delivery and the 7-day dispute window. For a recharge or a bill, it stays there until a day after the biller confirms it.</li>
      <li class="mt-6">If no partner can buy it, the hold is released. Returns within the window go through OfferMate.</li>
      <li class="mt-6">With your own card, you buy from the store directly and its return rules apply.</li>
      <li class="mt-6">Some stores pay OfferMate a commission when you buy there yourself. You pay the same, and it never changes what we show first.</li>
      <li class="mt-6">Banks and shops set their own offer terms and can refuse an order.</li>
    </ul>

    <h3 class="om-h3 mt-16 mb-8">What we keep about you</h3>
    <ul class="om-small m-0"><li v-for="k in KEPT" :key="k" class="mt-6">{{ k }}</li></ul>

    <h3 class="om-h3 mt-16 mb-8">Terms and complaints</h3>
    <p v-if="termsUrl" class="om-small m-0">Full terms and privacy policy: <span class="om-mono">{{ termsUrl }}</span></p>
    <p v-if="grievance" class="om-small mt-6 mb-0">Grievance officer: {{ grievance }}</p>
    <p v-if="!termsUrl || !grievance" class="om-sample">This is a test build: the published terms or the grievance contact are not set yet.</p>
  </Sheet>
</template>
