<script setup lang="ts">
// The standalone holder wallet (ADR-039): the bank app's wallet code (holder key in the TEE, sealed credential store),
// with only the credential screens; as its own app it keeps its own key and store. Offers and requests arrive by deep link, QR code or a pasted link.
import { onMounted, onUnmounted, ref } from "vue";
import CredentialsView from "../views/CredentialsView.vue";
import type { CredentialApi } from "../credentials";
import { onBack } from "../shell";
import { DEMO, links as defaultLinks, qr as defaultQr, type LinkSource, type QrReader } from "./links";

const props = defineProps<{ api?: CredentialApi; links?: LinkSource; qr?: QrReader; demo?: boolean }>();
const links = props.links ?? defaultLinks;
const qr = props.qr ?? defaultQr;

const view = ref<InstanceType<typeof CredentialsView>>();
const scanMessage = ref("");
let stop: (() => void) | null = null;

const take = (l: string) => view.value?.take(l);

onMounted(async () => {
  onBack(() => view.value?.back() ?? false);
  const first = await links.initial();
  if (first) take(first);
  stop = await links.watch(take);
});
onUnmounted(() => stop?.());

async function scan(e: Event) {
  const input = e.target as HTMLInputElement, file = input.files?.[0];
  scanMessage.value = "";
  if (!file) return;
  try {
    const text = await qr.read(file);
    if (text) take(text);
    else scanMessage.value = "No code for this wallet in that photo. Hold the phone closer, so that the code fills most of it.";
  } catch {
    scanMessage.value = "Couldn't read that image.";
  } finally {
    input.value = ""; // the same photo can be chosen again
  }
}
</script>

<template>
  <main class="app wallet">
    <header class="wallet-head">
      <strong>DIFME Wallet</strong><span v-if="demo" class="badge">Demo: simulated issuers</span>
      <span class="muted">Your credentials, on this phone only</span>
    </header>
    <CredentialsView ref="view" :api="props.api" :code="demo ? DEMO.code : undefined">
      <label class="scan">Scan a QR code
        <input type="file" accept="image/*" capture="environment" data-test="qr" @change="scan" />
      </label>
      <p v-if="scanMessage" role="alert" class="error">{{ scanMessage }}</p>
      <section v-if="demo" aria-label="try it">
        <h2>Try it</h2>
        <button v-for="t in DEMO.tries" :key="t.link" class="card tap" type="button" @click="take(t.link)">
          <strong>{{ t.title }}</strong><span class="muted">{{ t.text }}</span>
        </button>
      </section>
    </CredentialsView>
  </main>
</template>
