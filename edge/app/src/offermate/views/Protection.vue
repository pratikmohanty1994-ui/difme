<script setup lang="ts">
// How a budget is kept, for the shopper: each line is a check that runs (ADR-030, ADR-042).
import { BadgeCheck, CreditCard, Fingerprint, Landmark, Network } from "@lucide/vue";
defineProps<{ sample?: boolean }>();
const CHECKS = [
  { icon: Fingerprint, title: "Signed by this phone", text: "A key that never leaves this phone signs your limits. If anyone changes even one rupee, the signature breaks and nothing can be bought." },
  { icon: CreditCard, title: "Approved with your card's passkey", text: "Only you can do that. Your agents never see your card number." },
  { icon: Network, title: "Checked by the card network, twice", text: "Before each payment it compares the store, the amount and the date with what you approved. Only then it gives a code that works once, and it checks that code again when the payment is made." },
  { icon: BadgeCheck, title: "Know Your Agent", text: "Your agent is registered with the card network under its name and its own key, and signs what it asks for. An agent that is unknown, paused or removed can't pay." },
  { icon: Landmark, title: "Your bank knows", text: "It is told that an agent is paying, and can still refuse or ask you first." },
];
</script>

<template>
  <section class="om-card" aria-label="What keeps your agents inside it">
    <h3 class="om-h3 mb-6">What keeps your agents inside it</h3>
    <div class="om-list">
      <div v-for="c in CHECKS" :key="c.title" class="om-li u-top"><span class="om-mark u-read"><component :is="c.icon" :size="18" /></span><span class="grow"><b>{{ c.title }}</b><br /><span class="om-small om-muted">{{ c.text }}</span></span></div>
    </div>
    <p v-if="sample" class="om-hint mb-0">In this demo the card network is simulated.</p>
  </section>
</template>
