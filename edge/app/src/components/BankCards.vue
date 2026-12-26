<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from "vue";
import { money } from "../bank";
import type { BankCard, CardsApi } from "../cards";
import { onPush } from "../push";

const props = defineProps<{ api: CardsApi }>();
const cards = ref<BankCard[]>([]);
const error = ref("");
/** The one whose loss is being asked about. */
const losing = ref("");
const busy = ref("");

async function load() {
  try {
    cards.value = await props.api.list();
    error.value = "";
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  }
}
async function act(id: string, f: () => Promise<void>) {
  busy.value = id;
  try {
    await f();
    losing.value = "";
    await load();
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  } finally {
    busy.value = "";
  }
}
const what = (c: BankCard) =>
  c.status === "BLOCKED" ? "Stopped. Ask the bank for a new one"
  : c.status === "RESTRICTED" ? "On hold at the bank"
  : c.activationDue ? "In the post. It works once you activate it"
  : c.onItsWay ? "Being made. We tell you when it is in the post"
  : c.replaced ? "Works until you use your new card"
  : `Valid to ${c.validTo}`;

const day = (d: string) => new Date(`${d}T00:00`).toLocaleDateString("en-IN", { day: "numeric", month: "short" });

let stop: (() => void) | undefined;
onMounted(() => { void load(); stop = onPush(() => void load()); });
onBeforeUnmount(() => stop?.());
</script>

<template>
  <section v-if="cards.length || error" aria-label="Cards" data-test="cards">
    <h2>Cards <span v-if="api.simulated" class="badge">simulated</span></h2>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div v-for="c in cards" :key="c.id" class="card" :data-test="c.id">
      <div class="plastic" :class="{ credit: c.credit, off: c.status !== 'ACTIVE' || c.replaced }">
        <span>{{ c.credit ? "Credit" : "Debit" }} card<i aria-hidden="true" /></span>
        <strong class="num">•• {{ c.last4 }}</strong>
        <span class="muted">{{ what(c) }}</span>
      </div>
      <template v-if="c.line && c.status !== 'BLOCKED'">
        <div class="bar" aria-hidden="true"><span :style="{ width: `${(100 * (c.line.limit - c.line.left)) / c.line.limit}%` }" /></div>
        <p>{{ money(c.line.left) }} left of {{ money(c.line.limit) }}</p>
      </template>
      <p v-if="c.line?.bill" class="muted">Last bill {{ money(c.line.bill.amount) }}, at least {{ money(c.line.bill.minimum) }} by {{ day(c.line.bill.due) }}</p>
      <button v-if="c.activationDue && c.status === 'ACTIVE' && losing !== c.id" class="primary" type="button" :disabled="busy === c.id" @click="act(c.id, () => api.activate(c.id))">I have it: activate</button>
      <button v-if="c.status === 'ACTIVE' && losing !== c.id" class="link" type="button" :disabled="busy === c.id" @click="losing = c.id">Lost it</button>
      <template v-if="losing === c.id">
        <p>Stop this card? It is refused from now on, and only the bank can open it again.</p>
        <div class="chips">
          <button type="button" :disabled="busy === c.id" @click="act(c.id, () => api.block(c.id))">Stop the card</button>
          <button type="button" @click="losing = ''">Keep it</button>
        </div>
      </template>
    </div>
  </section>
</template>

<style scoped>
.card { padding: 12px; }
.card > :not(.plastic, .primary) { margin-inline: 8px; }
.plastic { display: grid; gap: 4px; padding: 18px; border-radius: 18px; color: #fff; background: radial-gradient(120% 160% at 100% 0, #4d68c9 0, transparent 58%), linear-gradient(150deg, #24408e, #131d3d); }
.plastic.credit { background: radial-gradient(120% 160% at 100% 0, #c47a63 0, transparent 58%), linear-gradient(150deg, #5a3a66, #1c1838); }
.plastic.off { filter: saturate(.35) brightness(.86); }
.plastic > span:first-child { display: flex; justify-content: space-between; font-size: .88rem; }
.plastic i { width: 32px; height: 24px; border-radius: 6px; background: linear-gradient(135deg, #f7dc9a, #c9973f); }
.plastic strong { font-size: 1.4rem; letter-spacing: .02em; }
.plastic .muted { color: #e6eaf8; }
</style>
