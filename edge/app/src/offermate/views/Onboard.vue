<script setup lang="ts">
// First run: the person's name and what they came for (their agent shops for them, or their card earns yield, or both).
import { computed, ref } from "vue";
import { CreditCard, ShoppingBag } from "@lucide/vue";
import { useAction, useApp } from "../context";

const emit = defineEmits<{ done: [] }>();
const app = useApp();
const name = ref(app.profile.value?.name ?? "");
const shop = ref(true);
const earn = ref(false);
const { busy, error, run } = useAction();
const ok = computed(() => name.value.trim().length >= 2 && (shop.value || earn.value));

async function save() {
  const p = await run(() => app.api.updateMe({ name: name.value }));
  if (!p) return;
  app.profile.value = p;
  app.go(earn.value && !shop.value ? "partner" : "agent");
  emit("done");
}
</script>

<template>
  <form class="om-welcome" @submit.prevent="save">
    <h1 class="om-h1 mt-24">Welcome to OfferMate</h1>
    <p class="om-lead">A couple of things and you're in.</p>
    <div class="om-field">
      <label for="om-name">Your name</label>
      <input id="om-name" v-model="name" class="om-input" autocomplete="name" maxlength="60" placeholder="As on your bank account" />
    </div>
    <p class="om-label mt-10 mb-10">What would you like to do?</p>
    <div class="om-stack" role="group" aria-label="What would you like to do">
      <button type="button" class="om-option" role="checkbox" :aria-checked="shop" @click="shop = !shop">
        <span class="om-mark u-bg-brand"><ShoppingBag :size="20" /></span>
        <span class="grow u-grow">
          <span class="om-h3">Shop and save</span><br />
          <span class="om-small om-muted">Your agents get any bank's card offer, even without that card</span>
        </span>
        <span class="om-radio" />
      </button>
      <button type="button" class="om-option" role="checkbox" :aria-checked="earn" @click="earn = !earn">
        <span class="om-mark u-bg-ink"><CreditCard :size="20" /></span>
        <span class="grow u-grow">
          <span class="om-h3">Earn with my card</span><br />
          <span class="om-small om-muted">Your agent buys for others with your card, and you earn on each order</span>
        </span>
        <span class="om-radio" />
      </button>
    </div>
    <div class="u-grow" />
    <p v-if="error" class="om-error" role="alert">{{ error }}</p>
    <button class="om-btn mt-24" type="submit" :disabled="!ok || busy">Get started</button>
  </form>
</template>
