// Display names of the stores OfferMate supports (StoreId is a closed set; links and offers come from the service).
import type { StoreId } from "./model";

const NAMES: Record<StoreId, string> = { amazon: "Amazon", flipkart: "Flipkart", myntra: "Myntra", meesho: "Meesho" };

export function storeName(id: string): string {
  return NAMES[id as StoreId] ?? id;
}
