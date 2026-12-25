import { afterEach, describe, expect, it, vi } from "vitest";
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import Desk from "./Desk";

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

let root: Root;
let host: HTMLElement;
let sent: { url: string; body: unknown }[];

async function open(books: () => [number, unknown]) {
  sent = [];
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    if (init?.method === "POST") {
      sent.push({ url, body: JSON.parse(init.body as string) });
      return new Response("{}", { status: 202 });
    }
    const [status, body] = url === "/api/exchange/escrow" ? books() : [200, { orders: [], totals: {} }];
    return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
  }));
  host = document.body.appendChild(document.createElement("div"));
  root = createRoot(host);
  await act(() => root.render(<Desk />));
  await press("Escrow");
}

async function until(check: () => boolean) {
  const end = Date.now() + 2_000;
  while (!check()) {
    if (Date.now() > end) throw new Error(`timed out; page text: ${host.textContent}`);
    await act(() => new Promise((r) => setTimeout(r, 10)));
  }
}
const button = (text: string) => [...host.querySelectorAll("button")].find((b) => b.textContent === text);
const press = (text: string) => act(() => button(text)!.click());

afterEach(() => {
  act(() => root.unmount());
  host.remove();
  vi.unstubAllGlobals();
});

describe("the escrow's money at the payment aggregator", () => {
  it("lists what the books differ on, and sends a refused payout again after a reason and a second look", async () => {
    let mismatches = [
      { id: "hold-1", day: "2026-12-24", reason: "refused by the aggregator", kind: "COLLECTION", party: "partner-9", amountMinor: 100_000, retry: false },
      { id: "rel-1-principal", day: "2026-12-24", reason: "refused by the aggregator", kind: "PAYOUT", party: "partner-7", amountMinor: 90_000, retry: true },
      { id: "x", day: "2026-12-25", reason: "not in our books", kind: null, party: null, amountMinor: null, retry: false },
    ];
    await open(() => [200, { comparedSecondsAgo: 120, pending: 1, mismatches }]);
    await until(() => host.textContent!.includes("Paid to partner-7 · ₹900.00"));
    expect(host.textContent).toContain("Last compared 2 minutes ago; 1 movements on their way.");
    expect(host.querySelectorAll("input")).toHaveLength(1);
    const reason = host.querySelector("input")!;
    await act(() => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value")!.set!.call(reason, "They corrected the account");
      reason.dispatchEvent(new Event("input", { bubbles: true }));
    });
    await press("Send it again");
    expect(sent).toHaveLength(0);
    mismatches = [];
    await press("Yes, it is final");
    await until(() => host.textContent!.includes("The books agree."));
    expect(sent).toEqual([{ url: "/v1/exchange/escrow/retries", body: { id: "rel-1-principal", reason: "They corrected the account" } }]);
    expect(host.textContent).toContain("₹900.00 to partner-7 is on its way again.");
  });

  it("says when no aggregator is connected", async () => {
    await open(() => [404, { error: "none" }]);
    await until(() => host.textContent!.includes("No payment aggregator is connected."));
  });
});
