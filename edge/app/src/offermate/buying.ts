// What a screen says about a way to buy, and the shopper's own visit to a store (ADR-046): shared by the product,
// store and compare screens.
import type { AppContext } from "./context";
import { bestWay, type Best } from "./best";
import type { Catalog, Product, StoreId } from "./model";
import { rupees } from "./money";
import { searchUrl } from "./live";
import { canOpenInside, openInside } from "./shell";
import { storeName } from "./stores";

export function parts(b: Best): string[] {
  const out: string[] = [];
  if (b.coupon) out.push(`Coupon ${b.coupon.code} −${rupees(b.couponMinor)}`);
  if (b.offer) out.push(`${b.offer.bank} offer, ${b.how === "own" ? "with your card" : "with a partner's card"}${b.offer.code ? `, code ${b.offer.code}` : ""}`);
  return out;
}

/** What the store charges for delivery, on top of the price; "" when its page doesn't say. */
export const delivery = (b: Best): string => (b.product.deliveryMinor === undefined ? "" : b.product.deliveryMinor ? `+ ${rupees(b.product.deliveryMinor)} delivery` : "Free delivery");

/** What the shopper pays buying it themselves at the store: the coupon, and the bank offer only with their own card. */
export function alone(b: Best, catalog: Catalog, banks: string[]): number {
  const mine: Catalog = { ...catalog, offers: catalog.offers.filter((o) => banks.includes(o.bank)) };
  return bestWay(b.product, mine, banks).payMinor;
}

/** Amazon's rules don't allow its pages inside another app, so it always opens in the shopper's browser. */
const BROWSER_ONLY = new Set<StoreId>(["amazon"]);

/** Opens the store for the shopper to buy there by themselves, through OfferMate's tracked link where there is one. */
export async function visit(app: AppContext, what: { product: Product } | { store: StoreId; search?: string }): Promise<void> {
  const id = "product" in what ? what.product.store : what.store;
  const store = app.catalog.value?.stores.find((s) => s.id === id);
  const link = "product" in what ? await app.api.refer({ productId: what.product.id }) : null;
  const url = link?.url ?? ("search" in what && what.search ? searchUrl(id, what.search) : `https://www.${store?.hosts[0]}/`);
  // a visit the store pays for goes to the shopper's own browser, where they are signed in and the store can tie it to the order
  if (store && canOpenInside() && !link?.tracked && !BROWSER_ONLY.has(id)) return openInside(url, store.name, store.hosts);
  await app.device.openStore(url);
  app.toast(app.device.kind === "simulated" ? `Demo: ${storeName(id)} would open in your browser.` : `${storeName(id)} opened in your browser.`);
}
