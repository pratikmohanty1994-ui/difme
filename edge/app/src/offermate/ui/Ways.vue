<script setup lang="ts">
// The ways to pay, said before the shopper commits. A way that doesn't apply says why, or is left out.
import { BellRing, CreditCard, Plus, Users } from "@lucide/vue";
import type { CardRef, Offer } from "../model";
import { bankCard, discount, rupees } from "../money";

defineProps<{ cards: CardRef[]; listMinor: number; /** Why no partner can. */ without?: string | null; /** An offer of a bank whose card isn't added. */ helps?: Offer; /** No price to wait for. */ fixed?: boolean }>();
</script>

<template>
  <h3 class="om-h3 mt-16 mb-8">{{ fixed ? "Three" : "Four" }} ways to pay</h3>
  <ul class="om-pays">
    <li><CreditCard :size="17" /><span><b>Your card</b>{{ cards.length ? cards.map((c) => ` ${c.bank} •• ${c.last4}`).join(",") : " Add one and your agent can pay with it" }}</span></li>
    <li :class="{ off: without }"><Users :size="17" /><span><b>A buying partner's card</b> {{ without ?? "Someone with the best offer's card pays, and shares the saving with you" }}</span></li>
    <li><Plus :size="17" /><span><b>Add the card</b> {{ helps ? `The ${bankCard(helps.bank)} takes off ${rupees(discount(helps, listMinor))}` : "You already have the best one here" }}</span></li>
    <li v-if="!fixed"><BellRing :size="17" /><span><b>Name your price</b> Your agent waits and buys when it gets there</span></li>
  </ul>
</template>
