<script setup lang="ts">
// The home hero: the total, and the savings as a climb to the person's own goal.
import { computed, ref } from "vue";
import { money } from "../bank";
import { climbed, GOALS, keepGoal, onTrail, readGoal, TARGETS, TRAIL } from "../goal";

const props = defineProps<{ saved: number }>();
const goal = ref(readGoal());
const choosing = ref(false);
const share = computed(() => climbed(props.saved, goal.value.target));
const way = computed(() => onTrail(share.value));
const line = (p: [number, number][]) => p.map(([x, y]) => `${x.toFixed(1)},${y.toFixed(1)}`).join(" ");
const short = (minor: number) => money(minor).replace(/\.00$/, "");

function choose(change: Partial<typeof goal.value>) {
  goal.value = { ...goal.value, ...change };
  keepGoal(goal.value);
}
</script>

<template>
  <section class="hero" aria-label="your savings">
    <svg class="sky" viewBox="0 0 360 200" preserveAspectRatio="xMidYMax slice" aria-hidden="true">
      <defs>
        <linearGradient id="far" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#6a5a96" /><stop offset="1" stop-color="#a86f8c" /></linearGradient>
        <linearGradient id="near" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#2b3473" /><stop offset="1" stop-color="#151d45" /></linearGradient>
        <radialGradient id="sun"><stop offset="0" stop-color="#ffd98f" /><stop offset=".35" stop-color="#ffc169" stop-opacity=".75" /><stop offset="1" stop-color="#ffb35c" stop-opacity="0" /></radialGradient>
      </defs>
      <circle cx="318" cy="96" r="62" fill="url(#sun)" /><circle cx="318" cy="96" r="13" fill="#ffe3a8" />
      <path d="M0 150 46 112l30 22 44-46 40 40 34-24 46 38 48-34 72 52v80H0z" fill="url(#far)" opacity=".75" />
      <path d="M0 184 60 160l44 10 44-30 26 8 34-34 22-4 14-30 24-32 26 38 16 2 50 58v60H0z" fill="url(#near)" />
      <path d="m268 52 26 38-10-2-9 9-8-12-9 9-6-8z" fill="#fff" opacity=".95" />
      <polyline :points="line(TRAIL)" fill="none" stroke="#fff" stroke-opacity=".45" stroke-width="2" stroke-dasharray="1 6" stroke-linecap="round" />
      <polyline :points="line(way.walked)" fill="none" stroke="#f5b94a" stroke-width="3.5" stroke-linecap="round" stroke-linejoin="round" />
      <path d="M268 52V31M268 31l15 5-15 6z" stroke="#fff" stroke-width="2" stroke-linejoin="round" :fill="share === 1 ? '#f5b94a' : '#ff7a59'" />
      <circle :cx="way.at[0]" :cy="way.at[1]" r="11" fill="#f5b94a" opacity=".3" /><circle :cx="way.at[0]" :cy="way.at[1]" r="6" fill="#fff" stroke="#f5b94a" stroke-width="3" />
    </svg>
    <div class="sum"><slot /></div>
    <button type="button" class="goal" data-test="goal" :aria-expanded="choosing" @click="choosing = !choosing">
      <span><strong>{{ goal.name }}</strong><br />{{ short(goal.target) }} goal, on this phone only</span>
      <span class="pct">{{ Math.floor(share * 100) }}%</span>
    </button>
  </section>
  <section v-if="choosing" class="card" data-test="goal-choose">
    <h2>What are you climbing to?</h2>
    <div class="chips"><button v-for="g in GOALS" :key="g.name" type="button" :aria-pressed="g.name === goal.name" @click="choose(g)">{{ g.name }}</button></div>
    <h2>How high?</h2>
    <div class="chips"><button v-for="t in TARGETS" :key="t" type="button" :aria-pressed="t === goal.target" @click="choose({ target: t })">{{ short(t) }}</button></div>
    <button class="primary" type="button" @click="choosing = false">Done</button>
  </section>
</template>

<style scoped>
.hero { min-height: 384px; display: flex; flex-direction: column; justify-content: space-between; padding: 22px 14px 14px; }
.sky { position: absolute; z-index: -1; inset: auto 0 62px; width: 100%; height: 226px; }
.hero::after { content: ""; position: absolute; z-index: -1; inset: auto 0 0; height: 64px; background: #151d45; }
.sum { padding: 0 8px; }
.sum :deep(.big) { font-size: 2.5rem; margin-top: 2px; }
.goal { display: flex; align-items: center; justify-content: space-between; gap: 12px; width: 100%; padding: 12px 16px; border-radius: 20px; text-align: left; font-size: .82rem; font-weight: 500; line-height: 1.35; color: #fff; background: #323b6c; }
.goal strong { font-size: .98rem; font-weight: 680; }
.pct { font-size: 1.5rem; font-weight: 750; letter-spacing: -.04em; color: var(--gold); }
</style>
