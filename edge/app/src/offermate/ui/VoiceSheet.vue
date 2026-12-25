<script setup lang="ts">
// Talking to OfferMate (ADR-048). It shows the words it heard before anything follows from them. Going to a screen happens
// by itself; a request the agents could buy waits for a tap, since a misheard word must never buy anything.
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { Check, Download, Mic, Search, Trash2 } from "@lucide/vue";
import { readCommand, saying, type Command } from "../commands";
import { cities } from "../concierge";
import { useApp } from "../context";
import { canSpeak, speak } from "../shell";
import { expected, SPOKEN, type Ear, type Spoken, type VoiceStatus } from "../voice";
import Sheet from "./Sheet.vue";

const props = defineProps<{ ear: Ear }>();
const emit = defineEmits<{ close: [] }>();
const app = useApp();

const SAY = ["Book a flight to Goa on Saturday for two", "Recharge my mobile", "Headphones under twenty thousand", "Where is my order?", "What did I earn this month?"];
const KEY = "offermate.voice", QUIET = "offermate.voice.quiet";
const status = ref<VoiceStatus | null>(null);
const lang = ref<Spoken>(window.localStorage?.getItem(KEY) === "hi" ? "hi" : "en");
const step = ref<"ready" | "listening" | "reading" | "heard" | "getting">("ready");
const aloud = ref(canSpeak() && window.localStorage?.getItem(QUIET) !== "1");
const level = ref(0);
const got = ref(0);
const words = ref("");
const note = ref("");
const settings = ref(false);
const has = (l: Spoken) => (l === "en" ? status.value?.english : status.value?.hindi) ?? false;
const chosen = computed(() => SPOKEN.find((x) => x.id === lang.value)!);
const command = computed<Command | null>(() => (words.value.trim() ? readCommand(words.value, app.catalog.value?.stores ?? []) : null));
let turn: ReturnType<Ear["listen"]> | null = null;
let going: ReturnType<typeof setTimeout> | undefined;
let gone = false;
/** The screen it named is open: the sentence may finish there. */
let answered = false;

const fail = (e: unknown) => { note.value = e instanceof Error ? e.message : String(e); };
const look = async () => { status.value = await props.ear.status().catch(() => null); };

onMounted(async () => {
  await look();
  if (has(lang.value) && !gone) void listen();
});
onBeforeUnmount(() => { gone = true; clearTimeout(going); turn?.cancel(); if (!answered) speak(""); });

function choose(l: Spoken) {
  lang.value = l;
  try { window.localStorage?.setItem(KEY, l); } catch { /* it is asked again next time */ }
}

function setAloud(on: boolean) {
  aloud.value = on;
  if (!on) speak("");
  try { if (on) window.localStorage?.removeItem(QUIET); else window.localStorage?.setItem(QUIET, "1"); } catch { /* as above */ }
}

async function fetchIt() {
  note.value = "";
  got.value = 0;
  step.value = "getting";
  try {
    await props.ear.fetch(lang.value, (p) => { got.value = p; });
  } catch (e) { fail(e); }
  await look();
  if (gone) return;
  step.value = "ready";
  settings.value = false;
  if (has(lang.value) && !note.value) void listen();
}

async function remove() {
  await props.ear.forget().catch(fail);
  await look();
}

async function listen() {
  clearTimeout(going);
  speak(""); // it must not hear itself
  note.value = words.value = "";
  level.value = 0;
  step.value = "listening";
  const c = app.catalog.value;
  const mine = (turn = props.ear.listen(lang.value, expected((c?.stores ?? []).map((s) => s.name), cities(c)), (l) => { level.value = l; }));
  try {
    const heard = await mine.words;
    if (gone || turn !== mine) return;
    words.value = heard;
    if (!heard) note.value = "I didn't hear anything. Tap the microphone and speak.";
  } catch (e) {
    if (gone || turn !== mine) return;
    fail(e);
  }
  turn = null;
  step.value = words.value ? "heard" : "ready";
  const next = command.value;
  if (aloud.value && words.value) speak(next ? saying(next) : "I didn't get that.");
  if (next && !["ask", "help", "yours"].includes(next.do)) going = setTimeout(() => go(next), 1_400);
}
function tap() {
  if (step.value === "listening") { turn?.stop(); step.value = "reading"; } else if (step.value !== "reading") void listen();
}
/** The person is changing the words: nothing happens until they say so. */
const clearGoing = () => clearTimeout(going);
function go(c: Command) {
  clearTimeout(going);
  answered = true;
  emit("close");
  app.follow(c);
}
</script>

