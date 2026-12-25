<script setup lang="ts">
// The budget the shopper gives their agent: an open mandate at vc-mandate-svc, signed on this phone (the holder key in
// the TEE), and a standing card mandate approved once with the card's passkey. It says how much per order and per
// month, the least a purchase must save, the card, the address and until when. Inside it the agent buys without asking
// again, each purchase checked against it as a closed mandate; anything outside it waits for the shopper.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ChevronDown, ChevronRight, CreditCard, Fingerprint, MapPin, Mic, Plus, Sparkles } from "@lucide/vue";
import { startCardEnrolment, useAction, useApp } from "../context";
import type { Address, BudgetRules, CardRef } from "../model";
import { parseRupees, rupees } from "../money";
import { LIMITS } from "../limits";
import { readIntent, type Intent } from "../intent";
import { day, kinds, often, problems, stars, total } from "../budgetRules";
import Amount from "../ui/Amount.vue";
import Sheet from "../ui/Sheet.vue";
import AddressForm from "../ui/AddressForm.vue";
import Protection from "./Protection.vue";
import BudgetRulesForm from "./BudgetRulesForm.vue";
import NetworkFields from "./NetworkFields.vue";

/** {@code said}: the limits as the person spoke them, read into the page to check at once. */
const props = defineProps<{ said?: string }>();
const emit = defineEmits<{ close: [] }>();
const app = useApp();
const { busy, error, run } = useAction();
const current = computed(() => (app.allowance.value && ["ACTIVE", "PAUSED"].includes(app.allowance.value.status) ? app.allowance.value : null));
/** Opened to set or change it; once signed, the sheet shows what is left to do with the card. */
const editing = ref(true);
const perOrder = ref(current.value ? String(current.value.perOrderMaxMinor / 100) : "25,000");
const perMonth = ref(current.value ? String(current.value.monthlyMaxMinor / 100) : "75,000");
const days = ref(90);
const DAYS = [30, 90, 180];
const minSave = ref(current.value?.budget ? String(current.value.budget.minSaveMinor / 100) : "100");
const rules = ref<BudgetRules>({ ...current.value?.budget?.rules });
const storeName = (id: string) => app.catalog.value?.stores.find((s) => s.id === id)?.name ?? id;
const addresses = ref<Address[] | null>(null);
const cards = ref<CardRef[] | null>(null);
const addressId = ref(current.value?.budget?.addressId);
const cardRef = ref(current.value?.budget?.cardRef);
const adding = ref(false);

