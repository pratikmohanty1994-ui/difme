import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import App, { stateTone, streamUrl } from "./App";

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const ORDERS = {
  orders: [
    { auctionId: 42, pack: "fr01-buy", closedAtMs: 1_764_000_000_000, state: "SETTLED", ranked: 3, winnerNode: 7, mandateId: 9, aMinor: 90_000, yieldMinor: 1_500, escrow: { state: "RELEASED", heldMinor: 0, releasedMinor: 90_000, refundedMinor: 0 } },
  ],
  totals: { orders: 1, byState: { SETTLED: 1 }, boughtMinor: 90_000, buyersSavedMinor: 5_000, feesMinor: 500, partnerYieldMinor: 1_500, refundedMinor: 0 },
};
const AUCTION = {
  auctionId: 42, pack: "fr01-buy", ranked: 2, closedAtMs: 1_764_000_000_000,
  top: [{ nodeRef: 7, askMinor: 1_500, score: 0.91 }, { nodeRef: 8, askMinor: 1_700, score: 0.8 }],
  award: { winner: { nodeRef: 7, askMinor: 1_500, score: 0.91 }, split: { a: 90_000, b: 95_000, yield: 1_500, fee: 500, buyerSaves: 5_000 }, collateralMinor: 2_000, tier: "STANDARD", mandateId: 9 },
};
const EVIDENCE = { chain: "B-42", sealed: true, artifacts: [{ seq: 0 }], verdict: { hashes: true, links: true, seal: true, witnesses: false, notes: [] } };
const MANDATE = {
  mandateId: 9, partnerRef: "acme-bank", nodeRef: 7, standing: true, status: "PAUSED", budgetTotalMinor: 1_000_000, budgetLeftMinor: 910_000,
  awards: 1, yieldEarnedMinor: 1_500, minYieldPct: 1.2, ageDays: 3, validityDays: 30, tier: "STANDARD", yieldByDay: { "2026-12-04": 1_500 },
};

let calls: { url: string; method: string }[];
let root: Root;
let host: HTMLElement;

function route(url: string): [number, unknown] {
  if (url.startsWith("/api/exchange/orders")) return [200, ORDERS];
  if (url === "/api/exchange/auctions/42") return [200, AUCTION];
  if (url === "/api/exchange/auctions/42/evidence") return [200, EVIDENCE];
  if (url === "/api/exchange/auctions/5") return [200, { auctionId: 5, status: "OPEN" }];
  if (url === "/api/exchange/fr01-buy/mandates/9") return [200, MANDATE];
  return [404, { error: "not found" }];
}

beforeEach(() => {
  calls = [];
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    calls.push({ url, method: init?.method ?? "GET" });
    const [status, body] = route(url);
    return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
  }));
  host = document.createElement("div");
  document.body.appendChild(host);
});

afterEach(() => {
  act(() => root.unmount());
  host.remove();
  vi.unstubAllGlobals();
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

async function mount() {
  root = createRoot(host);
  await act(() => root.render(<App />));
}

describe("Exchange OME remote", () => {
  it("lists auctions with totals and opens an auction's ranked bids and evidence verdict", async () => {
    await mount();
    await until(() => host.textContent!.includes("SETTLED"));
    expect(host.textContent).toContain("₹900.00");
    await click(byText("button", "42"));
    await until(() => host.textContent!.includes("Ranked bids"));
    await until(() => host.textContent!.includes("B-42"));
    expect(host.textContent).toContain("0.9100");
    expect(host.textContent).toContain("witnesses ✗");
  });

  it("follows the award to the mandate's state", async () => {
    await mount();
    await until(() => host.textContent!.includes("SETTLED"));
    await click(byText("button", "42"));
    await until(() => !!byText("button", "9"));
    await click([...host.querySelectorAll("dd button")].find((b) => b.textContent === "9"));
    await until(() => host.textContent!.includes("acme-bank"));
    expect(host.textContent).toContain("PAUSED");
    expect(host.textContent).toContain("2026-12-04");
  });

  it("shows an open auction without its bids, and a missing one as not found", async () => {
    await mount();
    await click(byText("[role=tab]", "Auction detail"));
    const type = async (v: string) => {
      // the form remounts after each submit (keyed by the auction shown), so find the input every time
      const input = host.querySelector("input[aria-label='Auction id']") as HTMLInputElement;
      await act(() => {
        Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value")!.set!.call(input, v);
        input.dispatchEvent(new Event("input", { bubbles: true }));
      });
      await act(() => (host.querySelector("form") as HTMLFormElement).requestSubmit());
    };
    await type("5");
    await until(() => host.textContent!.includes("OPEN"));
    expect(host.textContent).not.toContain("Ranked bids");
    await type("77");
    await until(() => host.textContent!.includes("Not found."));
  });

  it("only ever reads: every request is a GET under /api/exchange and none touches bids", async () => {
    await mount();
    await until(() => host.textContent!.includes("SETTLED"));
    for (const t of ["Buying partners", "Settings in force", "Auctions"]) await click(byText("[role=tab]", t));
    await act(() => new Promise((r) => setTimeout(r, 50)));
    expect(calls.length).toBeGreaterThan(0);
    for (const c of calls) {
      expect(c.method).toBe("GET");
      expect(c.url.startsWith("/api/exchange/")).toBe(true);
      expect(c.url).not.toMatch(/bids/);
    }
  });

  it("colours states", () => {
    expect(stateTone("SETTLED")).toBe("ok");
    expect(stateTone("REVOKED")).toBe("danger");
    expect(stateTone("PAUSED")).toBe("warn");
  });

  it("streams the live blotter over one WebSocket: subscribes, renders pushed batches and counters", async () => {
    const sockets: FakeWs[] = [];
    class FakeWs {
      onopen?: () => void; onmessage?: (m: { data: string }) => void; onclose?: () => void; sent: string[] = [];
      constructor(public url: string) { sockets.push(this); setTimeout(() => this.onopen?.(), 0); }
      send(d: string) { this.sent.push(d); }
      close() {}
    }
    vi.stubGlobal("WebSocket", FakeWs);
    await mount();
    await click(byText("[role=tab]", "Live"));
    await until(() => sockets.length === 1 && sockets[0].sent.length === 1);
    expect(sockets[0].url).toContain("/api/exchange/stream");
    expect(JSON.parse(sockets[0].sent[0])).toEqual({ op: "sub", topics: ["auctions", "stats"] });
    await act(() => {
      sockets[0].onmessage!({ data: JSON.stringify({ type: "auctions", events: [
        { type: "opened", auctionId: 77, pack: "fr01-buy", atMs: 1_764_000_000_000 },
        { type: "closed", auctionId: 77, pack: "fr01-buy", atMs: 1_764_000_000_050, ranked: 3, winnerNode: 7, askMinor: 1_500, aMinor: 90_000, buyerSavesMinor: 5_000 }] }) });
      sockets[0].onmessage!({ data: JSON.stringify({ type: "stats", opened: 10, closed: 9, awarded: 8, dropped: 0, atMs: 1 }) });
    });
    await until(() => host.textContent!.includes("AWARD") && host.textContent!.includes("awarded 8"));
    expect(host.textContent).toContain("₹900.00");
    expect(calls.every((c) => c.method === "GET")).toBe(true);
  });

  it("builds a wss URL on https with the token as a parameter", () => {
    expect(streamUrl({ protocol: "https:", host: "ops.difme.local" }, "t k")).toBe("wss://ops.difme.local/api/exchange/stream?access_token=t%20k");
  });
});
