// The four agents as the shopper knows them, and which of them did a step (the service names are the platform's).
import type { Component } from "vue";
import { CreditCard, Gavel, ShieldCheck, Sparkles } from "@lucide/vue";
import type { Run } from "./model";

export type AgentId = "shop" | "match" | "partner" | "verify";

export const AGENTS: { id: AgentId; name: string; short: string; does: string; icon: Component }[] = [
  { id: "shop", name: "ShopBot AI", short: "ShopBot", does: "Finds the product, the coupon and the best card offer.", icon: Sparkles },
  { id: "match", name: "Order matching engine", short: "Matching", does: "Finds the buying partner with the best deal for you.", icon: Gavel },
  { id: "partner", name: "Buying Partner AI", short: "Partner", does: "Buys it with the partner's own card and ships it to you.", icon: CreditCard },
  { id: "verify", name: "Verification engine", short: "Checks", does: "Checks your budget, the price and the delivery.", icon: ShieldCheck },
];

const BY_SERVICE: Record<string, AgentId> = { exchange: "match", escrow: "verify", mandates: "verify", "vc-mandate-svc": "verify" };

export function agentOf(service: string): (typeof AGENTS)[number] {
  const id = BY_SERVICE[service.toLowerCase()] ?? "shop";
  return AGENTS.find((a) => a.id === id)!;
}

/** What each agent is doing now, in a word or two; `on` while it works, `done` when it has. */
export function progressOf(run: Run): Record<AgentId, { text: string; tone: "" | "on" | "done" }> {
  const wait = { text: "Next", tone: "" as const }, off = { text: "Not needed", tone: "" as const }, done = { text: "Done", tone: "done" as const };
  const on = (text: string) => ({ text, tone: "on" as const });
  const own = run.routes.find((r) => r.id === run.chosen)?.kind === "own-card";
  switch (run.state) {
    case "THINKING": return { shop: on("Looking"), match: wait, partner: wait, verify: wait };
    case "WAITING": return { shop: on("Watching"), match: wait, partner: wait, verify: wait };
    case "CHOOSE": return { shop: on("Your pick"), match: wait, partner: wait, verify: wait };
    case "AUCTION": return { shop: done, match: on("Bidding"), partner: wait, verify: wait };
    case "APPROVE": return { shop: done, match: own ? off : done, partner: own ? off : wait, verify: on("Asks you") };
    case "DONE": return { shop: done, match: own ? off : done, partner: own ? off : on("Buying"), verify: done };
    case "NEEDS_ALLOWANCE": return { shop: done, match: wait, partner: wait, verify: on("Budget") };
    default: return { shop: done, match: off, partner: off, verify: off };
  }
}
