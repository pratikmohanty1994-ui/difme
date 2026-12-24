<script setup lang="ts">
// What a purchase's price is made of: the store's price, the coupon, the bank offer and delivery.
import type { CouponUse } from "../model";
import { rupees } from "../money";

defineProps<{
  /** What the store asks before the bank offer: a split's listMinor. */
  dueMinor: number;
  product: { coupon?: CouponUse; deliveryMinor?: number };
  bank: string;
  discountMinor: number;
}>();
</script>

<template>
  <div class="om-kv"><span>Price at the store</span><span>{{ rupees(dueMinor - (product.deliveryMinor ?? 0) + (product.coupon?.offMinor ?? 0)) }}</span></div>
  <div v-if="product.coupon" class="om-kv"><span>Coupon {{ product.coupon.code }}</span><span class="good">−{{ rupees(product.coupon.offMinor) }}</span></div>
  <div class="om-kv"><span>{{ bank }} offer</span><span class="good">−{{ rupees(discountMinor) }}</span></div>
  <div v-if="product.deliveryMinor !== undefined" class="om-kv"><span>Delivery</span><span>{{ product.deliveryMinor ? `+${rupees(product.deliveryMinor)}` : "Free" }}</span></div>
</template>