/** Opens with limits already chosen, each one tap from changing; or their own words, or the whole form. All end in the same mandate. */
const step = ref<"say" | "check" | "form">("check");
const words = ref("");
const heard = ref<Intent | null>(null);
const EXAMPLE = "Up to 25,000 an order and 75,000 a month, for the next 3 months. Only from Amazon and Flipkart, rated 4 or more, at most twice a week. Only buy if I save at least 500.";
const read = () => readIntent(words.value, cards.value ?? [], addresses.value ?? [], app.catalog.value?.stores, kinds(app.catalog.value));
const show = (minor: number) => (minor / 100).toLocaleString("en-IN");
function understand() {
  const h = read();
  heard.value = h;
  if (h.perOrderMinor) perOrder.value = show(h.perOrderMinor.value);
  if (h.perMonthMinor) perMonth.value = show(h.perMonthMinor.value);
  else if (perOrderMinor.value && perMonthMinor.value && perMonthMinor.value < perOrderMinor.value) perMonth.value = perOrder.value;
  if (h.minSaveMinor) minSave.value = show(h.minSaveMinor.value);
  if (h.days) days.value = h.days.value;
  const { stores, categories, goods, minOrderMinor, minRatingTenths, often: freq, startsAtMs } = h;
  rules.value = { ...rules.value, ...Object.fromEntries(Object.entries({ stores, categories, goods, minOrderMinor, minRatingTenths, often: freq, startsAtMs }).filter(([, v]) => v).map(([k, v]) => [k, v!.value])) };
  pick(h);
  error.value = "";
  step.value = "check";
}
function pick(h: Intent) {
  if (h.cardRef) cardRef.value = h.cardRef.value;
  if (h.addressId) addressId.value = h.addressId.value;
}
watch(step, () => nextTick(() => document.querySelector(".om-sheet")?.scrollTo?.(0, 0)));
/** Opens the form at one limit. */
async function change(id: string) {
  step.value = "form";
  await nextTick();
  await nextTick(); // after the sheet went back to its top
  document.getElementById(id)?.focus();
}
const endsAt = computed(() => Date.now() + days.value * 86_400_000);
const ends = computed(() => day(endsAt.value));
const amount = (minor: number | null) => (minor === null ? "Not set" : rupees(minor));
const limits = computed(() => [
  { id: "om-al-save", label: "Buys only if you save", value: `${amount(minSaveMinor.value)} or more`, said: heard.value?.minSaveMinor?.said },
  { id: "om-al-days", label: "Ends on", value: `${ends.value}, in ${days.value} days`, said: heard.value?.days?.said },
]);
const more = computed(() => also(rules.value, heard.value));
const said = (v?: { said: string }) => (v ? `You said “${v.said}”` : undefined);
/** Round amounts to step through, up to the most the service takes. */
const STEPS = [1, 2, 5, 10, 15, 25, 50, 75, 100, 150, 200, 300, 500].map((k) => k * 100_000).filter((v) => v >= LIMITS.allowance.perOrderMin && v <= LIMITS.allowance.max);
const setOrder = (v: number) => { perOrder.value = show(v); if ((perMonthMinor.value ?? 0) < v) perMonth.value = show(v); };
/** The limits a budget may have too; one that isn't set is shown as that. */
function also(r: BudgetRules, h: Intent | null) {
  const row = (id: string, label: string, value: string | undefined, none: string, said?: { said: string }) => ({ id, label, value: value ?? none, said: value === undefined ? undefined : said?.said, open: value === undefined });
  return [
    row("om-al-stores", "Only from", r.stores?.map(storeName).join(", "), "Any store", h?.stores),
    row("om-al-categories", "Only these kinds of product", r.categories?.join(", "), "Any kind", h?.categories),
    row("om-al-goods", "Only products named", r.goods?.join(", "), "Any product", h?.goods),
    row("om-al-least", "One order, at least", r.minOrderMinor ? rupees(r.minOrderMinor) : undefined, "No minimum", h?.minOrderMinor),
    row("om-al-rating", "Rated at least", r.minRatingTenths ? `${stars(r.minRatingTenths)} out of 5` : undefined, "Any rating", h?.minRatingTenths),
    row("om-al-often", "How often, at most", r.often && often(r.often), "No limit", h?.often),
    row("om-al-start", "Starts", r.startsAtMs ? day(r.startsAtMs) : undefined, "Right away", h?.startsAtMs),
  ];
}
/** The same for every budget: what the agent is, and what it can't do. */
const FIXED = [["Items in one order", "One"], ["Who buys", "Your OfferMate agent, on its own"], ["Subscriptions", "Not allowed"]] as const;
const shown = computed(() => ({ perOrderMinor: perOrderMinor.value, perMonthMinor: perMonthMinor.value, days: days.value, endsAtMs: endsAt.value, rules: rules.value, minSaveMinor: minSaveMinor.value,
  storeName, sample: app.catalog.value?.sample }));
const chosenCard = computed(() => cards.value?.find((c) => c.ref === cardRef.value));
const chosenAddress = computed(() => addresses.value?.find((a) => a.id === addressId.value));

async function load() {
  const [a, c] = await Promise.all([app.api.addresses(), app.api.cards()]);
  addresses.value = a;
  cards.value = c;
  if (!a.some((x) => x.id === addressId.value)) addressId.value = (a.find((x) => x.isDefault) ?? a[0])?.id;
  if (!c.some((x) => x.ref === cardRef.value)) cardRef.value = c[0]?.ref;
  if (step.value === "check") pick(read()); // a card or address named before it was added here
}
async function refresh() {
  app.allowance.value = await app.api.allowance();
}
// back from the card's page: its card, or its approval of the budget, may be there now
const onFocus = () => void Promise.all([load(), refresh()]).catch(() => undefined);
onMounted(async () => {
  await run(load);
  if (props.said) { words.value = props.said; understand(); }
  window.addEventListener("focus", onFocus);
});
onBeforeUnmount(() => window.removeEventListener("focus", onFocus));

