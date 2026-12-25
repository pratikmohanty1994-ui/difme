// What a person can tell the app to do, typed or spoken, read on the phone into one of a fixed list of steps (ADR-048).
// None of them approves, pays, signs, shares an ID or changes a limit: those stay with the fingerprint and the passkey.
import type { AppContext, Tab } from "./context";
import { readBill } from "./bills";
import { readWish, type Wish } from "./bookings";
import type { BillSort, Store, StoreId } from "./model";

export type Command =
  | { do: "store"; id: StoreId; name: string }
  | { do: "pay"; sort: BillSort }
  | { do: "book"; wish: Wish }
  | { do: "tab"; tab: Tab; name: string }
  | { do: "minutes"; aisle: "grocery" | "medicine" }
  /** Opens the budget, with the limits as they were said when some were. */
  | { do: "budget"; said?: string }
  | { do: "mandates" }
  | { do: "reports"; book: "own" | "others" }
  | { do: "notices" }
  | { do: "back" }
  | { do: "help" }
  /** Something only the person can do with their finger; said back, never done. */
  | { do: "yours" }
  /** A product or price to look for: the agents take it from here. */
  | { do: "ask"; text: string };

const squash = (s: string) => s.toLowerCase().replace(/[^a-z0-9]+/g, "");
const POLITE = /^(?:(?:hey|hi|hello|ok(?:ay)?|please|now|offer ?mate|superagent|can you|could you|will you|i want(?: you)? to|i would like to|i'd like to|let'?s|i need to)[\s,.!]+)+/i;
const LOOK = /^(?:find|get|show|search(?: for)?|look for|buy|order|bring|i want|i need)(?: me| us)?\s+(?:(?:an?|the|some)\s+)?/i;
/** Asking the app to say yes for them, in whole or as the start of what they say. */
const YOURS = /^(?:(?:yes|go ahead|okay|just|and)[\s,]+)*(?:approve|confirm|authori[sz]e|sign|pay (?:now|it|for it|with)|enter (?:the |my )?(?:otp|pin|code|password)|(?:my |the )?(?:otp|pin|password|passkey)\b|buy it|place (?:the |my )?order|book it|raise my (?:budget|limit)|share my (?:id|aadha+r))\b/i;
const LIMITS = /\b(?:an order|per order|a month|per month|every month|overall|in all)\b/i;

