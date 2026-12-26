import { describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import App from "./App.vue";
import { simulatedBank } from "./bank";
import { watchSession } from "./gateway";
import { standIn } from "./api";
import { simulatedCredentials } from "./credentials";
import { simulatedInvest } from "./invest";
import { simulatedConfirm, teeConfirm } from "./trusted";

const app = () => mount(App, { props: { bank: simulatedBank(), wallet: standIn(), credentials: simulatedCredentials(), confirm: simulatedConfirm } });

describe("mobile bank app", () => {
  it("shows accounts and opens an account's transactions", async () => {
    const w = app();
    await flushPromises();
    expect(w.get("[data-test=total]").text()).toContain("1,07,350.50");
    expect(w.get("[data-test=deposit-501]").text()).toMatch(/matures \d{1,2} \w+ \d{4}/);   // apart: a deposit isn't spendable
    await w.get("[data-test=account-101]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=txns]").text()).toContain("Salary Account");
  });

  it("sends money to a beneficiary", async () => {
    const w = app();
    await flushPromises();
    await w.get("[data-test=tab-pay]").trigger("click");
    await flushPromises();
    await w.get("[data-test=to-1]").trigger("click");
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

  it("shows a mandate given outside the app, stops it, and says when it could not look", async () => {
    const w = app();
    await w.get("[data-test=tab-mandates]").trigger("click");
    await flushPromises();
    expect(w.text()).toContain("Given outside this app");
    await w.get("[data-test=outside-retail]").trigger("click");
    expect(w.text()).toContain("shop-agent (partner.example)");
    await w.get("[data-test=kill]").trigger("click");
    await w.get("[data-test=kill-confirm]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=state]").text()).toBe("stopped");
    const bank = { ...simulatedBank(), mandates: async () => [], outsideMandates: async () => { throw new Error("down"); } };
    const v = mount(App, { props: { bank } });
    await v.get("[data-test=tab-mandates]").trigger("click");
    await flushPromises();
    expect(v.get("[role=alert]").text()).toContain("outside this app");
    expect(v.text()).not.toContain("No mandates yet");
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

  it("keeps the offline wallet in the wallet tab", async () => {
    const w = app();
    await flushPromises();
    await w.get("[data-test=tab-wallet]").trigger("click");
    await w.get("[data-test=wallet-cash]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=rights]").text()).toContain("2,000.00");
  });

  it("adds a credential from the bank's offer link with the code the human types", async () => {
    const w = app();
    await w.get("[data-test=tab-wallet]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=empty]").text()).toContain("No credentials");
    await w.get("input[name=link]").setValue("openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fvc.difme.local%2Foid4vci%2Foffers%2F1");
    await w.get("form").trigger("submit");
    await flushPromises();
    expect(w.get("[data-test=offer]").text()).toContain("Bank account");
    await w.get("input[name=code]").setValue("000000");
    await w.get("[data-test=offer]").trigger("submit");
    await flushPromises();
    expect(w.get("[role=alert]").text()).toContain("invalid_grant");
    await w.get("input[name=code]").setValue("123456");
    await w.get("[data-test=offer]").trigger("submit");
    await flushPromises();
    expect(w.get("[role=status]").text()).toContain("Added");
    await w.get("[data-test=cred-BankAccountVC]").trigger("click");
    expect(w.get("[data-test=claims]").text()).toContain("XXXXXX4821");
    expect(w.text()).toContain("simulated");
    await w.get("[data-test=remove]").trigger("click");
    await w.get("[data-test=remove-confirm]").trigger("click");
    await flushPromises();
    expect(w.find("[data-test=cred-BankAccountVC]").exists()).toBe(false);
  });

  it("answers an OpenID4VP request only after the human sees what is asked", async () => {
    const w = app();
    await w.get("[data-test=tab-wallet]").trigger("click");
    await flushPromises();
    await w.get("input[name=link]").setValue("openid4vp://?client_id=decentralized_identifier%3Adid%3Aweb%3Avc.difme.local&request_uri=https%3A%2F%2Fvc.difme.local%2Foid4vp%2Frequest%2F1&dcql_query=BankAccountVC");
    await w.get("form").trigger("submit");
    await flushPromises();
    const consent = w.get("[data-test=consent]");
    expect(consent.text()).toContain("Bank account");
    expect(consent.text()).toContain("IFSC");
    await w.get("[data-test=consent-decline]").trigger("click");
    await flushPromises();
    expect(w.get("[role=status]").text()).toContain("Nothing was shared");
    await w.get("input[name=link]").setValue("openid4vp://?dcql_query=BankAccountVC");
    await w.get("form").trigger("submit");
    await flushPromises();
    await w.get("[data-test=consent-approve]").trigger("click");
    await flushPromises();
    expect(w.get("[role=status]").text()).toContain("Shared with vc.difme.local");
  });

  it("waits for a deferred credential and fetches it when asked", async () => {
    const w = app();
    await w.get("[data-test=tab-wallet]").trigger("click");
    await flushPromises();
    await w.get("input[name=link]").setValue("openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fvc.difme.local%2Foid4vci%2Foffers%2Fdeferred");
    await w.get("form").trigger("submit");
    await flushPromises();
    await w.get("input[name=code]").setValue("123456");
    await w.get("[data-test=offer]").trigger("submit");
    await flushPromises();
    expect(w.get("[data-test=pending]").text()).toContain("1 on its way");
    await w.get("[data-test=poll]").trigger("click");
    await flushPromises();
    expect(w.get("[role=status]").text()).toContain("Not issued yet");
    await w.get("[data-test=poll]").trigger("click");
    await flushPromises();
    expect(w.find("[data-test=cred-BankAccountVC]").exists()).toBe(true);
    expect(w.find("[data-test=pending]").exists()).toBe(false);
  });
});

describe("invest, KYC and sign-in", () => {
  it("shows the capped-KYC limits from the BankAccountVC on Home", async () => {
    const credentials = simulatedCredentials();
    await credentials.offer("openid-credential-offer://?credential_offer_uri=x");
    await credentials.accept("123456");
    const w = mount(App, { props: { bank: simulatedBank(), wallet: standIn(), credentials, confirm: simulatedConfirm } });
    await flushPromises();
    expect(w.get("[data-test=kyc]").text()).toContain("OTP e-KYC, limits apply");
    expect(w.get("[data-test=kyc-upgrade]").text()).toContain("₹1,00,000.00");
    expect(w.get("[data-test=kyc-upgrade]").text()).toContain("6 Dec 2027");
  });

  it("buys a fund, then takes the folio credential into the wallet with the offer link filled in", async () => {
    const w = mount(App, { props: { bank: simulatedBank(), wallet: standIn(), credentials: simulatedCredentials(), confirm: simulatedConfirm, invest: simulatedInvest() } });
    await flushPromises();
    await w.get("[data-test=go-invest]").trigger("click");
    await flushPromises();
    await w.get("[data-test=scheme-SIM-IDX-01]").trigger("click");
    expect(w.get("[data-test=risk]").text()).toBe("Very high");
    await w.get("input[name=amount]").setValue("5000");
    await w.get("form").trigger("submit");
    await flushPromises();
    expect(w.get("[data-test=order]").text()).toContain("Allotted 25.2244 units");
    await w.get("[data-test=take-folio-vc]").trigger("click");
    await flushPromises();
    expect(w.text()).toContain("Mutual fund folio");
  });

  it("asks for sign-in first when the app talks to the real bank, with no password field in the page", async () => {
    let tries = 0;
    const signIn = async () => {
      tries++;
      if (tries === 1) throw new Error("sign-in cancelled");
    };
    const w = mount(App, { props: { bank: simulatedBank(), wallet: standIn(), credentials: simulatedCredentials(), confirm: simulatedConfirm, signIn } });
    expect(w.find("[data-test=tab-home]").exists()).toBe(false);
    expect(w.find("input[type=password]").exists()).toBe(false);
    await w.get("[data-test=sign-in]").trigger("click");
    await flushPromises();
    expect(w.get("[role=alert]").text()).toContain("cancelled");
    await w.get("[data-test=sign-in]").trigger("click");
    await flushPromises();
    expect(w.find("[data-test=tab-home]").exists()).toBe(true);
    expect(tries).toBe(2);
  });

  it("signs out at once, and asks for sign-in again when the bank has ended the session", async () => {
    let out = 0;
    const session = watchSession(async () => ({ status: 401, body: "{}" }));
    const w = mount(App, { props: { bank: simulatedBank(), wallet: standIn(), credentials: simulatedCredentials(), confirm: simulatedConfirm, signIn: async () => {}, sessionEnded: session.ended,
      signOut: () => { out++; return new Promise(() => {}); } } });   // the identity provider never answers
    const signIn = async () => { await w.get("[data-test=sign-in]").trigger("click"); await flushPromises(); };
    await signIn();
    await w.get("[data-test=sign-out]").trigger("click");
    expect(out).toBe(1);
    expect(w.text()).not.toContain("Salary");
    expect(w.find("[role=alert]").exists()).toBe(false);
    await signIn();
    await session.call("GET", "/bank/v1/me");
    await flushPromises();
    expect(w.get("[role=alert]").text()).toContain("sign-in has ended");
    await signIn();
    expect(w.find("[data-test=total]").exists()).toBe(true);
  });
});

describe("trusted surface in the app", () => {
  it("has the core sign register and revoke, and keeps task funding simulated", async () => {
    const calls: [string, unknown][] = [];
    const fake = (async (cmd: string, args?: unknown) => {
      calls.push([cmd, args]);
      return { eventJws: "h.p.s", deviceEat: "ZWF0", jti: "jti-1234567890abcdef" };
    }) as never;
    const confirm = teeConfirm(fake, () => 5);
    const ev = await confirm("sign-mandate", "m-1", "dg");
    expect(calls).toEqual([["surface_confirm", { action: "register", mandateId: "m-1", digest: "dg" }]]);
    expect(ev).toMatchObject({ action: "sign-mandate", subject: "m-1", signature: "jti-1234567890abcdef", eventJws: "h.p.s", deviceEat: "ZWF0", simulated: false });
    await confirm("revoke-mandate", "m-1");
    expect(calls[1]).toEqual(["surface_confirm", { action: "revoke", mandateId: "m-1", digest: null }]);
    const fund = await confirm("fund-task", "d-1");
    expect(fund.simulated).toBe(true);
    expect(calls).toHaveLength(2);
  });

  it("a mandate signed with a TEE event is accepted by the bank and the event cannot be reused", async () => {
    const b = simulatedBank();
    const o = await b.ask("start a SIP into an index fund");
    if (o.route !== "in-house") throw new Error(o.route);
    const confirm = teeConfirm((async () => ({ eventJws: "h.p.s", deviceEat: "ZWF0", jti: "jti-once" })) as never);
    const ev = await confirm("sign-mandate", o.mandate.id);
    expect((await b.signMandate(o.mandate.id, o.mandate.disclosures, ev)).state).toBe("signed");
    await expect(b.revokeMandate(o.mandate.id, { ...ev, action: "revoke-mandate" })).rejects.toThrow(/already used/);
  });
});
