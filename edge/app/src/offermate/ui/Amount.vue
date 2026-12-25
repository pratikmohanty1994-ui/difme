<script setup lang="ts">
// An amount already chosen, raised or lowered a sensible step at a time. Tapping the figure opens it for typing.
import { Minus, Plus } from "@lucide/vue";
import { rupees } from "../money";

const props = defineProps<{ label: string; steps: number[]; /** In paise; null while what was typed isn't an amount. */ value: number | null; said?: string }>();
const emit = defineEmits<{ set: [minor: number]; type: [] }>();
const next = () => props.steps.find((s) => s > (props.value ?? 0));
const before = () => [...props.steps].reverse().find((s) => s < (props.value ?? 0));
const go = (to: number | undefined) => { if (to !== undefined) emit("set", to); };
</script>

<template>
  <div class="om-amount">
    <button type="button" class="om-place" :aria-label="`Change: ${label}`" @click="emit('type')"><span>{{ label }}</span><b>{{ value === null ? "Not set" : rupees(value) }}</b><span v-if="said" class="u-good">{{ said }}</span></button>
    <div class="om-count-in" role="group" :aria-label="label">
      <button type="button" :aria-label="`Less: ${label}`" :disabled="before() === undefined" @click="go(before())"><Minus :size="18" /></button>
      <button type="button" :aria-label="`More: ${label}`" :disabled="next() === undefined" @click="go(next())"><Plus :size="18" /></button>
    </div>
  </div>
</template>
