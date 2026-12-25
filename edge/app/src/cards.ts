// The customer's cards (ADR-024), through the bank's facade: what they are, activating the one that came by post,
// stopping a lost one. The phone listens for the notices about them (src-tauri/src/push.rs). No card number comes here.
import { invoke, isTauri } from "@tauri-apps/api/core";
import type { BankCall } from "./invest";

export interface BankCard {
  id: string;
  credit: boolean;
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
  /** Of a credit card, when the bank knows it now. */
  line?: { limit: number; left: number; bill?: { amount: number; minimum: number; /** YYYY-MM-DD */ due: string } };
}

export interface CardsApi {
  list(): Promise<BankCard[]>;
  activate(id: string): Promise<void>;
  /** Lost or stolen. Only the bank can open it again. */
  block(id: string): Promise<void>;
  simulated: boolean;
}

interface Wire {
  product: "DEBIT" | "CREDIT"; id: string; last4: string; expiry: string; status: BankCard["status"]; delivery: string; activation_due: boolean; replaced: boolean; push_topic: string;
  credit?: { limit_minor: number; left_minor: number; bill?: { amount_minor: number; minimum_due_minor: number; due_on: string } };
}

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
        id: c.id, credit: c.product === "CREDIT", last4: c.last4, validTo: `${c.expiry.slice(2)}/${c.expiry.slice(0, 2)}`, status: c.status, activationDue: c.activation_due,
        onItsWay: ["ORDERED", "MADE"].includes(c.delivery), replaced: c.replaced,
        ...(c.credit && { line: { limit: c.credit.limit_minor, left: c.credit.left_minor,
          ...(c.credit.bill && { bill: { amount: c.credit.bill.amount_minor, minimum: c.credit.bill.minimum_due_minor, due: c.credit.bill.due_on } }) } }),
      }));
    },
    activate: (id) => tell(id, "activate"),
    block: (id) => tell(id, "block"),
  };
}

const inDays = (n: number) => new Date(Date.now() + n * 86_400_000).toISOString().slice(0, 10);

export function simulatedCards(): CardsApi {
  const cards: BankCard[] = [
    { id: "card-credit", credit: true, last4: "5508", validTo: "06/30", status: "ACTIVE", activationDue: false, onItsWay: false, replaced: false,
      line: { limit: 150_000_00, left: 131_560_00, bill: { amount: 12_440_00, minimum: 622_00, due: inDays(9) } } },
    { id: "card-new", credit: false, last4: "2041", validTo: "12/31", status: "ACTIVE", activationDue: true, onItsWay: false, replaced: false },
    { id: "card-old", credit: false, last4: "7310", validTo: "02/27", status: "ACTIVE", activationDue: false, onItsWay: false, replaced: true },
  ];
  const card = (id: string) => cards.find((c) => c.id === id)!;
  return {
    simulated: true,
    list: async () => cards.map((c) => ({ ...c })),
    activate: async (id) => { card(id).activationDue = false; },
    block: async (id) => { card(id).status = "BLOCKED"; },
  };
}