function saved(a: Address) {
  adding.value = false;
  addresses.value = [...(addresses.value ?? []), a];
  addressId.value = a.id;
}
async function addCard() {
  const done = await run(() => startCardEnrolment(app));
  if (done) await run(load);
  else if (done === false) app.toast("Finish adding the card on the page that opened, then come back.");
}

const perOrderMinor = computed(() => parseRupees(perOrder.value));
const perMonthMinor = computed(() => parseRupees(perMonth.value));
const minSaveMinor = computed(() => (minSave.value.trim() === "0" ? 0 : parseRupees(minSave.value)));
const budget = computed(() => current.value?.budget ?? null);
const payCard = computed(() => cards.value?.find((c) => c.ref === budget.value?.cardRef));
const sendTo = computed(() => addresses.value?.find((a) => a.id === budget.value?.addressId));
const L = LIMITS.allowance;
const ruleProblem = computed(() => problems(rules.value, perOrderMinor.value, endsAt.value)[0] ?? "");
// checked before the budget in force is ended, so a new one is never refused after that
const ok = computed(() => !!perOrderMinor.value && !!perMonthMinor.value && perOrderMinor.value >= L.perOrderMin && perMonthMinor.value >= perOrderMinor.value && perMonthMinor.value <= L.max
  && minSaveMinor.value !== null && minSaveMinor.value < perOrderMinor.value && !!addressId.value && !!cardRef.value && !ruleProblem.value && app.device.kind !== "none");
const wrong = computed(() => {
  const o = perOrderMinor.value, m = perMonthMinor.value, s = minSaveMinor.value;
  if (o && o < L.perOrderMin) return `One order: at least ${rupees(L.perOrderMin)}.`;
  if (o && m && m < o) return "One month is at least the most for one order.";
  if (m && m > L.max) return `One month: at most ${rupees(L.max)}.`;
  return o && s !== null && s >= o ? "The least saving is less than the most for one order." : ruleProblem.value;
});
const spentShare = computed(() => (current.value ? { width: `${Math.min(100, Math.round((current.value.spentMinor / current.value.monthlyMaxMinor) * 100))}%` } : {}));

async function sign() {
  const a = await run(async () => {
    // a new budget replaces the one in force, which the shopper ends with the same key
    if (current.value) app.allowance.value = await app.api.revokeAllowance(current.value.mandateId, await app.device.confirm("revoke", current.value.mandateId));
    const draft = await app.api.draftAllowance({ perOrderMaxMinor: perOrderMinor.value!, monthlyMaxMinor: perMonthMinor.value!, validDays: days.value, holder: await app.device.holder(),
      budget: { addressId: addressId.value!, cardRef: cardRef.value!, minSaveMinor: minSaveMinor.value!, ...(Object.keys(rules.value).length && { rules: JSON.parse(JSON.stringify(rules.value)) as BudgetRules }) } });
    const signed = await app.device.signMandate(draft.mandate);
    const proof = await app.device.confirm("register", draft.mandateId, signed.digest);
    return app.api.registerAllowance(draft.mandateId, signed.jws, proof);
  });
  if (!a) return;
  app.allowance.value = a;
  editing.value = false;
  if (a.budget?.approvalUrl) await approveOnCard();
}

/** The card's own approval of the budget, once, on the agent PSP's page. */
async function approveOnCard() {
  const url = budget.value?.approvalUrl;
  if (!url) return;
  await run(() => app.device.open(url));
  await run(refresh);
  if (budget.value?.cardStatus !== "ACTIVE") return;
  app.toast("Your budget is on. Tell your agents what to buy.");
  emit("close");
}
</script>

