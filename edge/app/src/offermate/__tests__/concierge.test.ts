import { describe, expect, it } from "vitest";
import { AREAS, areaOf } from "../areas";
import { accountProblem, amountProblem, billed, plans, readBill } from "../bills";
import { booked, noPartner, readWish, startsAt, whenProblem } from "../bookings";
import { planTrip } from "../concierge";
import { istDay } from "../dates";
import { BOOKABLE, HEALTH_GOODS, PAYABLES, QUICK_GOODS } from "../demoBookings";
import { AUCTION_MS, sampleApi, STEP_MS } from "../fake";
import type { Catalog, Order, Payable } from "../model";
import { byDay, earnStatement, ownReport, ownStatement } from "../reports";
import { simulatedDevice } from "../device";

const DAY = 86_400_000;
const at = Date.parse("2026-12-01T04:30:00Z"); // 10:00 in India
const day = (n: number) => istDay(at + n * DAY);

describe("bookings", () => {
  const flight = BOOKABLE.find((p) => p.booking!.sort === "flight" && p.booking!.time! > "18:00")!;
  it("asks for a day that is still to come, people and, for a stay, nights", () => {
    expect(whenProblem(flight.booking!, { date: day(-1), people: 1 }, at)).toBeTruthy();
    expect(whenProblem(flight.booking!, { date: day(1), people: 0 }, at)).toBeTruthy();
    expect(whenProblem(flight.booking!, { date: "2026-13-40", people: 1 }, at)).toBeTruthy();
    expect(whenProblem(flight.booking!, { date: day(1), people: 2 }, at)).toBeNull();
    const stay = BOOKABLE.find((p) => p.booking!.sort === "stay")!;
    expect(whenProblem(stay.booking!, { date: day(1), people: 2 }, at)).toBeTruthy();
    expect(booked(stay, { date: day(1), people: 3, nights: 2 }).listMinor).toBe(stay.listMinor * 4); // two rooms, two nights
    expect(booked(flight, { date: day(1), people: 3 }).listMinor).toBe(flight.listMinor * 3);
  });
  it("is a buying partner's only when its proof can come while the money is held, and never a train", () => {
    const b = (n: number) => ({ ...flight.booking!, date: day(n), people: 1 });
    expect(noPartner(b(2), at)).toBeNull();
    expect(noPartner(b(20), at)).toBeTruthy();
    expect(noPartner({ ...b(0) }, startsAt(flight.booking!, day(0)) - 3_600_000)).toBeTruthy();
    expect(noPartner({ ...b(2), sort: "train" }, at)).toBeTruthy();
  });
  it("reads a wish in plain words", () => {
    expect(readWish("Fly from Mumbai to Goa tomorrow for 2", at)).toMatchObject({ sort: "flight", from: "Mumbai", to: "Goa", date: day(1), people: 2 });
    expect(readWish("noise cancelling headphones", at)).toBeNull();
  });
  it("plans a trip whose cabs come after arriving and well before leaving", async () => {
    const c = await sampleApi().catalog();
    const legs = planTrip(c, [], { from: "Mumbai", to: "Goa", date: day(3), nights: 2, people: 2, by: "flight", dinner: true, cabs: true }, at);
    const b = (id: string) => (legs.find((l) => l.id === id)?.way.product as { booking?: { date: string; time: string } } | undefined)?.booking;
    expect(legs.map((l) => l.id)).toContain("out");
    const out = b("out")!, cab = b("cab-in");
    if (cab) expect(startsAt(cab, cab.date)).toBeGreaterThanOrEqual(startsAt(out, out.date));
  });
});

