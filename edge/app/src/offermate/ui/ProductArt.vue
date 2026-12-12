<script setup lang="ts">
// A drawn stand-in for a product picture (no store images are shipped).
import { computed, type Component } from "vue";
import { BedDouble, Footprints, Headphones, Laptop, Package, Shirt, Smartphone, Tablet, Tv, WashingMachine, Watch } from "@lucide/vue";
import type { ProductKind } from "../model";

const props = defineProps<{ kind: ProductKind; small?: boolean }>();
const ICONS: Record<ProductKind, Component> = {
  phone: Smartphone, laptop: Laptop, washer: WashingMachine, headphones: Headphones, tv: Tv, shoe: Footprints,
  watch: Watch, tablet: Tablet, kurta: Shirt, home: BedDouble, other: Package,
};
const icon = computed(() => ICONS[props.kind] ?? Package);
</script>

<template>
  <div class="om-art" :class="{ sm: small }" aria-hidden="true">
    <component :is="icon" :size="small ? 24 : 40" :stroke-width="1.5" />
  </div>
</template>
