<script setup lang="ts">
// The standalone holder wallet (ADR-039): the bank app's wallet code (holder key in the TEE, sealed credential store),
// with only the credential screens; as its own app it keeps its own key and store. Offers and requests arrive by deep link, QR code or a pasted link.
import { onMounted, onUnmounted, ref } from "vue";
import CredentialsView from "../views/CredentialsView.vue";
import type { CredentialApi } from "../credentials";
import { links as defaultLinks, qr as defaultQr, type LinkSource, type QrReader } from "./links";

const props = defineProps<{ api?: CredentialApi; links?: LinkSource; qr?: QrReader }>();
const links = props.links ?? defaultLinks;
const qr = props.qr ?? defaultQr;

const link = ref("");
const scanMessage = ref("");
let stop: (() => void) | null = null;

onMounted(async () => {
  const first = await links.initial();
  if (first) link.value = first;
  stop = await links.watch((l) => { link.value = l; });
});
onUnmounted(() => stop?.());

async function scan(e: Event) {
  const file = (e.target as HTMLInputElement).files?.[0];
  scanMessage.value = "";
  if (!file) return;
  try {
    const text = await qr.read(file);
    if (text) link.value = text;
    else scanMessage.value = "That QR code has nothing for this wallet.";
  } catch {
    scanMessage.value = "Couldn't read that image.";
  }
}
</script>

<template>
  <main class="app">
    <header class="wallet-head"><strong>DIFME Wallet</strong><span class="muted">your credentials, on this device</span></header>
    <CredentialsView :api="props.api" :link="link" />
    <section class="view">
      <h2>Scan a QR code</h2>
      <label v-if="qr.available()">Photo of the QR code
        <input type="file" accept="image/*" capture="environment" data-test="qr" @change="scan" />
      </label>
      <p v-else class="muted" data-test="qr-unavailable">This device can't read QR codes here. Open the link instead, or paste it above.</p>
      <p v-if="scanMessage" role="alert" class="error">{{ scanMessage }}</p>
    </section>
  </main>
</template>
