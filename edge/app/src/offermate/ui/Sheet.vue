<script setup lang="ts">
// A bottom sheet: a modal dialog with a scrim; Escape, Back or the scrim closes it, focus moves into it when it opens.
import { nextTick, onBeforeUnmount, onMounted, ref } from "vue";
import { X } from "@lucide/vue";
import { useLayer } from "../layers";

const props = defineProps<{ label: string }>();
const emit = defineEmits<{ close: [] }>();
const panel = ref<HTMLElement | null>(null);
const layer = useLayer(() => emit("close"));
let before: Element | null = null;

function onKey(e: KeyboardEvent) {
  if (e.key === "Escape" && layer.isTop()) {
    e.stopImmediatePropagation(); // one press closes one sheet
    emit("close");
  }
}
onMounted(async () => {
  before = document.activeElement;
  document.addEventListener("keydown", onKey);
  document.documentElement.classList.add("om-locked");
  await nextTick();
  panel.value?.focus();
});
onBeforeUnmount(() => {
  document.removeEventListener("keydown", onKey);
  if (!document.querySelector(".om-sheet ~ .om-sheet")) document.documentElement.classList.remove("om-locked");
  if (before instanceof HTMLElement) before.focus();
});
</script>

<template>
  <Teleport to="body">
    <div class="om-scrim" @click="emit('close')" />
    <section ref="panel" class="om-sheet" role="dialog" aria-modal="true" :aria-label="props.label" tabindex="-1">
      <div class="grip" aria-hidden="true" />
      <button type="button" class="om-close" aria-label="Close" @click="emit('close')"><X :size="20" /></button>
      <slot />
    </section>
  </Teleport>
</template>
