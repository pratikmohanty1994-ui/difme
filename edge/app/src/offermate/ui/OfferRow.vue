<script setup lang="ts">
// One bank offer: its terms, until when, where it was read, and why it wasn't counted if it wasn't.
import { ExternalLink } from "@lucide/vue";
import { ago, useAction, useApp } from "../context";
import { day } from "../dates";
import type { Offer } from "../model";
import { offerLine } from "../money";

defineProps<{ offer: Offer; why?: string; held?: boolean }>();
const app = useApp();
const { busy, error, run } = useAction();
</script>

<template>
  <div class="om-offer">
    <div class="om-row between gap-8"><b>{{ offer.bank }}</b><span class="om-pill" :class="why ? 'warn' : 'good'">{{ why ? "Check first" : held ? "Your card" : "Counted" }}</span></div>
    <div>{{ offer.capMinor ? offerLine(offer) : offer.text }}</div>
    <div v-if="offer.only || offer.except" class="om-small om-muted">{{ offer.only ? `For ${offer.only.join(", ")}` : `Not for ${offer.except!.join(", ")}` }}</div>
    <div v-if="offer.code" class="om-small">Code <b class="om-mono">{{ offer.code }}</b></div>
    <div v-if="why" class="om-small u-warn">{{ why }}.</div>
    <div v-if="offer.source" class="om-row gap-8 om-small om-muted u-wrap">
      <span v-if="offer.untilMs">Until {{ day(offer.untilMs) }}</span><span>Read {{ ago(offer.source.seenAtMs) }}</span>
      <button type="button" class="om-link om-row gap-4" :disabled="busy" @click="run(() => app.device.openStore(offer.source!.url))">{{ offer.page ? "Store's page" : "Bank's terms" }}<ExternalLink :size="12" /></button>
    </div>
    <p v-if="error" class="om-error" role="alert">{{ error }}</p>
  </div>
</template>
