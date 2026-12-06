import { describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import App from "./App.vue";
import { simulatedBank } from "./bank";
import { standIn } from "./api";

const app = () => mount(App, { props: { bank: simulatedBank(), wallet: standIn() } });

describe("mobile bank app", () => {
  it("shows accounts and opens an account's transactions", async () => {
    const w = app();
    await flushPromises();
    expect(w.get("[data-test=total]").text()).toContain("1,07,350.50");
    await w.get("[data-test=account-101]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=txns]").text()).toContain("Salary Account");
  });

  it("sends money to a beneficiary", async () => {
    const w = app();
    await flushPromises();
    await w.get("[data-test=tab-pay]").trigger("click");
    await flushPromises();
    await w.get("select[name=to]").setValue("1");
    await w.get("input[name=amount]").setValue("15000");
    await w.get("input[name=note]").setValue("December rent");
    await w.get("form").trigger("submit");
    await flushPromises();
    expect(w.get("[role=status]").text()).toContain("₹15,000.00");
  });

  it("asks DIFME, reviews on the trusted surface, signs, then stops the mandate", async () => {
    const w = app();
    await flushPromises();
    await w.get("[data-test=tab-ask]").trigger("click");
    await w.get("textarea[name=intent]").setValue("Start a monthly SIP in an index fund");
    await w.get("form").trigger("submit");
    await flushPromises();
    await w.get("[data-test=review]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=trusted-surface]").text()).toContain("Only you can confirm");
    await w.get("[data-test=sign]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=state]").text()).toBe("active");
    await w.get("[data-test=kill]").trigger("click");
    await w.get("[data-test=kill-confirm]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=state]").text()).toBe("stopped");
  });

  it("drafts a request for the exchange and funds it", async () => {
    const w = app();
    await flushPromises();
    await w.get("[data-test=tab-ask]").trigger("click");
    await w.get("textarea[name=intent]").setValue("Build a small app that tracks my shop's stock");
    await w.get("form").trigger("submit");
    await flushPromises();
    expect(w.get("[data-test=acceptance]").text()).toContain("sealed hidden tests");
    await w.get("[data-test=fund]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=funded]").text()).toContain("₹15,000.00");
  });

  it("keeps the offline wallet as a tab", async () => {
    const w = app();
    await flushPromises();
    await w.get("[data-test=tab-wallet]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=rights]").text()).toContain("2,000.00");
  });
});
