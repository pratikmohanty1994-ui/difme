// The sample service keeps the contract's rules: nothing is bought without an allowance and the shopper's own signed
// approval, the address goes nowhere before it, the deal follows the pack's identity, and partners bid only inside
// their mandates and rules.
import { describe, expect, it } from "vitest";
import { AUCTION_MS, AWARD_MS, PARTNER_NOTICE, STEP_MS, sampleApi as sample } from "../fake";
import { checked } from "./contract";
import { simulatedDevice } from "../device";
import { ApiError, type CustomTable, type Run } from "../model";
import type { OfferMateApi } from "../api";
import { due, savesOn } from "../money";

/** The sample service, with every request and answer held to the contract. */
const sampleApi: typeof sample = (o) => checked(sample(o));

function clock(start = 1_800_000_000_000) {
  let t = start;
  return { now: () => t, tick: (ms: number) => (t += ms) };
}
const HOME = { label: "Home" as const, name: "Priya S", line: "12 Park Street", city: "Kolkata", pincode: "700016", phone: "9876543210" };
const device = simulatedDevice();
const HOLDER = { jwk: { kty: "EC", crv: "P-256", x: "x", y: "y" }, iss: "urn:ietf:params:oauth:jwk-thumbprint:sha-256:t" };
const terms = (perOrderMaxMinor: number, monthlyMaxMinor: number, validDays = 30) => ({ perOrderMaxMinor, monthlyMaxMinor, validDays, holder: HOLDER });

/** The two-step approval: the agent prepares the purchase, the phone confirms its digest, the service places it. */
async function buy(api: OfferMateApi, runId: string, addressId: string, cardRef: string) {
  const d = await api.draftApproval(runId, addressId, cardRef);
  return api.approve(runId, await device.confirm("approve", d.mandateId, d.digest));
}

async function allow(api: OfferMateApi, perOrderMinor = 70_000_00, monthlyMinor = 2_00_000_00) {
  const d = await api.draftAllowance(terms(perOrderMinor, monthlyMinor));
  const s = await device.signMandate(d.mandate);
  return api.registerAllowance(d.mandateId, s.jws, await device.confirm("register", d.mandateId, s.digest));
}

/** Ask for the 256 GB phone (Flipkart, ₹69,999), take the exchange route and let the auction close. */
async function dealFor(api: OfferMateApi, c: ReturnType<typeof clock>): Promise<Run> {
  const r = await api.ask({ productId: "p1" });
  expect(r.state).toBe("CHOOSE");
  expect((await api.choose(r.id, r.routes.find((x) => x.kind === "exchange")!.id)).state).toBe("AUCTION");
  c.tick(AUCTION_MS);
  return api.run(r.id);
}

