<script setup lang="ts">
// A drawn picture for each kind of product (original artwork: no store images are shipped).
import type { ProductKind } from "../model";

defineProps<{ kind: ProductKind; small?: boolean }>();
</script>

<template>
  <div class="om-art" :class="[{ sm: small }, kind]" aria-hidden="true">
    <svg viewBox="0 0 120 120" role="presentation">
      <ellipse class="shade" cx="60" cy="106" rx="36" ry="5" />
      <g v-if="kind === 'phone'"><rect class="b" x="38" y="16" width="44" height="86" rx="9" /><rect class="s" x="42" y="21" width="36" height="76" rx="5" /><rect class="b" x="53" y="24" width="14" height="4" rx="2" /><circle class="a" cx="60" cy="52" r="11" /><rect class="l" x="48" y="72" width="24" height="4" rx="2" /><rect class="l" x="52" y="80" width="16" height="4" rx="2" /></g>
      <g v-else-if="kind === 'tablet'"><rect class="b" x="24" y="22" width="72" height="80" rx="9" /><rect class="s" x="29" y="27" width="62" height="70" rx="5" /><rect class="a" x="36" y="35" width="22" height="22" rx="5" /><rect class="l" x="63" y="35" width="21" height="22" rx="5" /><rect class="l" x="36" y="63" width="48" height="5" rx="2.5" /><rect class="l" x="36" y="73" width="34" height="5" rx="2.5" /></g>
      <g v-else-if="kind === 'laptop'"><rect class="b" x="24" y="30" width="72" height="50" rx="6" /><rect class="s" x="29" y="35" width="62" height="40" rx="3" /><path class="a" d="M29 66 48 50l14 11 12-9 17 13v7a3 3 0 0 1-3 3H32a3 3 0 0 1-3-3z" /><circle class="l" cx="79" cy="45" r="5" /><path class="c" d="M14 80h92l-7 13a5 5 0 0 1-4 2H25a5 5 0 0 1-4-2z" /><rect class="b" x="50" y="82" width="20" height="4" rx="2" /></g>
      <g v-else-if="kind === 'washer'"><rect class="c" x="28" y="16" width="64" height="86" rx="7" /><rect class="l" x="28" y="16" width="64" height="16" rx="7" /><circle class="b" cx="80" cy="24" r="4" /><rect class="a" x="36" y="21" width="18" height="6" rx="3" /><circle class="b" cx="60" cy="66" r="25" /><circle class="s" cx="60" cy="66" r="19" /><path class="a" d="M42 70c6-6 11 5 18 0s12 4 18-1a19 19 0 0 1-36 1z" /></g>
      <g v-else-if="kind === 'headphones'"><path class="line" d="M29 68V56a31 31 0 0 1 62 0v12" /><rect class="a" x="20" y="60" width="20" height="36" rx="10" /><rect class="a" x="80" y="60" width="20" height="36" rx="10" /><rect class="b" x="33" y="64" width="9" height="28" rx="4.5" /><rect class="b" x="78" y="64" width="9" height="28" rx="4.5" /></g>
      <g v-else-if="kind === 'tv'"><rect class="b" x="12" y="26" width="96" height="60" rx="5" /><rect class="s" x="16" y="30" width="88" height="52" rx="2" /><path class="a" d="M16 72 42 48l20 18 16-14 26 22v6a2 2 0 0 1-2 2H18a2 2 0 0 1-2-2z" /><circle class="l" cx="84" cy="43" r="6" /><path class="b" d="M38 86h8l-6 15h-6zM74 86h8l4 15h-6z" /></g>
      <g v-else-if="kind === 'shoe'"><path class="a" d="M16 66c10 4 20-4 25-20 9 8 16 7 23 6 5 12 16 17 29 20 9 2 12 7 11 16H16z" /><path class="b" d="M14 86h91v5a7 7 0 0 1-7 7H22a8 8 0 0 1-8-8z" /><path class="line thin" d="m52 57-7 7m15-6-8 9m16-5-8 9" /><path class="s" d="M16 66c4 2 9 1 13-2v14H16z" /></g>
      <g v-else-if="kind === 'watch'"><path class="c" d="M44 14h32l3 24H41zM41 82h38l-3 22H44z" /><rect class="b" x="34" y="34" width="52" height="52" rx="15" /><rect class="s" x="39" y="39" width="42" height="42" rx="11" /><path class="arc" d="M60 47a13 13 0 1 1-12 8" /><circle class="a" cx="60" cy="60" r="4" /></g>
      <g v-else-if="kind === 'kurta'"><path class="a" d="M46 18h28l20 14-8 20-9-4v54H43V48l-9 4-8-20z" /><path class="s" d="M52 18h16l-8 20z" /><path class="line thin" d="M60 38v26" /><path class="l" d="M43 92h34v10H43z" /></g>
      <g v-else-if="kind === 'home'"><rect class="b" x="14" y="34" width="92" height="40" rx="8" /><rect class="c" x="24" y="46" width="32" height="20" rx="6" /><rect class="c" x="64" y="46" width="32" height="20" rx="6" /><path class="a" d="M12 66h96a4 4 0 0 1 4 4v22H8V70a4 4 0 0 1 4-4z" /><path class="l" d="M8 78h104v5H8z" /><path class="b" d="M14 92h7v9h-7zM99 92h7v9h-7z" /></g>
      <g v-else><path class="a" d="m60 18 40 18v46l-40 20-40-20V36z" /><path class="l" d="m60 18 40 18-40 19-40-19z" /><path class="s" d="m42 26 40 19v14l-10 5V50L32 31z" /></g>
    </svg>
  </div>
</template>
