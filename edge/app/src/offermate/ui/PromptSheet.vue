<script setup lang="ts">
// The demo's fingerprint, card company and wallet screens (see demo.ts).
import { ref } from "vue";
import { CreditCard, Fingerprint } from "@lucide/vue";
import type { Prompt } from "../demo";
import Sheet from "./Sheet.vue";

const props = defineProps<{ prompt: Prompt }>();
const emit = defineEmits<{ done: [picked: string | null] }>();
const picked = ref(props.prompt.choices?.[0]?.id ?? "yes");
</script>

<template>
  <Sheet :label="prompt.title" @close="emit('done', null)">
    <div class="om-prompt">
      <span class="seal"><component :is="prompt.choices ? CreditCard : Fingerprint" :size="34" :stroke-width="1.6" /></span>
      <h2 class="om-h2">{{ prompt.title }}</h2>
      <p class="om-hint m-0">{{ prompt.detail }}</p>
    </div>
    <div v-if="prompt.choices" class="om-stack mt-16" role="radiogroup" :aria-label="prompt.title">
      <button v-for="c in prompt.choices" :key="c.id" type="button" class="om-option" role="radio" :aria-checked="picked === c.id" @click="picked = c.id">
        <span class="om-radio" /><span class="u-grow u-bold">{{ c.label }}</span><span class="om-muted om-num">{{ c.note }}</span>
      </button>
    </div>
    <button class="om-btn mt-16" type="button" @click="emit('done', picked)">{{ prompt.yes }}</button>
    <button class="om-btn ghost" type="button" @click="emit('done', null)">Cancel</button>
    <p class="om-small om-muted u-center mt-4 mb-0">Demo: no real card, no money moves.</p>
  </Sheet>
</template>
