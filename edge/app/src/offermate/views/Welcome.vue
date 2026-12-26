<script setup lang="ts">
// Sign-in. In the app and on the web the identity provider runs it (system browser + PKCE, or the edge's login): the
// mobile number and the one-time code are entered there, never here. The sample asks for them on this screen.
import { computed, nextTick, onUnmounted, ref, watchEffect } from "vue";
import { ArrowRight, BadgeCheck, ChevronLeft, ShieldCheck, Sparkles } from "@lucide/vue";
import type { Auth, DemoPerson } from "../api";
import { AREAS } from "../areas";
import { useAction } from "../context";
import { useLayer } from "../layers";
import { darkPage } from "../shell";
import LegalSheet from "./LegalSheet.vue";

const props = defineProps<{ auth: Auth; me?: DemoPerson }>();
const emit = defineEmits<{ "signed-in": [] }>();

const step = ref<"intro" | "phone" | "code">("intro");
const me = props.auth.kind === "sample" ? props.me : undefined;
const phone = ref(me?.phone ?? "");
const back = () => { step.value = step.value === "code" ? "phone" : "intro"; };
useLayer(back, () => step.value !== "intro");
watchEffect(() => darkPage(step.value === "intro"));
onUnmounted(() => darkPage(false));
const code = ref(me?.code ?? "");
const legal = ref(false);
const { busy, error, run } = useAction();
const codeInput = ref<HTMLInputElement | null>(null);
const phoneOk = computed(() => /^[6-9]\d{9}$/.test(phone.value));

async function start() {
  if (props.auth.kind !== "sample") {
    await run(async () => {
      await props.auth.signIn();
      if (await props.auth.session()) emit("signed-in");
    });
    return;
  }
  step.value = "phone";
}

async function sendCode() {
  if (!phoneOk.value) {
    error.value = "Enter a 10-digit Indian mobile number.";
    return;
  }
  error.value = "";
  step.value = "code";
  await nextTick();
  if (!code.value) codeInput.value?.focus();
}

async function verify() {
  const ok = await run(async () => {
    await props.auth.signIn(phone.value, code.value);
    return true;
  });
  if (ok) emit("signed-in");
}

function digitsOnly(v: string, n: number) {
  return v.replace(/\D/g, "").slice(0, n);
}
</script>

<template>
  <main class="om-welcome" :class="{ dark: step === 'intro' }">
    <div class="om-row between">
      <span class="om-brandmark"><span class="logo"><Sparkles :size="18" /></span>OfferMate</span>
      <button v-if="step !== 'intro'" class="om-back" type="button" @click="back">
        <ChevronLeft :size="18" /> Back
      </button>
    </div>

    <template v-if="step === 'intro'">
      <div class="art" aria-hidden="true">
        <div class="om-cardstack">
          <div class="om-cc one"><span class="chip" /><span>•••• 4021</span></div>
          <div class="om-cc two"><span class="chip" /><span>•••• 7310</span></div>
          <div class="om-saving-badge"><BadgeCheck :size="18" /> You saved ₹3,099</div>
        </div>
      </div>
      <h1 class="om-h1">Save on what you buy. Earn on what others buy.</h1>
      <p class="om-lead">Your personal superagent. You set the limits. It finds the best offer and pays inside them.</p>
      <ul class="om-everything" aria-label="What it covers"><li v-for="a in AREAS" :key="a.id"><component :is="a.icon" :size="15" />{{ a.name }}</li></ul>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
      <button class="om-btn on-dark" type="button" :disabled="busy" @click="start">
        Continue with mobile number <ArrowRight :size="18" />
      </button>
      <div class="om-trust u-jcenter mt-14"><ShieldCheck :size="16" />Your money is held until delivery</div>
      <p class="om-small om-muted u-center mt-8 mb-0">{{ auth.kind === "sample" ? "Demo: live bank offers, example orders, no money moves" : "A Kaveq DIFME Solutions service · Buy, book and pay it for me" }}</p>
      <button class="om-link u-center" type="button" @click="legal = true">Terms, privacy and help</button>
      <LegalSheet v-if="legal" @close="legal = false" />
    </template>

    <form v-else-if="step === 'phone'" class="om-ask-one" @submit.prevent="sendCode">
      <h1 class="om-h1">What's your number?</h1>
      <p class="om-lead">{{ auth.kind === "sample" ? "Filled in for the demo. Change it if you like: it stays on this phone." : "We'll send a 6-digit code to sign you in." }}</p>
      <div class="om-field">
        <label for="om-phone">Mobile number</label>
        <div class="om-prefix">
          <span>+91</span>
          <input id="om-phone" class="om-input" inputmode="numeric" autocomplete="tel-national" placeholder="98765 43210"
            :value="phone" @input="phone = digitsOnly(($event.target as HTMLInputElement).value, 10)" />
        </div>
      </div>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
      <span class="u-grow" />
      <button class="om-btn" type="submit" :disabled="!phoneOk">Continue</button>
    </form>

    <form v-else class="om-ask-one" @submit.prevent="verify">
      <h1 class="om-h1">Enter the code</h1>
      <p class="om-lead">{{ auth.kind === "sample" ? "Filled in for the demo: no code is sent." : `Sent to +91 ${phone.slice(0, 5)} ${phone.slice(5)}.` }}</p>
      <div class="om-field">
        <label for="om-code">6-digit code</label>
        <input id="om-code" ref="codeInput" class="om-input code" inputmode="numeric" autocomplete="one-time-code" maxlength="6"
          :value="code" @input="code = digitsOnly(($event.target as HTMLInputElement).value, 6)" />
      </div>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
      <span class="u-grow" />
      <button class="om-btn" type="submit" :disabled="code.length !== 6 || busy">Continue</button>
    </form>
  </main>
</template>
