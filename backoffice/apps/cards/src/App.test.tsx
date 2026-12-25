import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { session } from "@difme/auth";
import App from "./App";
import { parseCardId } from "./api";

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const CARD = {
  id: "card-7", maskedPan: "437551******0001", expiry: "3112", product: "CREDIT", account: 12, limitMinor: 5_000_000, status: "ACTIVE",
  holder: "A Holder", createdAt: "2026-12-01T00:00:00Z", lastAtc: 66, pendingScripts: ["PIN_CHANGE"], sentScripts: { "00000003": "PUT_DATA:9F14:05" },
  scriptLog: [{ id: "00000001", command: "APPLICATION_BLOCK", result: "PERFORMED", at: "2026-12-04T10:00:00Z" }],
  agentControls: { off: false, attendedOnly: true, perTxnMinor: 50_000 },
};

let calls: { url: string; method: string; body?: string }[];
let card: typeof CARD;
let root: Root | undefined;
let host: HTMLElement;

beforeEach(() => {
  calls = [];
  card = structuredClone(CARD);
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    const method = init?.method ?? "GET";
    calls.push({ url, method, body: init?.body as string | undefined });
    const ok = (b: unknown) => new Response(JSON.stringify(b), { status: 200, headers: { "Content-Type": "application/json" } });
    if (url === "/v1/cards/undelivered") return ok({ cards: [{ id: "card-7", maskedPan: CARD.maskedPan, holder: CARD.holder,
      delivery: { order: "ord-1", state: "RETURNED", reason: "addressee unknown", at: "2026-12-24T10:00:00Z" } }] });
    if (url === "/v1/cards/card-7" && method === "GET") return ok(card);
    if (url === "/v1/cards/card-7/open-to-buy") return ok({ openToBuyMinor: 4_200_000 });
    if (url === "/v1/cards/card-7/status") { card.status = JSON.parse(init!.body as string).status; return ok(card); }
    if (url === "/v1/cards/card-7/scripts") { card.pendingScripts.push(JSON.parse(init!.body as string).command); return ok(card); }
    if (url === "/v1/cards/card-7/agent-controls") { card.agentControls = JSON.parse(init!.body as string); return ok(card); }
    if (url === "/v1/cards/card-7/reissue") {
      Object.assign(card, { status: "BLOCKED", replacedBy: "card-8" });
      return ok({ card: { ...CARD, id: "card-8", maskedPan: "437551******0002", replaces: "card-7" }, samePan: false, pinRequired: true });
    }
    if (url === "/v1/cards/card-7/activate") { delete (card as { activationDue?: string }).activationDue; return ok(card); }
    if (url === "/v1/cards/card-7/controls") return ok({ ...card, controls: JSON.parse(init!.body as string) });
    return new Response(JSON.stringify({ error: "not found" }), { status: 404 });
  }));
  host = document.createElement("div");
  document.body.appendChild(host);
});

afterEach(() => {
  if (root) act(() => root!.unmount());
  root = undefined;
  host.remove();
  vi.unstubAllGlobals();
  session.setState({ groups: [] });
});

async function until(check: () => boolean, ms = 2_000) {
  const end = Date.now() + ms;
  while (!check()) {
    if (Date.now() > end) throw new Error(`timed out; page text: ${host.textContent}`);
    await act(() => new Promise((r) => setTimeout(r, 10)));
  }
}
const click = (el: Element | null | undefined) => act(() => (el as HTMLElement).click());
const byText = (sel: string, text: string) => [...host.querySelectorAll(sel)].find((e) => e.textContent?.includes(text));
async function set(sel: string, v: string) {
  const el = host.querySelector(sel) as HTMLInputElement | HTMLSelectElement;
  await act(() => {
    Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), "value")!.set!.call(el, v);
    el.dispatchEvent(new Event(el.tagName === "SELECT" ? "change" : "input", { bubbles: true }));
  });
}
async function open(id: string) {
  root = createRoot(host);
  await act(() => root!.render(<App />));
  await set("input[aria-label='Card id']", id);
  await act(() => (host.querySelector("form") as HTMLFormElement).requestSubmit());
}

