<script setup lang="ts">
// Where a mandate is in its life: signed, approved by the card, in use (or paused), ended.
import { Check, Pause } from "@lucide/vue";

defineProps<{ at: 0 | 1 | 2 | 3; paused?: boolean; dates: (string | undefined)[] }>();
const STAGES = ["Signed", "Card approved", "In use", "Ends"];
</script>

<template>
  <ol class="om-life" aria-label="Where it is in its life">
    <li v-for="(s, i) in STAGES" :key="s" :class="{ done: i < at || at === 3, now: i === at && at < 3, paused: paused && i === 2 }" :aria-current="i === at ? 'step' : undefined">
      <span class="dot"><Pause v-if="paused && i === 2" :size="12" /><Check v-else-if="i < at || at === 3" :size="12" /></span>
      <b>{{ i === 2 && paused ? "Paused" : i === 3 && at === 3 ? "Ended" : s }}</b><span>{{ dates[i] ?? "" }}</span>
    </li>
  </ol>
</template>
