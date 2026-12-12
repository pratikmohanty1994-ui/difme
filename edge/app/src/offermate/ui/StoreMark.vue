<script setup lang="ts">
// A store shown by a neutral monogram: no marketplace logos are shipped.
import { computed } from "vue";
import { storeName } from "../stores";

const props = defineProps<{ store: string; size?: "lg" }>();
const name = computed(() => storeName(props.store));
</script>

<template>
  <span class="om-mark" :class="[store, size]" role="img" :aria-label="name">{{ name.charAt(0) }}</span>
</template>