<template>
  <Sheet label="Your budget" @close="emit('close')">
    <h2 class="om-h2 mb-4">Your budget</h2>
    <p v-if="step !== 'check' || !editing" class="om-hint mb-16">Your agents buy inside these limits without asking again. Turn it off any time.</p>

    <div v-if="current && !editing" class="om-card tint">
      <div class="om-kv"><span>Per order</span><b>{{ rupees(current.perOrderMaxMinor) }}</b></div>
      <div class="om-kv"><span>Per month</span><b>{{ rupees(current.monthlyMaxMinor) }}</b></div>
      <template v-if="budget">
        <div class="om-kv"><span>Buys only if it saves</span><b>{{ rupees(budget.minSaveMinor) }}</b></div>
        <div v-if="payCard" class="om-kv"><span>Pays with</span><b>{{ payCard.bank }} •• {{ payCard.last4 }}</b></div>
        <div v-if="sendTo" class="om-kv"><span>Sends to</span><b>{{ sendTo.label }}, {{ sendTo.city }}</b></div>
        <template v-for="l in also(budget.rules ?? {}, null)" :key="l.id"><div v-if="!l.open" class="om-kv" :data-test="l.id"><span>{{ l.label }}</span><b>{{ l.value }}</b></div></template>
      </template>
      <div class="om-progress mt-8" role="img" :aria-label="`${rupees(current.spentMinor)} used this month`"><span :style="spentShare" /></div>
      <div class="om-small om-muted mt-6">{{ rupees(current.spentMinor) }} used · until {{ new Date(current.expiresAtMs).toLocaleDateString("en-IN", { day: "numeric", month: "short", year: "numeric" }) }}</div>
      <template v-if="budget?.cardStatus === 'WAITING'">
        <p class="om-hint mt-12 mb-0">Until your card approves this budget, your agents ask you about every purchase.</p>
        <button v-if="budget.approvalUrl" class="om-btn small mt-12" type="button" :disabled="busy" @click="approveOnCard"><CreditCard :size="18" />Approve with my card</button>
      </template>
      <p v-else-if="budget?.cardStatus === 'ENDED'" class="om-hint mt-12 mb-0">Your card's approval has ended. Change the budget to approve it again.</p>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
    </div>

    <form v-else-if="step === 'say'" @submit.prevent="understand">
      <div class="om-field">
        <label for="om-al-words">Say it in your own words</label>
        <textarea id="om-al-words" v-model="words" class="om-input area" rows="6" maxlength="500" :placeholder="EXAMPLE" />
      </div>
      <button v-if="!words" class="om-chip mb-12" type="button" @click="words = EXAMPLE">Use this example</button>
      <p class="om-hint">Next you see each limit on its own. Your agents are bound by those, not by the sentence. Your words stay on this phone.</p>
      <button class="om-btn" type="submit" :disabled="!words.trim() || cards === null || addresses === null"><Sparkles :size="18" />Show me my limits</button>
      <button class="om-btn ghost mt-4" type="button" @click="step = 'check'">Back to my limits</button>
      <p v-if="error" class="om-error" role="alert">{{ error }}</p>
    </form>

    <div v-else-if="step === 'check'">
      <p class="om-hint mb-8">{{ heard ? "This is what we understood. Check each limit: you sign these." : "We chose a safe start. Change anything, then confirm." }}</p>
      <div v-if="heard?.notes.length" class="om-sample" role="alert"><p v-for="n in heard.notes" :key="n" class="m-0">{{ n }}</p></div>
      <div class="om-list" aria-label="Your limits">
        <Amount data-test="om-al-order" label="One order, at most" :value="perOrderMinor" :steps="STEPS" :said="said(heard?.perOrderMinor)" @set="setOrder" @type="change('om-al-order')" />
        <Amount data-test="om-al-month" label="One month, at most" :value="perMonthMinor" :steps="STEPS.filter((v) => v >= (perOrderMinor ?? 0))" :said="said(heard?.perMonthMinor)" @set="(v) => (perMonth = show(v))" @type="change('om-al-month')" />
        <button v-if="chosenCard" type="button" class="om-li" aria-label="Change: Pays with" @click="change('om-al-card')"><span class="om-mark u-cardart"><CreditCard :size="18" /></span><span class="grow"><span class="sub">Pays with</span><br /><b>{{ chosenCard.bank }} · {{ chosenCard.network }} •• {{ chosenCard.last4 }}</b></span><ChevronRight :size="18" class="om-muted" /></button>
        <div v-else class="om-li"><span class="om-mark u-soft"><CreditCard :size="18" /></span><span class="grow"><span class="sub">Pays with</span><br /><b>No card yet</b></span><button type="button" class="om-btn small alt fit" :disabled="busy" @click="addCard">Add a card</button></div>
        <button v-if="chosenAddress" type="button" class="om-li" aria-label="Change: Delivers to" @click="change('om-al-address')"><span class="om-mark u-soft"><MapPin :size="18" /></span><span class="grow"><span class="sub">Delivers to</span><br /><b>{{ chosenAddress.label }}, {{ chosenAddress.line }}, {{ chosenAddress.city }}</b></span><ChevronRight :size="18" class="om-muted" /></button>
        <div v-else-if="!adding" class="om-li"><span class="om-mark u-soft"><MapPin :size="18" /></span><span class="grow"><span class="sub">Delivers to</span><br /><b>No address yet</b></span><button type="button" class="om-btn small alt fit" @click="adding = true">Add an address</button></div>
        <AddressForm v-if="adding" class="pt-16" @saved="saved" @cancel="adding = false" />
        <button v-for="l in limits" :key="l.id" type="button" class="om-li" :data-test="l.id" :aria-label="`Change: ${l.label}`" @click="change(l.id)"><span class="grow"><span class="sub">{{ l.label }}</span><br /><b>{{ l.value }}</b><template v-if="heard"><br /><span class="om-small" :class="l.said ? 'u-good' : 'om-muted'">{{ said(l.said ? { said: l.said } : undefined) ?? "You didn't say, so this is our suggestion" }}</span></template></span><ChevronRight :size="18" class="om-muted" /></button>
        <details class="om-more" :open="more.some((l) => l.said)">
          <summary><span>More limits<br /><span class="om-small om-muted u-normal">{{ more.some((l) => !l.open) ? `${more.filter((l) => !l.open).length} set` : "Stores, products, ratings, how often" }}</span></span><ChevronDown :size="18" /></summary>
          <div class="om-list">
            <button v-for="l in more" :key="l.id" type="button" class="om-li" :data-test="l.id" :aria-label="`Change: ${l.label}`" @click="change(l.id)"><span class="grow"><span class="sub">{{ l.label }}</span><br /><b>{{ l.value }}</b><template v-if="heard"><br /><span class="om-small" :class="l.said ? 'u-good' : 'om-muted'">{{ l.said ? `You said “${l.said}”` : l.open ? "You set no limit here" : "You chose this" }}</span></template></span><ChevronRight :size="18" class="om-muted" /></button>
            <div v-for="[label, value] in FIXED" :key="label" class="om-li"><span class="grow"><span class="sub">{{ label }}</span><br /><b>{{ value }}</b></span></div>
            <div v-if="perMonthMinor" class="om-li"><span class="grow"><span class="sub">All orders until it ends, at most</span><br /><b>{{ rupees(total(perMonthMinor, days)) }}</b></span></div>
          </div>
          <NetworkFields class="mb-12" v-bind="shown" />
        </details>
        <details class="om-more"><summary><span>What keeps your agents inside it</span><ChevronDown :size="18" /></summary><Protection :sample="app.catalog.value?.sample" /></details>
      </div>
      <button type="button" class="om-strip u-soft mt-8" @click="step = 'say'"><Mic :size="20" /><b class="u-grow">{{ heard ? "Say it again" : "Say it in your own words" }}</b><ChevronRight :size="18" /></button>
      <button class="om-btn ghost mt-4" type="button" @click="step = 'form'">Edit all limits</button>
      <button v-if="current" class="om-btn ghost" type="button" @click="emit('close')">Keep the current one</button>
      <div class="om-actions">
        <p v-if="wrong" class="om-error" role="alert">{{ wrong }}</p>
        <p v-if="error" class="om-error" role="alert">{{ error }}</p>
        <p v-if="app.device.kind === 'none'" class="om-sample">Set your budget in the OfferMate app on your phone: only your phone can confirm it.</p>
        <button class="om-btn" type="button" :disabled="!ok || busy" @click="sign"><Fingerprint :size="20" />Confirm my budget</button>
      </div>
    </div>

    <div v-else>
      <div class="om-grid2">
        <div class="om-field">
          <label for="om-al-order">One order, at most (₹)</label>
          <input id="om-al-order" v-model="perOrder" class="om-input" inputmode="decimal" autocomplete="off" />
        </div>
        <div class="om-field">
          <label for="om-al-month">One month, at most (₹)</label>
          <input id="om-al-month" v-model="perMonth" class="om-input" inputmode="decimal" autocomplete="off" />
        </div>
      </div>
      <p v-if="wrong" class="om-error" role="alert">{{ wrong }}</p>
      <div class="om-field">
        <label for="om-al-save">Only buy if I save at least (₹)</label>
        <input id="om-al-save" v-model="minSave" class="om-input" inputmode="decimal" autocomplete="off" />
      </div>

      <p id="om-al-card" class="om-label mb-6" tabindex="-1">Pay with</p>
      <div v-if="cards === null" class="om-skel h-72" />
      <template v-else>
        <div class="om-stack" role="radiogroup" aria-label="Pay with">
          <button v-for="c in cards" :key="c.ref" type="button" class="om-option" role="radio" :aria-checked="cardRef === c.ref" @click="cardRef = c.ref">
            <span class="om-radio" /><span class="u-grow">{{ c.bank }} · {{ c.network }} •• {{ c.last4 }}</span>
          </button>
        </div>
        <button class="om-btn ghost mt-4" type="button" :disabled="busy" @click="addCard"><Plus :size="18" />Add a card</button>
      </template>

      <p id="om-al-address" class="om-label mt-12 mb-6" tabindex="-1">Deliver to</p>
      <div v-if="addresses === null" class="om-skel h-72" />
      <template v-else>
        <div class="om-stack" role="radiogroup" aria-label="Deliver to">
          <button v-for="a in addresses" :key="a.id" type="button" class="om-option" role="radio" :aria-checked="addressId === a.id" @click="addressId = a.id">
            <span class="om-radio" /><span class="u-grow u-min0"><b>{{ a.label }}</b> · {{ a.name }}<br /><span class="om-small om-muted">{{ a.line }}, {{ a.city }} {{ a.pincode }}</span></span>
          </button>
        </div>
        <AddressForm v-if="adding" class="mt-12" @saved="saved" @cancel="adding = false" />
        <button v-else class="om-btn ghost mt-4" type="button" @click="adding = true"><Plus :size="18" />Add an address</button>
      </template>

      <p id="om-al-days" class="om-label mt-12 mb-6" tabindex="-1">Keep it on for</p>
      <div class="om-seg" role="tablist" aria-label="Valid for">
        <button v-for="d in DAYS.includes(days) ? DAYS : [...DAYS, days].sort((x, y) => x - y)" :key="d" type="button" role="tab" :aria-selected="days === d" @click="days = d">{{ d }} days</button>
      </div>
      <BudgetRulesForm v-model="rules" :catalog="app.catalog.value" />
      <NetworkFields class="mb-12" v-bind="shown" />
      <ul class="om-hint">
        <li>With a partner's card, the shop's bill is in the partner's name, not yours.</li>
        <li>Your bank may still ask you to approve a payment, more often above ₹15,000.</li>
        <li>You get a notice of every purchase, and can turn this off at any time.</li>
      </ul>
      <div class="om-actions">
        <p v-if="error" class="om-error" role="alert">{{ error }}</p>
        <p v-if="app.device.kind === 'none'" class="om-sample">Set your budget in the OfferMate app on your phone: only your phone can confirm it.</p>
        <button class="om-btn" type="button" :disabled="!ok || busy" @click="sign"><Fingerprint :size="20" />Confirm my budget</button>
      </div>
    </div>
    <Protection v-if="current && !editing" class="mt-12" :sample="app.catalog.value?.sample" />
  </Sheet>
</template>
