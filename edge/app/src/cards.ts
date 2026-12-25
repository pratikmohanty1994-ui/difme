// The customer's debit cards (ADR-024), through the bank's facade: what they are, activating the one that came by post,
// stopping a lost one. The phone listens for the notices about them (src-tauri/src/push.rs). No card number comes here.
import { invoke, isTauri } from "@tauri-apps/api/core";
import type { BankCall } from "./invest";

export interface BankCard {
  id: string;
  last4: string;
  /** MM/YY */
  validTo: string;
  status: "ACTIVE" | "BLOCKED" | "RESTRICTED";
  /** In the post: it pays for nothing until the customer says they have it. */
  activationDue: boolean;
  /** Being made: not in the post yet. */
  onItsWay: boolean;
  /** Works until the card that follows it is used. */
  replaced: boolean;
}

export interface CardsApi {
  /** Newest first. */
  list(): Promise<BankCard[]>;
  activate(id: string): Promise<void>;
  /** Lost or stolen. Only the bank can open it again. */
  block(id: string): Promise<void>;
  simulated: boolean;
}

interface Wire { id: string; last4: string; expiry: string; status: BankCard["status"]; delivery: string; activation_due: boolean; replaced: boolean; push_topic: string }

const PATH = "/bank/v1/cards";
const hearInShell = (topics: string[]) => (isTauri() ? invoke<void>("hear_cards", { topics }) : Promise.resolve());

export function gatewayCards(call: BankCall, hear: (topics: string[]) => Promise<unknown> = hearInShell): CardsApi {
  const tell = async (id: string, what: "activate" | "block") => {
    const r = await call("POST", `${PATH}/${encodeURIComponent(id)}/${what}`);
    if (r.status === 204) return;
    let why = "";
    try { why = String((JSON.parse(r.body) as { message?: string }).message ?? ""); } catch { /* no reason given */ }
    throw new Error(why || `The bank did not answer (HTTP ${r.status}). Try again.`);
  };
  return {
    simulated: false,
    list: async () => {
      const r = await call("GET", PATH);
      if (r.status !== 200) throw new Error("Your cards can't be shown now. Try again.");
      const cards = (JSON.parse(r.body) as { cards: Wire[] }).cards;
      hear(cards.map((c) => c.push_topic)).catch(() => undefined); // the cards are shown whether or not their notices can be
      return cards.map((c) => ({
        id: c.id, last4: c.last4, validTo: `${c.expiry.slice(2)}/${c.expiry.slice(0, 2)}`, status: c.status, activationDue: c.activation_due,
        onItsWay: ["ORDERED", "MADE"].includes(c.delivery), replaced: c.replaced,
      }));
    },
    activate: (id) => tell(id, "activate"),
    block: (id) => tell(id, "block"),
  };
}

export function simulatedCards(): CardsApi {
  const cards: BankCard[] = [
    { id: "card-new", last4: "2041", validTo: "12/31", status: "ACTIVE", activationDue: true, onItsWay: false, replaced: false },
    { id: "card-old", last4: "7310", validTo: "02/27", status: "ACTIVE", activationDue: false, onItsWay: false, replaced: true },
  ];
  const card = (id: string) => cards.find((c) => c.id === id)!;
  return {
    simulated: true,
    list: async () => cards.map((c) => ({ ...c })),
    activate: async (id) => { card(id).activationDue = false; },
    block: async (id) => { card(id).status = "BLOCKED"; },
  };
}