export function readCommand(said: string, stores: Pick<Store, "id" | "name">[], now = Date.now()): Command | null {
  const t = said.trim().replace(/[.!?।]+$/, "").replace(POLITE, "").trim();
  if (t.length < 2) return null;
  if (YOURS.test(t)) return { do: "yours" };
  if (/^(?:go )?back$|^close(?: (?:this|it))?$/i.test(t)) return { do: "back" };
  if (/^(?:help|what can (?:you|i) (?:do|say|ask).*|how does this work)$/i.test(t)) return { do: "help" };

  // a store by its name: "open Blinkit", "order groceries from Zepto"
  const named = /^(?:open|go to|visit|shop (?:at|on|from)|(?:order|get|buy)(?: my| some)? (?:grocer(?:y|ies)|medicines?|food|things) (?:from|on|at))\s+(.+)$/i.exec(t)?.[1];
  const store = named && stores.find((s) => squash(s.name) === squash(named));
  if (store) return { do: "store", id: store.id, name: store.name };

  if (/\b(?:how much|what|show|see|my|report)\b.*\b(?:earn(?:ed|ings?)?|made)\b/i.test(t) && !/\bhow (?:do|can|to)\b/i.test(t)) return { do: "reports", book: "others" };
  if (/\b(?:how much|what|show|see|my|report)\b.*\b(?:spen[dt]|spending|saved?|savings)\b|^(?:my |show (?:me )?(?:my )?)?reports?$/i.test(t)) return { do: "reports", book: "own" };
  if (/^(?:where(?:'s| is| are)|track|show(?: me)?|my|open|see|what about)\b.*\b(?:orders?|deliver(?:y|ies)|parcel|package)$|^orders?$/i.test(t)) return { do: "tab", tab: "orders", name: "Orders" };
  if (/\b(?:notifications?|notices|alerts)$/i.test(t)) return { do: "notices" };

  if (/^(?:pause|resume|stop|end|cancel|show|see|open|manage|my)\b.*\b(?:mandates?|budget|agents?|permissions?)$|^mandates?$/i.test(t)) return { do: "mandates" };
  if (LIMITS.test(t) && /\d|hundred|thousand|lakh/i.test(t)) return { do: "budget", said: t };
  if (/^(?:(?:set|change|make|edit|new|create)\b.*\b)?(?:budget|limits?)$/i.test(t)) return { do: "budget" };

  const tab = TABS.find(([re]) => re.test(t));
  if (tab) return { do: "tab", tab: tab[1], name: tab[2] };
  const bill = readBill(t);
  if (bill) return { do: "pay", sort: bill };
  const wish = readWish(t, now);
  if (wish) return { do: "book", wish };
  if (/^(?:(?:order|get|buy|show|find)(?: me)?(?: my| some)? )?grocer(?:y|ies)$/i.test(t)) return { do: "minutes", aisle: "grocery" };
  if (/^(?:(?:order|get|buy|show|find)(?: me)?(?: my| some)? )?medicines?$|\b(?:pharmacy|chemist)$/i.test(t)) return { do: "minutes", aisle: "medicine" };

  const thing = t.replace(LOOK, "").trim();
  return thing.length >= 2 ? { do: "ask", text: thing[0].toUpperCase() + thing.slice(1) } : null;
}

const GO = "^(?:(?:go to|open|show(?: me)?|take me to)\\s+)?(?:the |my )?";
const TABS: [RegExp, Tab, string][] = [
  [new RegExp(`${GO}(?:home|start|agents?)(?: page| screen)?$`, "i"), "agent", "Agents"],
  [new RegExp(`${GO}(?:stores?|shops?|shopping)(?: page| screen)?$`, "i"), "stores", "Stores"],
  [new RegExp(`${GO}(?:earn|earning)(?: page| screen)?$|^(?:earn|make money) (?:with|from) (?:my|a) cards?$|^become a (?:buying )?partner$`, "i"), "partner", "Earn"],
  [new RegExp(`${GO}(?:account|profile|settings|cards?|cashback|address(?:es)?)(?: page| screen)?$`, "i"), "account", "Account"],
];

/** What the app says it is doing, for the person to see before and after. */
export function saying(c: Command): string {
  switch (c.do) {
    case "store": return `Opening ${c.name}`;
    case "pay": return "Opening recharges and bills";
    case "book": return c.wish.sort === "trip" ? "Planning your trip" : "Looking for bookings";
    case "tab": return `Opening ${c.name}`;
    case "minutes": return c.aisle === "grocery" ? "Opening groceries" : "Opening medicines";
    case "budget": return c.said ? "Reading your limits for you to check" : "Opening your budget";
    case "mandates": return "Opening your mandates. You make the change there";
    case "reports": return c.book === "own" ? "Opening what you spent and saved" : "Opening what you earned";
    case "notices": return "Opening your notifications";
    case "back": return "Going back";
    case "help": return "You can say things like these";
    case "yours": return "That needs your finger. Your voice can't approve, pay or change a limit";
    case "ask": return `Find “${c.text}”`;
  }
}

/** Does it. `minutes` belongs to the start page, `back` to the shell; asking is the caller's, who shows the words first. */
export function follow(c: Command, app: AppContext, more: { minutes(aisle: "grocery" | "medicine"): void; back(): void }): void {
  switch (c.do) {
    case "store": return app.openStore(c.id);
    case "pay": return app.openPay(c.sort);
    case "book": return app.openBooking(c.wish);
    case "tab": return app.go(c.tab);
    case "minutes": return more.minutes(c.aisle);
    case "budget": return app.openAllowance(true, undefined, c.said);
    case "mandates": return app.openAllowance(); // the mandates, or the sheet to give the first one
    case "reports": return app.openReports(c.book);
    case "notices": return app.openNotices();
    case "back": return more.back();
    case "ask": return app.ask({ text: c.text });
    case "help": case "yours": return;
  }
}
