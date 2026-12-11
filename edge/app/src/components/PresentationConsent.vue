<script setup lang="ts">
// The OpenID4VP consent screen (ADR-039): who asks, which credential answers, and exactly which details leave the
// device. Approving discloses only these claims, bound to this request by a key-binding JWT signed in the TEE;
// declining tells the verifier no. Nothing is sent before one of the two.
import { claimLabel, kindLabel, type PresentationRequest } from "../credentials";

defineProps<{ request: PresentationRequest; busy?: boolean }>();
const emit = defineEmits<{ approve: []; decline: [] }>();
</script>

<template>
  <div class="card trusted" data-test="consent" role="group" aria-label="share details">
    <p><strong data-test="verifier">{{ request.verifier }}</strong> asks to see:</p>
    <div v-for="q in request.queries" :key="q.queryId" :data-test="`query-${q.queryId}`">
      <div class="row"><strong>{{ kindLabel(q.kind) }}</strong><span v-if="q.simulated" class="badge">simulated</span></div>
      <ul>
        <li v-for="c in q.claims" :key="c">{{ claimLabel(c) }}</li>
      </ul>
    </div>
    <p class="muted">Only these details are shared, with this request only. Everything else stays on this device.</p>
    <button type="button" class="primary" data-test="consent-approve" :disabled="busy" @click="emit('approve')">Share</button>
    <button type="button" data-test="consent-decline" :disabled="busy" @click="emit('decline')">Don't share</button>
  </div>
</template>
