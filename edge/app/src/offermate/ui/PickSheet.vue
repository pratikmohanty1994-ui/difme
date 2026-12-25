<script setup lang="ts">
// One thing out of a short list: a tap picks it and closes the sheet.
import { Check } from "@lucide/vue";
import Sheet from "./Sheet.vue";

defineProps<{ title: string; options: string[]; picked?: string }>();
const emit = defineEmits<{ pick: [option: string]; close: [] }>();
</script>

<template>
  <Sheet :label="title" @close="emit('close')">
    <h2 class="om-h2 mb-8">{{ title }}</h2>
    <div class="om-list" role="radiogroup" :aria-label="title">
      <button v-for="o in options" :key="o" type="button" class="om-li" role="radio" :aria-checked="o === picked" @click="emit('pick', o)"><b class="grow">{{ o }}</b><Check v-if="o === picked" :size="20" /></button>
    </div>
  </Sheet>
</template>