describe("Card operations remote", () => {
  it("refuses PAN-like ids so PANs never reach a URL", () => {
    expect(parseCardId("4375510000000001")).toBeNull();
    expect(parseCardId("card/../x")).toBeNull();
    expect(parseCardId(" card-7 ")).toBe("card-7");
  });

  it("shows the card with its masked PAN, open-to-buy and script results, read-only without the ops groups", async () => {
    await open("card-7");
    await until(() => host.textContent!.includes("437551******0001") && host.textContent!.includes("₹42,000.00"));
    expect(host.textContent).toContain("APPLICATION_BLOCK");
    expect(host.textContent).toContain("PERFORMED");
    expect(host.textContent).toContain("Pending: PIN_CHANGE");
    expect(byText("button", "Block")).toBeUndefined();
    expect(calls.every((c) => c.method === "GET")).toBe(true);
  });

  it("blocks the card, queues a PUT DATA script and saves agent controls for card-ops", async () => {
    session.setState({ groups: ["card-ops"] });
    await open("card-7");
    await until(() => !!byText("button", "Block"));
    await click(byText("button", "Block"));
    await until(() => !!byText("button", "Unblock"));
    expect(calls.find((c) => c.url.endsWith("/status"))).toMatchObject({ method: "PUT", body: JSON.stringify({ status: "BLOCKED" }) });

    await set("select[aria-label='Script']", "PUT_DATA");
    await set("input[aria-label='Value (hex)']", "05");
    await click(byText("button", "Queue"));
    await until(() => calls.some((c) => c.url.endsWith("/scripts")));
    expect(JSON.parse(calls.find((c) => c.url.endsWith("/scripts"))!.body!)).toEqual({ command: "PUT_DATA", tag: "9F14", value: "05" });

    await set("input[aria-label='Daily cap']", "250.50");
    await click(byText("button", "Save controls"));
    await until(() => calls.some((c) => c.url.endsWith("/agent-controls")));
    expect(JSON.parse(calls.find((c) => c.url.endsWith("/agent-controls"))!.body!)).toMatchObject({ attendedOnly: true, perTxnMinor: 50_000, dailyMinor: 25_050 });
  });

  it("saves limits, switches a channel off and refuses a malformed category", async () => {
    session.setState({ groups: ["card-ops"] });
    await open("card-7");
    await until(() => !!byText("button", "Save card controls"));
    await set("input[aria-label='Card daily limit']", "1000");
    await set("input[aria-label='Contactless limit']", "50.5");
    await click(host.querySelector("input[aria-label='Online on']"));
    await set("input[aria-label='Blocked categories']", "799");
    expect((byText("button", "Save card controls") as HTMLButtonElement).disabled).toBe(true);
    await set("input[aria-label='Blocked categories']", "7995, 5812-5814");
    await click(byText("button", "Save card controls"));
    await until(() => calls.some((c) => c.url.endsWith("/card-7/controls")));
    expect(JSON.parse(calls.find((c) => c.url.endsWith("/card-7/controls"))!.body!)).toEqual({
      dailyMinor: 100_000, channels: { contactless: { perTxnMinor: 5_050 }, online: { off: true } }, blockedMccs: ["7995", "5812-5814"] });
    await until(() => host.querySelector<HTMLInputElement>("input[aria-label='Online on']")!.checked === false);
  });

  it("lists the cards that came back, and opens one", async () => {
    Object.assign(card, { delivery: { order: "ord-1", state: "POSTED", at: "2026-12-24T10:00:00Z" } });
    root = createRoot(host);
    await act(() => root!.render(<App />));
    await until(() => host.textContent!.includes("Came back undelivered, 24 Dec 2026: addressee unknown"));
    await click(byText("button", "card-7"));
    await until(() => host.textContent!.includes("Posted, 24 Dec 2026"));
    expect(host.textContent).not.toContain("Cards not delivered");
  });

  it("activates a posted card for a caller, after a second click", async () => {
    session.setState({ groups: ["card-ops"] });
    Object.assign(card, { activationDue: "2026-12-24T10:00:00Z" });
    await open("card-7");
    await until(() => !!byText("button", "Activate"));
    await click(byText("button", "Activate"));
    expect(calls.some((c) => c.url.endsWith("/activate"))).toBe(false);
    await click(byText("button", "I checked who is calling: activate"));
    await until(() => !host.textContent!.includes("Pays for nothing"));
    expect(calls.filter((c) => c.url === "/v1/cards/card-7/activate")).toHaveLength(1);
  });

  it("replaces a lost card only after a second click, and leads to the new one", async () => {
    session.setState({ groups: ["card-ops"] });
    await open("card-7");
    await until(() => !!byText("button", "Replace"));
    await set("select[aria-label='Reason']", "LOST_STOLEN");
    await click(byText("button", "Replace"));
    expect(calls.some((c) => c.url.endsWith("/reissue"))).toBe(false);
    await click(byText("button", "Yes, replace"));
    await until(() => host.textContent!.includes("Replaced by") && host.textContent!.includes("sets its PIN in the app"));
    expect(JSON.parse(calls.find((c) => c.url.endsWith("/reissue"))!.body!)).toEqual({ reason: "LOST_STOLEN" });
    await click(byText("button", "card-8"));
    await until(() => calls.some((c) => c.url === "/v1/cards/card-8"));
  });

  it("offers no replacement to a reader", async () => {
    await open("card-7");
    await until(() => host.textContent!.includes("437551******0001"));
    expect(byText("button", "Replace")).toBeUndefined();
  });

  it("shows an unknown card as not found", async () => {
    await open("card-404");
    await until(() => host.textContent!.includes("Not found."));
  });
});
