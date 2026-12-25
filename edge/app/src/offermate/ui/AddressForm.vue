<script setup lang="ts">
// A delivery address. Field rules match the service's; the service's answer is what counts.
import { onMounted, reactive } from "vue";
import { useAction, useApp } from "../context";
import type { Address, AddressIn } from "../model";

const emit = defineEmits<{ saved: [a: Address]; cancel: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const a = reactive<AddressIn>({ label: "Home", name: app.profile.value?.name ?? "", line: "", city: "", pincode: "", phone: "" });
// the number and the town are most often the same as last time
onMounted(async () => {
  const last = (await app.api.addresses().catch(() => [])).at(-1), me = app.api.demo?.me;
  if (last) a.label = last.label === "Home" ? "Work" : "Home";
  a.phone ||= last?.phone ?? me?.phone ?? "";
  a.city ||= last?.city ?? me?.address.city ?? "";
  a.pincode ||= last?.pincode ?? me?.address.pincode ?? "";
  if (me) a.line ||= last ? "4th floor, 8 Sample Park" : me.address.line;
});

async function save() {
  const saved = await run(() => app.api.addAddress({ ...a, phone: a.phone.replace(/\D/g, "").slice(-10) }));
  if (saved) emit("saved", saved);
}
</script>

<template>
  <form class="om-stack gap-0" @submit.prevent="save">
    <div class="om-seg" role="tablist" aria-label="Address label">
      <button v-for="l in (['Home', 'Work', 'Other'] as const)" :key="l" type="button" role="tab" :aria-selected="a.label === l" @click="a.label = l">{{ l }}</button>
    </div>
    <div class="om-field"><label for="om-aname">Name for delivery</label><input id="om-aname" v-model="a.name" class="om-input" autocomplete="name" maxlength="60" /></div>
    <div class="om-field"><label for="om-aline">House, street and area</label><input id="om-aline" v-model="a.line" class="om-input" autocomplete="street-address" maxlength="160" /></div>
    <div class="om-grid2">
      <div class="om-field"><label for="om-acity">City</label><input id="om-acity" v-model="a.city" class="om-input" autocomplete="address-level2" maxlength="40" /></div>
      <div class="om-field"><label for="om-apin">PIN code</label><input id="om-apin" v-model="a.pincode" class="om-input om-num" inputmode="numeric" autocomplete="postal-code" maxlength="6" /></div>
    </div>
    <div class="om-field"><label for="om-aphone">Mobile for the courier</label><input id="om-aphone" v-model="a.phone" class="om-input om-num" inputmode="tel" autocomplete="tel-national" maxlength="14" /></div>
    <p class="om-hint mt-n4 mb-14">Only whoever places your order sees this, and only while they place it.</p>
    <p v-if="error" class="om-error" role="alert">{{ error }}</p>
    <div class="om-grid2">
      <button class="om-btn alt" type="button" @click="emit('cancel')">Cancel</button>
      <button class="om-btn" type="submit" :disabled="busy">Save address</button>
    </div>
  </form>
</template>
