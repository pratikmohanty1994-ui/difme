import { afterEach, describe, expect, it, vi } from "vitest";
import { webApi } from "../api";
import { ApiError } from "../model";

type Call = { url: string; init: RequestInit };

function stubFetch(answer: (c: Call) => Response | Partial<Response>) {
  const calls: Call[] = [];
  vi.stubGlobal("fetch", vi.fn(async (url: string, init: RequestInit) => {
    calls.push({ url, init });
    return answer({ url, init });
  }));
  return calls;
}
const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });

afterEach(() => vi.unstubAllGlobals());

describe("the web transport", () => {
  it("reads without write headers and writes with the CSRF header and an idempotency key", async () => {
    const calls = stubFetch(() => json(200, { name: "Priya" }));
    const api = webApi();
    await api.me();
    await api.placeOrder("q1", "a1", "upi", "p@ok");
    const [read, write] = calls;
    expect(read.url).toBe("/api/v1/offermate/me");
    expect(read.init).toMatchObject({ method: "GET", credentials: "same-origin", redirect: "manual" });
    expect(read.init.headers).not.toHaveProperty("X-OfferMate");
    expect(read.init.headers).not.toHaveProperty("Idempotency-Key");
    expect(write.url).toBe("/api/v1/offermate/orders");
    const h = write.init.headers as Record<string, string>;
    expect(h["X-OfferMate"]).toBe("1");
    expect(h["Idempotency-Key"]).toMatch(/^[0-9a-f-]{36}$/);
    expect(JSON.parse(write.init.body as string)).toEqual({ quoteId: "q1", addressId: "a1", pay: "upi", upiId: "p@ok" });
  });

  it("escapes ids in paths", async () => {
    const calls = stubFetch(() => json(200, {}));
    await webApi().order("../me?x=1");
    expect(calls[0].url).toBe("/api/v1/offermate/orders/..%2Fme%3Fx%3D1");
  });

  it("treats the edge's login redirect as signed out", async () => {
    stubFetch(() => ({ type: "opaqueredirect", status: 0, text: async () => "" }) as Partial<Response>);
    const api = webApi();
    await expect(api.orders()).rejects.toMatchObject({ status: 401, message: "Please sign in again." });
    expect(await api.auth.session()).toBe(false);
  });

  it("passes the service's own problem text, else a plain sentence", async () => {
    stubFetch(({ url }) => (url.endsWith("/quotes") ? json(422, { error: "This order is below the offer's minimum.", problems: ["min"] }) : new Response("", { status: 503 })));
    const api = webApi();
    await expect(api.quote({ productId: "p", offerId: "o" })).rejects.toMatchObject({ status: 422, message: "This order is below the offer's minimum.", problems: ["min"] });
    const e = await api.orders().catch((x) => x);
    expect(e).toBeInstanceOf(ApiError);
    expect(e.message).toBe("Something went wrong on our side. Please try again.");
  });

  it("says so when the network is down", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => { throw new TypeError("Failed to fetch"); }));
    await expect(webApi().orders()).rejects.toMatchObject({ status: 0 });
  });
});
