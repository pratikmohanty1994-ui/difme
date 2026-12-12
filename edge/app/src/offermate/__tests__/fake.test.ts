import { describe, expect, it } from "vitest";
import { STEP_MS, sampleApi } from "../fake";
import { ApiError } from "../model";

function clock(start = 1_800_000_000_000) {
  let t = start;
  return { now: () => t, tick: (ms: number) => (t += ms) };
}
const HOME = { label: "Home" as const, name: "Priya S", line: "12 Park Street", city: "Kolkata", pincode: "700016", phone: "9876543210" };

describe("the sample service", () => {
  it("needs a session for everything personal", async () => {
    const api = sampleApi();
    await expect(api.me()).rejects.toMatchObject({ status: 401 });
    await expect(api.auth.signIn("12345", "123456")).rejects.toBeInstanceOf(ApiError);
    await expect(api.auth.signIn("9876543210", "12")).rejects.toBeInstanceOf(ApiError);
    await api.auth.signIn("9876543210", "123456");
    expect((await api.me()).phoneMasked).toBe("+91 98•••••210");
  });

  it("takes a shopper from quote to escrow to delivery to release", async () => {
    const c = clock();
    const api = sampleApi({ now: c.now, signedIn: { name: "Priya S" } });
    const q = await api.quote({ productId: "p1", offerId: "o1" });
    expect(q.payMinor).toBe(66_999_00);
    const a = await api.addAddress(HOME);
    expect(a.isDefault).toBe(true);
    await expect(api.placeOrder(q.id, a.id, "upi", "not-upi")).rejects.toMatchObject({ status: 422 });
    let o = await api.placeOrder(q.id, a.id, "upi", "priya@okbank");
    expect(o.state).toBe("AWAITING_PAYMENT");
    await expect(api.placeOrder(q.id, a.id, "upi", "priya@okbank")).rejects.toMatchObject({ status: 404 }); // a quote is used once
    o = await api.approvePayment(o.id);
    expect(o.state).toBe("IN_ESCROW");
    await expect(api.confirmDelivery(o.id)).rejects.toMatchObject({ status: 409 });
    c.tick(3 * STEP_MS);
    o = await api.order(o.id);
    expect(o.state).toBe("DELIVERED");
    expect(o.fulfilment).toBe("agent");
    expect(o.events.map((e) => e.state)).toEqual(["AWAITING_PAYMENT", "IN_ESCROW", "PLACED", "SHIPPED", "DELIVERED"]);
    o = await api.confirmDelivery(o.id);
    expect(o.state).toBe("COMPLETED");
    expect((await api.notices()).length).toBeGreaterThan(0);
  });

  it("refunds from escrow only before the order is placed, and disputes after", async () => {
    const c = clock();
    const api = sampleApi({ now: c.now, signedIn: { name: "Priya S" } });
    const a = await api.addAddress(HOME);
    const place = async () => api.approvePayment((await api.placeOrder((await api.quote({ productId: "p4", offerId: "o5" })).id, a.id, "card")).id);
    const first = await place();
    expect((await api.cancel(first.id))).toMatchObject({ state: "REFUNDED", refundMinor: first.quote.payMinor });
    const second = await place();
    c.tick(STEP_MS);
    await expect(api.cancel(second.id)).rejects.toMatchObject({ status: 409 });
    await expect(api.reportProblem(second.id, "Not delivered", "short")).rejects.toMatchObject({ status: 422 });
    expect((await api.reportProblem(second.id, "Not delivered", "It never arrived at my door.")).state).toBe("DISPUTED");
  });

  it("refuses an expired price", async () => {
    const c = clock();
    const api = sampleApi({ now: c.now, signedIn: { name: "Priya S" } });
    const a = await api.addAddress(HOME);
    const q = await api.quote({ productId: "p1", offerId: "o1" });
    c.tick(16 * 60_000);
    await expect(api.placeOrder(q.id, a.id, "card")).rejects.toMatchObject({ status: 409 });
  });

  it("shows a manual request's address only after a claim and checks the proof", async () => {
    const c = clock();
    const api = sampleApi({ now: c.now, signedIn: { name: "Ravi K" } });
    expect(await api.requests()).toEqual([]);
    await api.addCard({ bank: "HDFC Bank", network: "Visa", last4: "4021", monthlyLimitMinor: 50_000_00 });
    const reqs = await api.requests();
    expect(reqs.map((r) => r.bank)).toEqual(["HDFC Bank", "HDFC Bank"]); // only the banks of cards on file
    expect(JSON.stringify(reqs)).not.toMatch(/Banjara|500034|Sana/); // city only
    const claim = await api.claim("r3");
    expect(claim.deliverTo.pincode).toBe("500034");
    await expect(api.claim("r4")).rejects.toMatchObject({ status: 409 }); // one at a time
    await expect(api.claim("r1")).rejects.toMatchObject({ status: 403 }); // no SBI card on file

    const bad = await api.submitProof(claim.id, { storeOrderId: "x", amountMinor: 50_000_00, cardLast4: "9999", pincode: "110001" });
    expect(bad.ok).toBe(false);
    expect(bad.problems).toHaveLength(4);
    const good = await api.submitProof(claim.id, { storeOrderId: "OD4300012345", amountMinor: 46_990_00, cardLast4: "4021", pincode: "500034" });
    expect(good).toMatchObject({ ok: true, claim: { state: "SUBMITTED" } });
    expect((await api.earn()).onTheWayMinor).toBe(1_410_00);
  });

  it("gives an expired claim back to the queue", async () => {
    const c = clock();
    const api = sampleApi({ now: c.now, signedIn: { name: "Ravi K" } });
    await api.addCard({ bank: "HDFC Bank", network: "Visa", last4: "4021", monthlyLimitMinor: 50_000_00 });
    const claim = await api.claim("r4");
    c.tick(21 * 60_000);
    expect((await api.claims())[0].state).toBe("EXPIRED");
    expect((await api.requests()).some((r) => r.id === "r4")).toBe(true);
    await expect(api.submitProof(claim.id, { storeOrderId: "OD1234567", amountMinor: 1, cardLast4: "4021", pincode: "600020" })).rejects.toMatchObject({ status: 409 });
  });

  it("checks payout details", async () => {
    const api = sampleApi({ signedIn: { name: "Ravi K" } });
    await expect(api.setPayout("ravi")).rejects.toMatchObject({ status: 422 });
    expect((await api.setPayout("Ravi.K@okbank")).upiId).toBe("ravi.k@okbank");
    await expect(api.setPan("ABCDE1234F")).rejects.toMatchObject({ status: 422 }); // 4th letter must be P
    expect((await api.setPan("abcpe1234f")).panMasked).toBe("AB••••••4F");
  });
});
