<script setup lang="ts">
// Choose a bank offer for one product. The best one is chosen for you; the split shows exactly where the discount goes.
// For a pasted link the shopper confirms the name and the price they see; the service re-checks it before ordering.
import { computed, ref } from "vue";
import { useAction, useApp, type Pick } from "../context";
import { bestOffer, offerLine, parseRupees, rupees, split } from "../money";
import type { Quote } from "../model";
import Sheet from "../ui/Sheet.vue";
import StoreMark from "../ui/StoreMark.vue";
import ProductArt from "../ui/ProductArt.vue";

const props = defineProps<{ pick: Pick }>();
const emit = defineEmits<{ close: []; quoted: [q: Quote] }>();
const app = useApp();
const { busy, error, run } = useAction();

const product = "product" in props.pick ? props.pick.product : null;
const link = "link" in props.pick ? props.pick.link : null;
const store = product?.store ?? link!.store;
const title = ref(product?.name ?? link?.title ?? "");
const priceText = ref(product ? String(product.listMinor / 100) : "");
const listMinor = computed(() => (product ? product.listMinor : parseRupees(priceText.value) ?? 0));

const offers = computed(() =>
  (app.catalog.value?.offers ?? []).filter((o) => o.store === store)
    .map((o) => ({ offer: o, split: split(o, listMinor.value) }))
    .sort((a, b) => (b.split?.saveMinor ?? -1) - (a.split?.saveMinor ?? -1)));
const bestId = computed(() => bestOffer(offers.value.map((x) => x.offer), listMinor.value)?.id ?? "");
const chosen = ref("");
const chosenId = computed(() => (chosen.value && offers.value.some((x) => x.offer.id === chosen.value && x.split) ? chosen.value : bestId.value));
const s = computed(() => offers.value.find((x) => x.offer.id === chosenId.value)?.split ?? null);

async function next() {
  const q = await run(() =>
    product
      ? app.api.quote({ productId: product.id, offerId: chosenId.value })
      : app.api.quote({ linked: { store, url: link!.url, title: title.value.trim(), listMinor: listMinor.value }, offerId: chosenId.value }));
  if (q) emit("quoted", q);
}
</script>

<template>
  <Sheet :label="title || 'Choose a bank offer'" @close="emit('close')">
    <div class="om-row u-top">
      <ProductArt :kind="product?.kind ?? 'other'" small />
      <div class="u-grow u-min0">
        <div class="om-row gap-8"><StoreMark :store="store" class="xs" /><span class="om-small om-muted">{{ product?.category ?? "From your link" }}</span></div>
        <h2 class="om-h2 mt-6">{{ product ? product.name : "Product from your link" }}</h2>
        <div v-if="product" class="om-small om-muted om-num">List price {{ rupees(product.listMinor) }}</div>
      </div>
    </div>

    <template v-if="link">
      <div class="om-field mt-16">
        <label for="om-ltitle">Product name</label>
        <input id="om-ltitle" v-model="title" class="om-input" maxlength="80" placeholder="As shown on the store" />
      </div>
      <div class="om-field">
        <label for="om-lprice">Price on the store (₹)</label>
        <input id="om-lprice" v-model="priceText" class="om-input om-num" inputmode="decimal" placeholder="e.g. 24,990" />
        <span class="om-hint">We check the price again before your order is placed.</span>
      </div>
    </template>

    <h3 class="om-h3 mt-20 mb-10">Choose a bank offer</h3>
    <div class="om-stack" role="radiogroup" aria-label="Bank offers">
      <button v-for="x in offers" :key="x.offer.id" type="button" class="om-option" role="radio" :aria-checked="x.offer.id === chosenId"
        :disabled="!x.split" :class="{ 'u-off': !x.split }" @click="chosen = x.offer.id">
        <span class="om-radio" />
        <span class="u-grow u-min0">
          <span class="om-row gap-8"><b>{{ x.offer.bank }}</b><span v-if="x.offer.id === bestId" class="om-pill good">Best</span></span>
          <span class="om-small om-muted">{{ offerLine(x.offer) }}</span>
        </span>
        <span class="om-num u-right">
          <template v-if="x.split"><b class="u-good">−{{ rupees(x.split.saveMinor) }}</b></template>
          <span v-else class="om-small om-muted">Below minimum</span>
        </span>
      </button>
    </div>

    <div v-if="s" class="om-card flat mt-16 tint">
      <div class="om-kv"><span>List price</span><span>{{ rupees(listMinor) }}</span></div>
      <div class="om-kv"><span>Bank discount</span><span>−{{ rupees(s.discountMinor) }}</span></div>
      <div class="om-kv om-muted"><span>Cardholder's reward</span><span>+{{ rupees(s.earnMinor) }}</span></div>
      <div class="om-kv om-muted"><span>OfferMate fee</span><span>+{{ rupees(s.feeMinor) }}</span></div>
      <hr class="om-divider mt-8 mb-0" />
      <div class="om-kv total"><span>You pay</span><span>{{ rupees(s.payMinor) }}</span></div>
      <div class="om-kv"><span>You save</span><span class="good">{{ rupees(s.saveMinor) }}</span></div>
    </div>
    <p v-else-if="listMinor" class="om-small om-muted mt-16">None of these offers applies at this price.</p>

    <p v-if="error" class="om-error mt-14" role="alert">{{ error }}</p>
    <button class="om-btn mt-18" type="button" :disabled="!s || busy || (!!link && title.trim().length < 3)" @click="next">
      Continue{{ s ? ` · pay ${rupees(s.payMinor)}` : "" }}
    </button>
  </Sheet>
</template>
