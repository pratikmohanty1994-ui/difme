import { describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import BankCards from "./components/BankCards.vue";
import { gatewayCards, simulatedCards } from "./cards";

const wire = { product: "DEBIT", id: "card-1", account_id: 1, last4: "2041", expiry: "3112", status: "ACTIVE", delivery: "POSTED", activation_due: true, replaced: false, push_topic: "difme-card-A" };

describe("the customer's cards", () => {
  it("reads them, listens for their notices and says what the bank said", async () => {
    const hear = vi.fn(async () => { throw new Error("no shell"); });
    const answers = [{ status: 200, body: JSON.stringify({ cards: [wire, { ...wire, id: "card-2", product: "CREDIT", credit: { limit_minor: 100000, left_minor: 70000, bill: { amount_minor: 25000, minimum_due_minor: 10000, due_on: "2027-01-09" } } }] }) }, { status: 204, body: "" }, { status: 409, body: '{"message":"ask the bank"}' }, { status: 503, body: "" }];
    const calls: string[] = [];
    const api = gatewayCards(async (m, p) => { calls.push(`${m} ${p}`); return answers.shift()!; }, hear);
    const card = { id: "card-1", credit: false, last4: "2041", validTo: "12/31", status: "ACTIVE", activationDue: true, onItsWay: false, replaced: false };
    expect(await api.list()).toEqual([card, { ...card, id: "card-2", credit: true, line: { limit: 100000, left: 70000, bill: { amount: 25000, minimum: 10000, due: "2027-01-09" } } }]);
    expect(hear).toHaveBeenCalledWith(["difme-card-A", "difme-card-A"]);
    await api.activate("card-1");
    await expect(api.block("card-1")).rejects.toThrow("ask the bank");
    await expect(api.list()).rejects.toThrow("can't be shown");
    expect(calls).toEqual(["GET /bank/v1/cards", "POST /bank/v1/cards/card-1/activate", "POST /bank/v1/cards/card-1/block", "GET /bank/v1/cards"]);
  });

  it("activates the one that came, and stops a lost one only when asked twice", async () => {
    const w = mount(BankCards, { props: { api: simulatedCards() } });
    await flushPromises();
    const card = (id: string) => w.get(`[data-test=${id}]`);
    const press = async (id: string, label: string) => { await card(id).findAll("button").find((b) => b.text() === label)!.trigger("click"); await flushPromises(); };
    expect(card("card-credit").text()).toMatch(/Credit card.*5508.*1,31,560\.00 left of .*1,50,000\.00.*Last bill .*12,440\.00, at least .*622\.00 by /);
    expect(card("card-new").text()).toContain("In the post");
    await press("card-new", "I have it: activate");
    expect(card("card-new").text()).toContain("Valid to 12/31");
    await press("card-old", "Lost it");
    await press("card-old", "Keep it");
    expect(card("card-old").text()).toContain("Works until you use your new card");
    await press("card-old", "Lost it");
    await press("card-old", "Stop the card");
    expect(card("card-old").text()).toContain("Stopped");
    expect(card("card-old").findAll("button")).toHaveLength(0);
  });
});
