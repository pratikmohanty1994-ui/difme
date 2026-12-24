<script setup lang="ts">
// A product with its best final price, for the rows on the home and store screens.
import { Star } from "@lucide/vue";
import type { Best } from "../best";
import { rupees } from "../money";
import ProductArt from "./ProductArt.vue";
import StoreMark from "./StoreMark.vue";

defineProps<{ best: Best }>();
const emit = defineEmits<{ open: [] }>();
</script>

<template>
  <button type="button" class="om-deal" @click="emit('open')">
    <span class="pic"><ProductArt :kind="best.product.kind" /><StoreMark :store="best.product.store" class="xs" /></span>
    <span class="name">{{ best.product.name }}</span><span v-if="best.product.example" class="om-pill">Example</span>
    <span class="om-row gap-6"><b class="om-num">{{ rupees(best.payMinor) }}</b><s v-if="best.saveMinor" class="om-small om-muted om-num">{{ rupees(best.product.listMinor) }}</s></span>
    <span class="om-row gap-6 om-small"><span v-if="best.saveMinor" class="u-good u-bold">Save {{ rupees(best.saveMinor) }}</span>
      <span v-if="best.product.rating" class="om-row gap-4 om-muted"><Star :size="12" />{{ best.product.rating }}</span></span>
  </button>
</template>
