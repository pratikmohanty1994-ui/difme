import { describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import WalletApp from "./WalletApp.vue";
import { simulatedCredentials } from "../credentials";
import { queryLinks, type LinkSource, type QrReader } from "./links";

const LINK = "openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fvc.difme.local%2Foid4vci%2Foffers%2Ffolio-1";
const noQr: QrReader = { read: async () => null };

describe("standalone wallet", () => {
  it("opens the offer it was launched with and adds the credential", async () => {
    const w = mount(WalletApp, { props: { api: simulatedCredentials(), links: queryLinks(`?offer=${encodeURIComponent(LINK)}`), qr: noQr } });
    await flushPromises();
    expect(w.get("[data-test=offer]").text()).toContain("Mutual fund folio");
    await w.get("input[name=code]").setValue("123456");
    await w.get("[data-test=offer]").trigger("submit");
    await flushPromises();
    expect(w.find("[data-test=cred-MutualFundFolioVC]").exists()).toBe(true);
  });

  it("shows a verifier's request before anything is shared, and does not swap it", async () => {
    let push: (l: string) => void = () => {};
    const links: LinkSource = { initial: async () => "openid4vp://?client_id=x", watch: async (on) => { push = on; return () => {}; } };
    const w = mount(WalletApp, { props: { api: simulatedCredentials(), links, qr: noQr } });
    await flushPromises();
    expect(w.get("[data-test=consent]").text()).toContain("vc.difme.local");
    push(LINK);
    await flushPromises();
    expect(w.find("[data-test=offer]").exists()).toBe(false);
    expect(w.text()).toContain("Answer this request first");
    await w.get("[data-test=consent-decline]").trigger("click");
    await flushPromises();
    expect(w.text()).toContain("Nothing was shared");
  });

  it("ignores a launch link that is not a credential offer", async () => {
    const w = mount(WalletApp, { props: { api: simulatedCredentials(), links: queryLinks("?offer=https%3A%2F%2Fevil.example"), qr: noQr } });
    await flushPromises();
    expect(w.find("[data-test=offer]").exists()).toBe(false);
  });

  it("takes a link that arrives while running, and reads QR codes where it can", async () => {
    let push: (l: string) => void = () => {};
    const links: LinkSource = { initial: async () => null, watch: async (on) => { push = on; return () => {}; } };
    const qr: QrReader = { read: async () => LINK.replace("folio-1", "bank-1") };
    const w = mount(WalletApp, { props: { api: simulatedCredentials(), links, qr } });
    await flushPromises();
    push(LINK);
    await flushPromises();
    expect(w.get("[data-test=offer]").text()).toContain("Mutual fund folio");
    await w.findAll("[data-test=offer] button")[1]!.trigger("click"); // not now
    const input = w.get("[data-test=qr]");
    Object.defineProperty(input.element, "files", { value: [new Blob(["png"])] });
    await input.trigger("change");
    await flushPromises();
    expect(w.get("[data-test=offer]").text()).toContain("Bank account");
  });

  it("says when a photo has no code for this wallet", async () => {
    const w = mount(WalletApp, { props: { api: simulatedCredentials(), links: queryLinks(""), qr: noQr } });
    await flushPromises();
    const input = w.get("[data-test=qr]");
    Object.defineProperty(input.element, "files", { value: [new Blob(["png"])] });
    await input.trigger("change");
    await flushPromises();
    expect(w.get("[role=alert]").text()).toContain("No code for this wallet");
  });

  it("opens the same link a second time, and Back closes what is open", async () => {
    let push: (l: string) => void = () => {};
    const links: LinkSource = { initial: async () => null, watch: async (on) => { push = on; return () => {}; } };
    const w = mount(WalletApp, { props: { api: simulatedCredentials(), links, qr: noQr } });
    await flushPromises();
    const back = () => (window as unknown as { difmeBack: () => boolean }).difmeBack();
    for (let i = 0; i < 2; i++) {
      push(LINK);
      await flushPromises();
      expect(w.find("[data-test=offer]").exists()).toBe(true);
      expect(back()).toBe(true);
      await flushPromises();
      expect(w.find("[data-test=offer]").exists()).toBe(false);
    }
    expect(back()).toBe(false);
  });

  it("the demo needs no typing, says it is simulated and keeps what was added", async () => {
    localStorage.clear();
    const open = () => mount(WalletApp, { props: { demo: true, api: simulatedCredentials(undefined, localStorage), links: queryLinks(""), qr: noQr } });
    const w = open();
    await flushPromises();
    expect(w.text()).toContain("simulated issuers");
    expect(w.find("[data-test=cred-BankAccountVC]").exists()).toBe(true);
    await w.findAll("section[aria-label='try it'] button")[1]!.trigger("click");
    await flushPromises();
    await w.get("[data-test=offer]").trigger("submit");
    await flushPromises();
    expect(w.find("[data-test=cred-MutualFundFolioVC]").exists()).toBe(true);
    const again = open();
    await flushPromises();
    expect(again.findAll("[data-test^=cred-]")).toHaveLength(2);
    await again.findAll("section[aria-label='try it'] button")[0]!.trigger("click");
    await flushPromises();
    expect(again.get("[data-test=consent]").text()).toContain("IFSC");
  });
});
