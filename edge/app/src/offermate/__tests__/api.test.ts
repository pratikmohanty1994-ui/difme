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
    await api.choose("run-1", "rt-2");
    const [read, write] = calls;
    expect(read.url).toBe("/api/v1/offermate/me");
    expect(read.init).toMatchObject({ method: "GET", credentials: "same-origin", redirect: "manual" });
    expect(read.init.headers).not.toHaveProperty("X-OfferMate");
    expect(read.init.headers).not.toHaveProperty("Idempotency-Key");
    expect(write.url).toBe("/api/v1/offermate/runs/run-1/choice");
    const h = write.init.headers as Record<string, string>;
    expect(h["X-OfferMate"]).toBe("1");
    expect(h["Idempotency-Key"]).toMatch(/^[0-9a-f-]{36}$/);
    expect(JSON.parse(write.init.body as string)).toEqual({ routeId: "rt-2" });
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
    stubFetch(({ url }) => (url.endsWith("/runs") ? json(422, { error: "Enter the price the store shows.", problems: ["price"] }) : new Response("", { status: 503 })));
    const api = webApi();
    await expect(api.ask({ link: "https://www.flipkart.com/x", title: "", listMinor: 0 })).rejects.toMatchObject({ status: 422, message: "Enter the price the store shows.", problems: ["price"] });
    const e = await api.orders().catch((x) => x);
    expect(e).toBeInstanceOf(ApiError);
    expect(e.message).toBe("Something went wrong on our side. Please try again.");
  });

  it("sends the approval with the device's proof and the allowance with its signature", async () => {
    const calls = stubFetch(() => json(200, {}));
    const api = webApi();
    const proof = { action: "approve", subject: "run-1", eventJws: "e", deviceEat: "d", simulated: false };
    await api.draftApproval("run-1", "a-1", "card-1");
    await api.approve("run-1", proof);
    await api.registerAllowance("om-1", "jws", { ...proof, action: "register", subject: "om-1" });
    await api.checkRules({ fields: [], rules: [], defaultAction: "APPROVE" }, { amount: 1, yieldPct: 1, merchant: "m", category: "c", city: "x" });
    expect(calls.map((c) => c.url)).toEqual(["/api/v1/offermate/runs/run-1/approval/draft", "/api/v1/offermate/runs/run-1/approval", "/api/v1/offermate/allowance", "/api/v1/offermate/partner/rules/check"]);
    expect(JSON.parse(calls[0].init.body as string)).toEqual({ addressId: "a-1", cardRef: "card-1" });
    expect(JSON.parse(calls[1].init.body as string)).toEqual({ proof });
    expect(JSON.parse(calls[2].init.body as string)).toMatchObject({ mandateId: "om-1", jws: "jws" });
    expect(JSON.parse(calls[3].init.body as string)).toHaveProperty("order.merchant", "m");
  });

  it("says so when the network is down", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => { throw new TypeError("Failed to fetch"); }));
    await expect(webApi().orders()).rejects.toMatchObject({ status: 0 });
  });
});
