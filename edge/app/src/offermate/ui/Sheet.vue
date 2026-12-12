<script setup lang="ts">
// A bottom sheet: a modal dialog with a scrim; Escape or the scrim closes it, focus moves into it when it opens.
import { nextTick, onBeforeUnmount, onMounted, ref } from "vue";

const props = defineProps<{ label: string }>();
const emit = defineEmits<{ close: [] }>();
const panel = ref<HTMLElement | null>(null);
let before: Element | null = null;

function onKey(e: KeyboardEvent) {
  if (e.key === "Escape") emit("close");
}
onMounted(async () => {
  before = document.activeElement;
  document.addEventListener("keydown", onKey);
  await nextTick();
  panel.value?.focus();
});
onBeforeUnmount(() => {
  document.removeEventListener("keydown", onKey);
  if (before instanceof HTMLElement) before.focus();
});
</script>

<template>
  <Teleport to="body">
    <div class="om-scrim" @click="emit('close')" />
    <section ref="panel" class="om-sheet" role="dialog" aria-modal="true" :aria-label="props.label" tabindex="-1">
      <div class="grip" aria-hidden="true" />
      <slot />
    </section>
  </Teleport>
</template>