describe("the sample service", () => {
  it("needs a session for everything personal", async () => {
    const api = sampleApi();
    await expect(api.me()).rejects.toMatchObject({ status: 401 });
    await expect(api.auth.signIn("12345", "123456")).rejects.toBeInstanceOf(ApiError);
    await expect(api.auth.signIn("9876543210", "12")).rejects.toBeInstanceOf(ApiError);
    await api.auth.signIn("9876543210", "123456");
    expect((await api.me()).phoneMasked).toBe("+91 98•••••210");
  });

  it("asks for an allowance first, signed and confirmed on the device", async () => {
    const api = sampleApi({ signedIn: { name: "Priya" } });
    const r = await api.ask({ productId: "p1" });
    expect(r.state).toBe("NEEDS_ALLOWANCE");
    expect(r.steps[0]).toMatchObject({ service: "Front door", ok: false });
    const d = await api.draftAllowance(terms(70_000_00, 2_00_000_00));
    expect(d.mandate).toMatchObject({ kind: "open", agent_may_buy: false });
    const wrong = await device.confirm("approve", d.mandateId);
    await expect(api.registerAllowance(d.mandateId, "jws", wrong)).rejects.toMatchObject({ status: 403 });
    await expect(api.draftAllowance(terms(10_000_00, 5_000_00))).rejects.toMatchObject({ status: 422 });
    const a = await api.registerAllowance(d.mandateId, "jws", await device.confirm("register", d.mandateId));
    expect(a).toMatchObject({ status: "ACTIVE", perOrderMaxMinor: 70_000_00, spentMinor: 0 });
    await expect(api.draftAllowance(terms(10_000_00, 20_000_00))).rejects.toMatchObject({ status: 409 }); // one at a time
  });

  it("understands what it can buy, and says what isn't served yet", async () => {
    const api = sampleApi({ signedIn: { name: "Priya" } });
    await allow(api);
    expect(await api.ask({ text: "I need a personal loan" })).toMatchObject({ state: "UNSUPPORTED" });
    expect((await api.ask({ text: "noise cancelling headphones" })).product?.name).toBe("Noise-cancelling headphones");
    expect(await api.ask({ text: "xyzzy plugh" })).toMatchObject({ state: "NO_DEAL" });
    const linked = await api.ask({ link: "https://www.amazon.in/Some-Laptop-14/dp/B0X", title: "", listMinor: 60_000_00 });
    expect(linked.product).toMatchObject({ store: "amazon", name: "Some Laptop 14", listMinor: 60_000_00 });
    await expect(api.ask({ link: "https://amazon.in.evil.example/x", title: "", listMinor: 100_00 })).rejects.toMatchObject({ status: 422 });
  });

  it("stops at the allowance when the order costs more than one order may", async () => {
    const api = sampleApi({ signedIn: { name: "Priya" } });
    await allow(api, 5_000_00, 50_000_00);
    const r = await api.ask({ productId: "p1" });
    expect(r.state).toBe("NEEDS_ALLOWANCE");
    expect(r.note).toContain("₹5,000");
  });

  it("waits for the shopper's price, then buys by itself; a stopped wait buys nothing", async () => {
    const c = clock();
    const api = sampleApi({ now: c.now, signedIn: { name: "Priya" } });
    const home = await api.addAddress(HOME);
    await api.enrolCard();
    const card = (await api.cards())[0];
    const d = await api.draftAllowance({ ...terms(70_000_00, 2_00_000_00), budget: { addressId: home.id, cardRef: card.ref, minSaveMinor: 100_00 } });
    await api.registerAllowance(d.mandateId, "jws", await device.confirm("register", d.mandateId));
    c.tick(3_000);
    await api.allowance();

    const list = (await api.catalog()).products.find((p) => p.id === "p1")!.listMinor;
    const wanted = { productId: "p1", maxPayMinor: Math.round(list * 0.8) };
    const r = await api.ask(wanted), other = await api.ask(wanted);
    expect(r).toMatchObject({ state: "WAITING", routes: [], watch: { maxPayMinor: wanted.maxPayMinor } });
    expect((await api.stop(other.id)).state).toBe("NO_DEAL");
    await expect(api.stop(other.id)).rejects.toMatchObject({ status: 409 });
    expect((await api.run(r.id)).state).toBe("WAITING");
    c.tick(6_000);
    expect((await api.run(r.id)).product!.listMinor).toBeLessThan(list);
    c.tick(AUCTION_MS);
    const done = await api.run(r.id);
    expect(done.state).toBe("DONE");
    expect((await api.order(done.orderId!)).split.bMinor).toBeLessThanOrEqual(wanted.maxPayMinor);
    expect(await api.orders()).toHaveLength(1);
    await expect(api.ask({ productId: "p1", maxPayMinor: 1 })).rejects.toMatchObject({ status: 422 });
  });

  it("buys by itself inside a budget, and stops at its edge", async () => {
    const c = clock();
    const api = sampleApi({ now: c.now, signedIn: { name: "Priya S" } });
    const home = await api.addAddress(HOME);
    await api.enrolCard();
    const [card] = await api.cards();
    const budget = { addressId: home.id, cardRef: card.ref, minSaveMinor: 100_00 };
    await expect(api.draftAllowance({ ...terms(30_000_00, 40_000_00), budget: { ...budget, cardRef: "x" } })).rejects.toMatchObject({ status: 422 });
    const d = await api.draftAllowance({ ...terms(30_000_00, 40_000_00), budget });
    expect(d.mandate).toMatchObject({ agent_may_buy: true });
    const a = await api.registerAllowance(d.mandateId, "jws", await device.confirm("register", d.mandateId));
    expect(a.budget?.cardStatus).toBe("WAITING");
    expect((await api.ask({ productId: "p4" })).state).toBe("CHOOSE"); // the card hasn't approved it yet
    expect((await api.allowance())!.budget?.cardStatus).toBe("ACTIVE");

    const r = await api.ask({ productId: "p4" });
    expect(r.state).toBe("AUCTION");
    c.tick(AUCTION_MS);
    const done = await api.run(r.id);
    expect(done.state).toBe("DONE");
    expect((await api.orders())[0]).toMatchObject({ id: done.orderId, state: "HELD", deliverTo: { city: "Kolkata" } });
    // a second one would pass the monthly limit: it waits for the shopper instead
    const again = await api.ask({ productId: "p4" });
    c.tick(AUCTION_MS);
    expect((await api.run(again.id)).state).toBe("APPROVE");
    expect((await api.run(again.id)).steps.at(-1)).toMatchObject({ title: "Your agent needs you", ok: false });
    expect((await api.orders()).length).toBe(1);
  });

  it("counts the store's delivery charge in what the shopper pays, holds and approves", async () => {
    const c = clock();
    const api = sampleApi({ now: c.now, signedIn: { name: "Priya S" } });
    await allow(api, 80_000_00);
    const home = await api.addAddress(HOME);
    await api.enrolCard();
    const card = (await api.cards())[0];
    const link = { link: "https://www.flipkart.com/phone-256gb/p/itm1", title: "Phone", listMinor: 69_999_00 };
    const free = await api.ask(link), r = await api.ask({ ...link, deliveryMinor: 99_00 });
    expect(r.product).toMatchObject({ listMinor: free.product!.listMinor, deliveryMinor: 99_00 });
    expect(r.routes.map((x) => x.payAtMostMinor)).toEqual(free.routes.map((x) => x.payAtMostMinor + 99_00));
    expect(r.routes.map((x) => x.discountMinor)).toEqual(free.routes.map((x) => x.discountMinor)); // delivery earns no discount
    await api.choose(r.id, r.routes.find((x) => x.kind === "exchange")!.id);
    c.tick(AUCTION_MS);
    const split = (await api.run(r.id)).deal!.award!.split;
    expect(split.listMinor).toBe(due(r.product!));
    expect(split.bMinor).toBeLessThanOrEqual(r.routes.find((x) => x.kind === "exchange")!.payAtMostMinor);
    expect((await api.draftApproval(r.id, home.id, card.ref)).amountMinor).toBe(split.bMinor);
    let o = await buy(api, r.id, home.id, card.ref);
    c.tick(2 * STEP_MS); // the card's passkey, then the hold
    o = await api.order(o.id);
    expect(o.hold!.heldMinor).toBe(split.bMinor);
    expect(savesOn(o.split, o.product)).toBe(split.buyerSavesMinor + (o.product.coupon?.offMinor ?? 0));
  });

  it("runs the exchange route: auction, signed approval, hold, partner buys, delivery, partial return", async () => {
    const c = clock();
    const api = sampleApi({ now: c.now, signedIn: { name: "Priya S" } });
    await allow(api);
    const first = await api.ask({ productId: "p1" });
    const route = first.routes.find((x) => x.id === first.recommended)!;
    expect(route).toMatchObject({ kind: "exchange", offer: { bank: "HDFC Bank" }, payAtMostMinor: 67_499_00 });
    expect((await api.choose(first.id, route.id)).state).toBe("AUCTION");
    expect((await api.run(first.id)).state).toBe("AUCTION"); // the window has not closed yet
    c.tick(AUCTION_MS);
    const r = await api.run(first.id);
    expect(r.state).toBe("APPROVE");
    const { bids, award } = r.deal!;
    expect(bids.map((b) => b.score)).toEqual([...bids.map((b) => b.score)].sort((x, y) => y - x));
    const s = award!.split;
    expect(s.aMinor + s.yieldMinor + s.feeMinor).toBe(s.bMinor);
    expect(s.yieldMinor).toBeLessThanOrEqual(route.kind === "exchange" ? route.maxYieldMinor : 0);
    expect(award!.collateralMinor).toBe(Math.ceil(s.aMinor * 0.05 / 100) * 100); // 5% of A, in whole rupees

    await expect(api.draftApproval(r.id, "a-x", "c-x")).rejects.toMatchObject({ status: 422 });
    const a = await api.addAddress(HOME);
    await api.enrolCard();
    const [card] = await api.cards();
    const proof = await device.confirm("approve", (await api.allowance())!.mandateId);
    await expect(api.approve(r.id, proof)).rejects.toMatchObject({ status: 409 }); // nothing prepared yet
    const d = await api.draftApproval(r.id, a.id, card.ref);
    expect(d.amountMinor).toBe(s.bMinor);
    await expect(api.approve(r.id, { ...proof, subject: "other" })).rejects.toMatchObject({ status: 403 });
    let o = await api.approve(r.id, await device.confirm("approve", d.mandateId, d.digest));
    expect(o).toMatchObject({ state: "HELD", route: "exchange" });
    expect(o.hold).toBeUndefined(); // nothing is held before the card approves
    expect(o.deliverTo).toEqual({ name: "Priya S", city: "Kolkata", pincode: "700016" });
    expect((await api.allowance())!.spentMinor).toBe(s.bMinor);
    expect((await api.run(r.id))).toMatchObject({ state: "DONE", orderId: o.id });

    c.tick(STEP_MS);
    expect((await api.order(o.id)).state).toBe("CARD_APPROVAL");
    c.tick(STEP_MS);
    expect(await api.order(o.id)).toMatchObject({ state: "BUYING", hold: { heldMinor: s.bMinor, state: "AUTHORISED" } });
    c.tick(STEP_MS);
    o = await api.order(o.id);
    expect(o).toMatchObject({ state: "PLACED", boughtBy: award!.winner.nodeRef, slashedMinor: 0 });
    await expect(api.returnOrder(o.id, 10_000)).rejects.toMatchObject({ status: 409 });
    o = await api.simulateDelivery(o.id);
    expect(o.state).toBe("DELIVERED");
    expect(o.yieldReleaseAtMs).toBe(c.now() + 10 * 86_400_000);
    // Asking refunds nothing; the shopper can still keep it, and an unconfirmed return lapses.
    o = await api.returnOrder(o.id, 5_000);
    expect(o).toMatchObject({ state: "DELIVERED", returning: { fractionBps: 5_000, confirmByMs: c.now() + 14 * 86_400_000 } });
    expect(o.refund).toBeUndefined();
    await expect(api.returnOrder(o.id, 10_000)).rejects.toMatchObject({ status: 409 });
    expect((await api.keepOrder(o.id)).returning).toBeUndefined();
    await expect(api.simulateReturn(o.id)).rejects.toMatchObject({ status: 409 });
    await api.returnOrder(o.id, 5_000);
    // Sent back but not confirmed: once the shopper says how, it no longer lapses.
    await expect(api.disputeReturn(o.id, "", "1")).rejects.toMatchObject({ status: 422, problems: [expect.any(String), expect.any(String)] });
    expect((await api.disputeReturn(o.id, "Blue Dart", "BD-12345678")).returning).toMatchObject({ disputedAtMs: c.now() });
    await expect(api.disputeReturn(o.id, "Blue Dart", "BD-12345678")).rejects.toMatchObject({ status: 409 });
    c.tick(15 * 86_400_000);
    expect((await api.order(o.id)).returning).toBeDefined();
    o = await api.simulateReturn(o.id);
    const half = (v: number) => Math.round(v / 2);
    expect(o.refund).toEqual({ fractionBps: 5_000, merchantRefundMinor: half(s.aMinor), yieldVoidedMinor: half(s.yieldMinor), feeReversedMinor: half(s.feeMinor),
      partnerClawbackMinor: 0, buyerRefundMinor: half(s.aMinor) + half(s.yieldMinor) + half(s.feeMinor) });
    expect(o.state).toBe("RETURNED");

    const ev = await api.evidence(o.id);
    expect(ev.sealed).toBe(true);
    ev.artifacts.forEach((x, i) => expect(x.prevHash).toBe(i === 0 ? "0".repeat(32) : ev.artifacts[i - 1].hash));
    expect(ev.artifacts.map((x) => x.type)).toContain("delivery.proved");
  });

  it("fails over to the next partner when the winner's card is declined, and slashes the winner", async () => {
    const c = clock();
    const api = sampleApi({ now: c.now, signedIn: { name: "Priya S" } });
    await allow(api, 70_000_00, 5_00_000_00);
    const a = await api.addAddress(HOME);
    await api.enrolCard();
    const [card] = await api.cards();
    const orders = [];
    for (let i = 0; i < 2; i++) {
      const r = await dealFor(api, c);
      orders.push(await buy(api, r.id, a.id, card.ref));
    }
    c.tick(3 * STEP_MS);
    const second = await api.order(orders[1].id);
    expect(second.attempts.map((x) => x.responseCode)).toEqual(["51", "00"]);
    expect(second.boughtBy).toBe(second.attempts[1].nodeRef);
    expect(second.slashedMinor).toBe(Math.round(second.split.aMinor * 0.02));
  });

  it("buys with the shopper's own card when it holds the offer's bank", async () => {
    const c = clock();
    const api = sampleApi({ now: c.now, signedIn: { name: "Priya S" } });
    await allow(api);
    await api.enrolCard(); // Axis
    await api.enrolCard(); // HDFC
    const cards = await api.cards();
    const hdfc = cards.find((x) => x.bank === "HDFC Bank")!;
    const r = await api.ask({ productId: "p1" });
    const best = r.routes.find((x) => x.id === r.recommended)!;
    expect(best).toMatchObject({ kind: "own-card", card: { ref: hdfc.ref }, payAtMostMinor: 64_999_00, saveAtLeastMinor: 5_000_00 });
    expect(r.routes.some((x) => x.kind === "exchange" && x.offer.bank === "ICICI Bank")).toBe(true);
    const chosen = await api.choose(r.id, best.id);
    expect(chosen.state).toBe("APPROVE");
    const a = await api.addAddress(HOME);
    const axis = cards.find((x) => x.bank === "Axis Bank")!;
    await expect(api.draftApproval(r.id, a.id, axis.ref)).rejects.toMatchObject({ status: 422 });
    const o = await buy(api, r.id, a.id, hdfc.ref);
    expect(o).toMatchObject({ state: "HELD", route: "own-card", split: { yieldMinor: 0, feeMinor: 0, bMinor: 64_999_00 } });
    expect(o.hold).toBeUndefined();
    c.tick(STEP_MS);
    expect(await api.order(o.id)).toMatchObject({ state: "CARD_APPROVAL", cardApproval: { url: "sample:card-approval" } });
    c.tick(2 * STEP_MS);
    const placed = await api.order(o.id);
    expect(placed.state).toBe("PLACED");
    expect(placed.cardApproval).toBeUndefined();
    expect(placed.storeOrderId).toMatch(/^OD\d{9}$/);
    await expect(api.returnOrder(o.id, 10_000)).rejects.toMatchObject({ status: 409 });
  });

  it("lets a verified partner's agent win inside the mandate and its rules, at most three a day", async () => {
    const c = clock();
    const api = sampleApi({ now: c.now, signedIn: { name: "Ravi" } });
    await api.enrolCard();
    await api.enrolCard();
    const hdfc = (await api.cards()).find((x) => x.bank === "HDFC Bank")!;
    await expect(api.createMandate({ cardRef: hdfc.ref, limitMinor: 3_00_000_00, maxPerOrderMinor: 25_000_00, minYieldPct: 2, validityDays: 7, noticeVersion: PARTNER_NOTICE.version })).rejects.toBeInstanceOf(ApiError);
    const terms = { cardRef: hdfc.ref, limitMinor: 2_00_000_00, maxPerOrderMinor: 25_000_00, minYieldPct: 2, validityDays: 7, noticeVersion: PARTNER_NOTICE.version };
    await expect(api.createMandate(terms)).rejects.toMatchObject({ status: 403 });
    const k = await api.startKyc();
    expect(k.link).toMatch(/^openid4vp:\/\//);
    const p = await api.kycResult(k.requestId);
    expect(p.kyc).toEqual({ verified: true, claims: ["AgeAbove18", "MaskedUID"] });
    await expect(api.kycResult(k.requestId)).rejects.toMatchObject({ status: 404 }); // single use

    const skipFlipkart = { fields: [], rules: [{ tests: { merchant: '"flipkart"' }, action: "REJECT" as const, message: "no Flipkart" }], defaultAction: "APPROVE" as const };
    await expect(api.createMandate({ ...terms, noticeVersion: "old" })).rejects.toMatchObject({ status: 422 });
    const m = await api.createMandate({ ...terms, customRules: skipFlipkart });
    expect(m).toMatchObject({ status: "AWAITING_CARD", depositMinor: 10_000_00, depositHeldMinor: 0, budgetLeftMinor: 2_00_000_00, cardApproval: { url: "sample:card-mandate" } });
    // The agent asked for the card mandate; only the partner approves it, and nothing else may happen until then.
    await expect(api.setMandateStatus(m.mandateId, "ACTIVE")).rejects.toMatchObject({ status: 409 });
    await expect(api.createMandate(terms)).rejects.toMatchObject({ status: 409 }); // one live mandate
    c.tick(STEP_MS);
    const live = (await api.partner()).mandates[0];
    expect(live.status).toBe("ACTIVE");
    expect(live.cardApproval).toBeUndefined();
    expect(live.depositHeldMinor).toBe(10_000_00);
    c.tick(AWARD_MS * 20);
    let now = (await api.partner()).mandates[0];
    expect(now.awards).toBeGreaterThan(0);
    expect(Math.max(...Object.values(now.yieldByDay).map((v) => v))).toBeGreaterThan(0);
    const activity = (await api.partner()).activity.filter((x) => x.yieldMinor);
    expect(activity.length).toBe(now.awards);
    expect(activity.every((x) => !x.text.includes("Flipkart"))).toBe(true);
    const perDay = activity.reduce<Record<string, number>>((acc, x) => {
      const d = new Date(x.atMs + 5.5 * 3_600_000).toISOString().slice(0, 10);
      acc[d] = (acc[d] ?? 0) + 1;
      return acc;
    }, {});
    expect(Math.max(...Object.values(perDay))).toBeLessThanOrEqual(3);

    await api.setMandateStatus(m.mandateId, "PAUSED");
    const paused = (await api.partner()).mandates[0].awards;
    c.tick(86_400_000);
    expect((await api.partner()).mandates[0].awards).toBe(paused);
    await expect(api.removeCard(hdfc.ref)).rejects.toMatchObject({ status: 409 });
    await api.setMandateStatus(m.mandateId, "REVOKED");
    await expect(api.setMandateStatus(m.mandateId, "ACTIVE")).rejects.toMatchObject({ status: 409 });
    now = (await api.partner()).mandates[0];
    expect(now.status).toBe("REVOKED");
  });

  it("has the partner buy one order on their own phone: address only once started, a lapse costs part of the deposit", async () => {
    const start = async () => {
      const c = clock();
      const api = sampleApi({ now: c.now, signedIn: { name: "Ravi" }, interactive: true });
      await api.enrolCard();
      await api.enrolCard();
      const hdfc = (await api.cards()).find((x) => x.bank === "HDFC Bank")!;
      await api.kycResult((await api.startKyc()).requestId);
      await api.createMandate({ cardRef: hdfc.ref, limitMinor: 2_00_000_00, maxPerOrderMinor: 25_000_00, minYieldPct: 2, validityDays: 7, noticeVersion: PARTNER_NOTICE.version });
      await api.demo!.approve("sample:card-mandate");
      for (let i = 0; i < 40 && !(await api.purchases()).length; i++) c.tick(AWARD_MS);
      return { c, api, asked: (await api.purchases())[0], before: (await api.partner()).mandates[0] };
    };
    const { c, api, asked, before } = await start();
    expect(asked).toMatchObject({ state: "WAITING", card: { bank: "HDFC Bank" } });
    expect(asked.address).toBeUndefined();
    await expect(api.purchasePlaced(asked.id, "OD-1")).rejects.toMatchObject({ status: 409 });
    expect((await api.startPurchase(asked.id)).address?.pincode).toBe("100001");
    await expect(api.purchasePlaced(asked.id, "<b>")).rejects.toMatchObject({ status: 422 });
    expect(await api.purchasePlaced(asked.id, "OD-1")).toEqual([]);
    expect((await api.partner()).mandates[0].awards).toBe(before.awards + 1);
    await expect(api.startPurchase(asked.id)).rejects.toMatchObject({ status: 409 });
    c.tick(AWARD_MS);

    const store = await start();
    await store.api.declinePurchase(store.asked.id, "STORE");
    expect((await store.api.partner()).mandates[0].depositMinor).toBe(store.before.depositMinor);
    const late = await start();
    late.c.tick(31 * 60_000);
    expect(await late.api.purchases()).toEqual([]);
    expect((await late.api.partner()).mandates[0].depositMinor).toBe(late.before.depositMinor - Math.round(late.asked.amountMinor * 0.005));
  });

  it("checks a rules table against a sample order, first match wins", async () => {
    const api = sampleApi({ signedIn: { name: "Ravi" } });
    const table: CustomTable = {
      fields: [],
      rules: [
        { tests: { amount: "> 50000" }, action: "REJECT", message: "too big" },
        { tests: { city: '"pune"' }, action: "FLAG", message: "pune" },
      ],
      defaultAction: "APPROVE",
    };
    const order = { amount: 40_000, yieldPct: 1.2, merchant: "amazon", category: "audio", city: "pune" };
    expect(await api.checkRules(table, order)).toEqual({ ok: true, outcome: { action: "FLAG", message: "pune", rule: 2 } });
    expect(await api.checkRules(table, { ...order, amount: 60_000 })).toMatchObject({ outcome: { action: "REJECT", rule: 1 } });
    expect(await api.checkRules(table, { ...order, city: "goa" })).toMatchObject({ outcome: { action: "APPROVE", rule: 0 } });
    expect((await api.checkRules({ ...table, rules: [{ tests: { pan: '"x"' }, action: "REJECT", message: "" }] }, order)).ok).toBe(false);
  });
});
