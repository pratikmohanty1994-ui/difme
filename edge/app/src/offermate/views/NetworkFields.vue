<script setup lang="ts">
// Every limit an agent mandate can carry at the card networks, by the names Visa Intelligent Commerce and Mastercard's
// public Verifiable Intent draft give it, with this budget's value and who checks it (ADR-030, ADR-042). What this budget
// doesn't use is listed too, with why. The Mastercard names are the public draft's, not fields of its live service.
import { computed } from "vue";
import { ChevronDown } from "@lucide/vue";
import type { BudgetRules } from "../model";
import { areaName } from "../areas";
import type { AreaId } from "../model";
import { rupees } from "../money";
import { day, often, stars, total } from "../budgetRules";

const props = defineProps<{ perOrderMinor: number | null; perMonthMinor: number | null; days: number; endsAtMs: number; rules: BudgetRules; minSaveMinor?: number | null; totalMinor?: number;
  storeName: (id: string) => string; sample?: boolean;
  /** Set for a buying partner's card budget: what it earns from, and the least it earns. */
  partner?: { areas?: AreaId[]; minYieldPct: number } }>();
interface Row { name: string; value: string; visa?: string; mc?: string; by: string }
const money = (m: number | null | undefined) => (m === null || m === undefined ? "Not set" : rupees(m));
const NETWORK = "The card network and OfferMate's mandate service", OURS = "OfferMate's mandate service", PSP = "Your agent's payment service and OfferMate's mandate service";
const rows = computed<Row[]>(() => {
  const r = props.rules;
  if (props.partner) return [
    { name: "Who buys", value: "Your buying partner agent, on its own", visa: "purchaseType: PURCHASE_AUTONOMOUS", mc: "mode: autonomous · cnf (the agent's key)", by: "The card network" },
    { name: "Stores", value: "OfferMate's orders only", visa: "preferredMerchantName", mc: "checkout.allowed_merchants · payment.allowed_payees", by: "The card network" },
    { name: "What it earns from", value: props.partner.areas?.map(areaName).join(", ") ?? "Every area", visa: "merchantCategory", by: "The exchange, at every bid. The network only shows it" },
    { name: "Products", value: "The order your agent won, nothing else", visa: "description", mc: "checkout.line_items: acceptable_items", by: "The exchange. The network only shows it" },
    { name: "Items in one order", value: "1", visa: "quantity", mc: "checkout.line_items: quantity", by: "OfferMate, whose orders are for one item. The network only shows it" },
    { name: "One order, at most", value: money(props.perOrderMinor), mc: "payment.amount_range: max", by: "Your agent's payment service and the exchange" },
    { name: "All orders until it ends, at most", value: money(props.totalMinor), visa: "declineThreshold: amount", mc: "payment.budget: max", by: "The card network and the exchange" },
    { name: "Currency", value: "Indian rupees", visa: "declineThreshold: currencyCode", mc: "currency", by: "The card network" },
    { name: "How often, at most", value: "No limit but the budget", mc: "payment.agent_recurrence (not sent)", by: "Not set" },
    { name: "Ends", value: day(props.endsAtMs), visa: "effectiveUntilTime", mc: "exp · payment.agent_recurrence: end_date", by: "The card network and the exchange" },
    { name: "Earns at least", value: `${props.partner.minYieldPct}%`, by: "The exchange" },
    { name: "Subscriptions", value: "Not allowed", visa: "recurringFrequency (not sent)", mc: "payment.recurrence (not used)", by: "Your agent can't start one" },
    { name: "Store type code", value: "Not used: OfferMate is named instead", visa: "merchantCategoryCode (not sent)", by: "Not needed" },
  ];
  return [
    { name: "Who buys", value: "Your OfferMate agent, on its own", visa: "purchaseType: PURCHASE_AUTONOMOUS", mc: "mode: autonomous · cnf (the agent's key)", by: "The card network" },
    { name: "Stores", value: r.stores?.map(props.storeName).join(", ") ?? "Any store OfferMate supports", visa: "preferredMerchantName", mc: "checkout.allowed_merchants · payment.allowed_payees", by: NETWORK },
    { name: "Kinds of product", value: r.categories?.join(", ") ?? "Any", visa: "merchantCategory", by: `${OURS}. The network only shows it` },
    { name: "Products", value: r.goods?.join(", ") ?? "Any", visa: "description", mc: "checkout.line_items: acceptable_items", by: `${OURS}. The network only shows it` },
    { name: "Items in one order", value: "1", visa: "quantity", mc: "checkout.line_items: quantity", by: OURS },
    { name: "One order, at most", value: money(props.perOrderMinor), mc: "payment.amount_range: max", by: PSP },
    { name: "One order, at least", value: r.minOrderMinor ? money(r.minOrderMinor) : "No minimum", mc: "payment.amount_range: min", by: OURS },
    { name: "All orders until it ends, at most", value: money(props.totalMinor ?? (props.perMonthMinor === null ? null : total(props.perMonthMinor, props.days))), visa: "declineThreshold: amount", mc: "payment.budget: max", by: NETWORK },
    { name: "Currency", value: "Indian rupees", visa: "declineThreshold: currencyCode", mc: "currency", by: NETWORK },
    { name: "How often, at most", value: r.often ? often(r.often) : "No limit", mc: "payment.agent_recurrence: frequency, max_occurrences", by: PSP },
    { name: "Starts", value: r.startsAtMs ? day(r.startsAtMs) : "Right away", mc: "payment.agent_recurrence: start_date", by: OURS },
    { name: "Ends", value: day(props.endsAtMs), visa: "effectiveUntilTime", mc: "exp · payment.agent_recurrence: end_date", by: NETWORK },
    { name: "One month, at most", value: money(props.perMonthMinor), by: OURS },
    { name: "Saves at least", value: money(props.minSaveMinor), by: OURS },
    { name: "Rated at least", value: r.minRatingTenths ? stars(r.minRatingTenths) : "Any rating", by: OURS },
    { name: "Delivery address", value: "Only the one you chose", by: OURS },
    { name: "Subscriptions", value: "Not allowed", visa: "recurringFrequency (not sent)", mc: "payment.recurrence (not used)", by: "Your agent can't start one" },
    { name: "Store type code", value: "Not used: your stores are named instead", visa: "merchantCategoryCode (not sent)", by: "Not needed" },
  ];
});
</script>

<template>
  <details class="om-card om-net">
    <summary><b>Card network details</b><ChevronDown :size="18" /></summary>
    <p class="om-hint mt-8">Each limit by the name the card networks give it, and who refuses a payment that breaks it. Rows without a network name are OfferMate's own limits.</p>
    <dl>
      <div v-for="r in rows" :key="r.name" :data-net="r.name">
        <dt>{{ r.name }}</dt><dd><b>{{ r.value }}</b></dd>
        <dd v-if="r.visa" class="om-small"><span class="om-muted">Visa</span> <code>{{ r.visa }}</code></dd>
        <dd v-if="r.mc" class="om-small"><span class="om-muted">Mastercard</span> <code>{{ r.mc }}</code></dd>
        <dd class="om-small om-muted">Checked by: {{ r.by }}</dd>
      </div>
    </dl>
    <p class="om-hint mb-0">Visa's names are those of Visa Intelligent Commerce. Mastercard's are those of its public Verifiable Intent draft 0.1.<template v-if="sample"> In this demo the card network is simulated.</template></p>
  </details>
</template>
