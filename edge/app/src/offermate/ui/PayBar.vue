<script setup lang="ts">
// The bar under a product: what the shopper pays and the one main action.
import { Sparkles } from "@lucide/vue";
import { rupees } from "../money";

defineProps<{ label: string; payMinor: number; saveMinor: number; busy?: boolean }>();
const emit = defineEmits<{ buy: [] }>();
</script>

<template>
  <div class="om-paybar">
    <span class="u-grow u-min0"><b class="u-f18 om-num">{{ rupees(payMinor) }}</b><br />
      <span class="om-small" :class="saveMinor ? 'u-good u-bold' : 'om-muted'">{{ saveMinor ? `Saves ${rupees(saveMinor)}` : label }}</span></span>
    <button class="om-btn fit" type="button" :disabled="busy" @click="emit('buy')"><Sparkles :size="18" />Buy it for me</button>
  </div>
</template>