<template>
  <Sheet label="Talk to OfferMate" @close="emit('close')">
    <h2 class="om-h2 mb-8">Talk to OfferMate</h2>
    <template v-if="status && (!has(lang) || settings || step === 'getting')">
      <p class="om-small om-muted mt-0">Your phone understands you by itself. What you say isn't recorded or sent anywhere. It needs one download, kept on this phone.</p>
      <div class="om-list mb-16" role="radiogroup" aria-label="What do you speak?">
        <button v-for="s in SPOKEN" :key="s.id" type="button" class="om-li" role="radio" :aria-checked="lang === s.id" :disabled="step === 'getting'" @click="choose(s.id)">
          <span class="grow"><b>{{ s.name }}</b><br /><span class="om-small om-muted">{{ s.note }}</span></span>
          <span class="om-small om-muted">{{ has(s.id) ? "On this phone" : `${s.mb} MB` }}</span><Check v-if="lang === s.id" :size="18" class="om-voice-on" />
        </button>
      </div>
      <template v-if="step === 'getting'">
        <progress class="om-voice-bar" :value="got" max="1" aria-label="Downloading" />
        <div class="om-row between"><span class="om-small om-muted">{{ Math.round(got * 100) }}% of {{ chosen.mb }} MB</span><button class="om-link" type="button" @click="ear.forget()">Stop</button></div>
      </template>
      <button v-else class="om-btn" type="button" @click="has(lang) ? ((settings = false), listen()) : fetchIt()">
        <Mic v-if="has(lang)" :size="18" /><Download v-else :size="18" />{{ has(lang) ? "Talk" : `Download ${chosen.mb} MB` }}
      </button>
      <label v-if="canSpeak() && step !== 'getting'" class="om-row between mt-16"><span>Say answers aloud<br /><span class="om-small om-muted">In your phone's own voice. Not when it is on silent.</span></span><input type="checkbox" role="switch" class="om-switch" :checked="aloud" @change="setAloud(($event.target as HTMLInputElement).checked)" /></label>
      <button v-if="settings && (status.english || status.hindi)" class="om-btn ghost mt-8" type="button" @click="remove"><Trash2 :size="18" />Take voice off this phone</button>
    </template>

    <div v-else-if="status" class="om-voice">
      <button class="om-voice-mic" :class="step" type="button" :aria-label="step === 'listening' ? 'Done speaking' : 'Speak'" :disabled="step === 'reading'" @click="tap">
        <span class="ring" :data-level="Math.round(level * 5)" /><Mic :size="34" />
      </button>
      <p class="om-voice-state" aria-live="polite">{{ step === "listening" ? "Listening…" : step === "reading" ? "One moment…" : step === "heard" ? "You said" : "Tap to speak" }}</p>
      <template v-if="step === 'heard'">
        <textarea v-model="words" class="om-input u-center" rows="2" aria-label="What you said" maxlength="200" @focus="clearGoing" />
        <p v-if="command" class="om-voice-does" aria-live="polite">{{ saying(command) }}</p>
        <p v-else class="om-small om-muted">I didn't get that. Change the words, or try again.</p>
        <button v-if="command?.do === 'ask'" class="om-btn" type="button" @click="go(command)"><Search :size="18" />Find it</button>
        <button v-else-if="command && !['help', 'yours'].includes(command.do)" class="om-btn" type="button" @click="go(command)">Go</button>
      </template>
      <ul v-if="step !== 'heard' || command?.do === 'help'" class="om-voice-say" aria-label="Things you can say"><li v-for="s in SAY" :key="s">“{{ s }}”</li></ul>
      <p class="om-hint">Approving, paying and codes always need your finger. <button class="om-link" type="button" @click="settings = true">Language and download</button></p>
    </div>
    <p v-if="note" class="om-error" role="alert">{{ note }}</p>
  </Sheet>
</template>
