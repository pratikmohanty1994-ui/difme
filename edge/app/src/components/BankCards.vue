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
  <section v-if="cards.length || error" class="view" aria-label="Cards" data-test="cards">
    <h2>Cards <span v-if="api.simulated" class="badge">simulated</span></h2>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div v-for="c in cards" :key="c.id" class="card" :data-test="c.id">
      <div class="row">
        <span>{{ c.credit ? "Credit" : "Debit" }} card •• {{ c.last4 }}<br /><span class="muted">{{ what(c) }}</span>
          <template v-if="c.line && c.status !== 'BLOCKED'"><br />{{ money(c.line.left) }} left of {{ money(c.line.limit) }}</template>
          <template v-if="c.line?.bill"><br />Last bill {{ money(c.line.bill.amount) }}, at least {{ money(c.line.bill.minimum) }} by {{ day(c.line.bill.due) }}</template></span>
        <button v-if="c.status === 'ACTIVE' && losing !== c.id" class="link" type="button" :disabled="busy === c.id" @click="losing = c.id">Lost it</button>
      </div>
      <button v-if="c.activationDue && c.status === 'ACTIVE' && losing !== c.id" class="primary" type="button" :disabled="busy === c.id" @click="act(c.id, () => api.activate(c.id))">I have it: activate</button>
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