describe("recharges and bills", () => {
  const open: Payable = { sort: "electricity", account: "consumer number", min: 6, max: 13, open: true };
  it("takes the number printed on the bill and never an identity number", () => {
    expect(accountProblem(open, "AB-123456")).toBeNull();
    expect(accountProblem(open, "123456789012")).toContain("identity number");
    expect(accountProblem(open, "12")).toBeTruthy();
    expect(accountProblem({ ...open, digits: true }, "AB12345")).toBeTruthy();
    expect(amountProblem(open, 999)).toBeTruthy();
    expect(amountProblem(open, undefined)).toBeTruthy();
    expect(amountProblem({ ...open, open: false }, 5_000)).toBeTruthy();
  });
  it("shows only the number's end and compares the sites, cheapest first", async () => {
    const plan = PAYABLES.find((p) => !p.bill!.open)!;
    expect(JSON.stringify(billed(plan, "9876543210"))).not.toContain("987654");
    const c: Catalog = await sampleApi().catalog();
    for (const p of plans(c, [], "mobile")) {
      const pay = p.ways.map((w) => w.payMinor);
      expect(pay).toEqual([...pay].sort((a, b) => a - b));
    }
  });
  it("knows which bill plain words mean", () => {
    expect(readBill("Recharge my mobile")).toBe("mobile");
    expect(readBill("pay the electricity bill")).toBe("electricity");
    expect(readBill("renew my DTH")).toBe("dth");
    expect(readBill("mobile cover for my phone")).toBeNull();
  });
  it("is paid without a price to wait for, and its number stays off the order", async () => {
    let t = at;
    const api = sampleApi({ signedIn: { name: "Asha" }, now: () => t }), dev = simulatedDevice();
    const plan = PAYABLES.find((p) => p.bill!.sort === "mobile" && p.listMinor > 300_000)!;
    const d = await api.draftAllowance({ perOrderMaxMinor: 10_000_00, monthlyMaxMinor: 50_000_00, validDays: 30, holder: { jwk: { kty: "EC", crv: "P-256", x: "x", y: "y" }, iss: "urn:t" } } as never);
    const s = await dev.signMandate(d.mandate);
    await api.registerAllowance(d.mandateId, s.jws, await dev.confirm("register", d.mandateId, s.digest));
    await expect(api.ask({ productId: plan.id, account: "9876543210", maxPayMinor: 100_000 })).rejects.toMatchObject({ status: 422 });
    await expect(api.ask({ productId: plan.id })).rejects.toMatchObject({ status: 422 });
    const run = await api.ask({ productId: plan.id, account: "9876543210" });
    expect(run.state).toBe("CHOOSE");
    expect(JSON.stringify(run)).not.toContain("9876543210");
    await api.choose(run.id, run.routes.find((r) => r.kind === "exchange")!.id);
    t += AUCTION_MS;
    expect((await api.run(run.id)).state).toBe("APPROVE");
    // One day after the biller confirms it, the partner is repaid (ADR-052): not the 10 days of something returnable.
    const home = await api.addAddress({ label: "Home", name: "Asha", phone: "9876543210", line: "1, Lake Road", city: "Kolkata", pincode: "700016" });
    await api.enrolCard();
    const paid = await api.draftApproval(run.id, home.id, (await api.cards())[0].ref);
    let o = await api.approve(run.id, await dev.confirm("approve", paid.mandateId, paid.digest));
    for (let i = 0; i < 9 && o.state !== "PLACED"; i++) { t += STEP_MS; o = await api.order(o.id); }
    o = await api.simulateDelivery(o.id);
    expect(o.yieldReleaseAtMs).toBe(t + DAY);
    t += DAY - 1;
    expect((await api.order(o.id)).state).toBe("DELIVERED");
    t += 1;
    expect((await api.order(o.id)).state).toBe("SETTLED");
  });
});

describe("areas", () => {
  it("puts every product in one, and medicines and groceries together", () => {
    const seen = new Set([...BOOKABLE, ...PAYABLES, ...QUICK_GOODS, ...HEALTH_GOODS].map(areaOf));
    expect([...AREAS.map((a) => a.id)].filter((a) => a !== "shopping").every((a) => seen.has(a))).toBe(true);
    expect(HEALTH_GOODS.map(areaOf).every((a) => a === "quick")).toBe(true);
  });
});

describe("reports", () => {
  const order = (over: Partial<Order>): Order => ({ id: "o1", state: "PLACED", route: "exchange", bank: "HDFC Bank", createdAtMs: at, product: { name: "=HYPERLINK(1)", store: "flipkart", kind: "phone" },
    split: { listMinor: 10_000, discountMinor: 1_000, bMinor: 9_200, partnerNetMinor: 100, feeMinor: 100, investorPaysMinor: 9_000, buyerSavesMinor: 800 }, ...over }) as unknown as Order;
  it("adds up by Indian day and leaves out what fell through", () => {
    expect(byDay([{ atMs: Date.parse("2026-11-30T19:00:00Z"), minor: 5 }], 2, at).map((b) => b.minor)).toEqual([0, 5]); // 00:30 on 1 December there
    const r = ownReport([order({}), order({ id: "o2", state: "FAILED" }), order({ id: "o3", createdAtMs: at - 40 * DAY })], 30, at);
    expect(r.orders.map((o) => o.id)).toEqual(["o1"]);
    expect(r.stores).toEqual([{ store: "flipkart", spentMinor: 9_200, savedMinor: 800, orders: 1 }]);
  });
  it("writes statements a spreadsheet can't be tricked by", () => {
    expect(ownStatement([], [order({})])).toContain("'=HYPERLINK(1)");
    expect(earnStatement([])).toBe("Date,Card,Card budget,What happened,Earned (INR)\r\n");
  });
});
