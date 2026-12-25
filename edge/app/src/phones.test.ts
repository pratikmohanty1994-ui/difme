import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import App from "./App.vue";
import WalletView from "./views/WalletView.vue";
import PhoneNotice from "./components/PhoneNotice.vue";
import { keepSynced, standIn, type Linking } from "./api";
import { gatewayPhones, markSeen, unseen, type Asking, type Phone, type PhonesApi } from "./phones";

const ACCOUNT = "0b5e1f3a-9d2c-3c4d-8e5f-6a7b8c9d0e1f";
const phone = (id: string, linkedAt = "2026-12-25T10:00:00Z"): Phone => ({ id, linkedAt, offlineMinor: 0 });
function bank(list: Phone[]): PhonesApi {
  return { asking: async () => [], list: async () => [...list], remove: async (id) => { list.splice(list.findIndex((p) => p.id === id), 1); }, setAside: async (id, n) => { list.find((p) => p.id === id)!.offlineMinor += n; return true; } };
}
beforeEach(() => localStorage.clear());

describe("the phones that may pay", () => {
  it("reads and removes them through the bank", async () => {
    const calls: string[] = [];
    let status = 204;
    const api = gatewayPhones(async (method, path) => {
      calls.push(`${method} ${path}`);
      return method === "GET"
        ? { status: 200, body: JSON.stringify({ devices: [{ device_id: "phone-a", registered_at: "t1", offline_minor: 500 }], removed: [{ device_id: "phone-b", registered_at: "t0", removed_at: "t2", offline_minor: 7, released_at: "t3" }] }) }
        : { status, body: "" };
    });
    expect(await api.list()).toEqual([{ id: "phone-a", linkedAt: "t1", offlineMinor: 500 }, { id: "phone-b", linkedAt: "t0", removedAt: "t2", offlineMinor: 7, releasedAt: "t3" }]);
    await api.remove("phone-a");
    status = 404;
    await api.remove("phone-a");
    status = 503;
    await expect(api.remove("phone-a")).rejects.toThrow("not removed");
    expect(calls.slice(0, 2)).toEqual(["GET /bank/v1/wallet/devices", "DELETE /bank/v1/wallet/devices/phone-a"]);
  });

  it("sets money aside once, however often it is asked after no answer", async () => {
    const keys: (string | undefined)[] = [];
    const answers = [{ status: 503, body: "" }, { status: 201, body: "{}" }, { status: 409, body: '{"message":"the account doesn\'t hold that much"}' }, { status: 202, body: "{}" }];
    const api = gatewayPhones(async (_m, path, body, key) => {
      expect([path, body]).toEqual(["/bank/v1/wallet/devices/phone-a/offline", { amount_minor: 500 }]);
      keys.push(key);
      return answers.shift()!;
    });
    await expect(api.setAside("phone-a", 500)).rejects.toThrow("only once");
    expect(await api.setAside("phone-a", 500)).toBe(true);
    await expect(api.setAside("phone-a", 500)).rejects.toThrow("doesn't hold that much");
    expect(await api.setAside("phone-a", 500)).toBe(false);
    expect(keys[0]).toBe(keys[1]);
    expect(new Set(keys).size).toBe(3);
  });

  it("sets aside and gives back in the wallet, and shows what a removed phone still holds", async () => {
    const list = [phone("browser"), { ...phone("phone-c"), removedAt: "2026-12-25T11:00:00Z", offlineMinor: 700, releasedAt: "2027-01-01T12:00:00Z" }];
    const done = { attempted: 0, accepted: 0, duplicate: 0, rejected: 0, retryLater: 0, refusedLater: 0, lastError: null, catchUpError: null, finishedMs: 1 };
    const s = { ...(await standIn().status()), walletId: ACCOUNT, hubConfigured: true, rightsAvailable: 0 };
    const api = {
      ...standIn(), status: async () => ({ ...s }),
      sync: async () => { s.rightsAvailable = list[0].offlineMinor; s.lastSync = done; return { ...s }; },
      giveBack: async (n: number) => { list[0].offlineMinor -= n; s.rightsAvailable -= n; return { ...s }; },
    };
    const w = mount(WalletView, { props: { api, phones: bank(list) } });
    await flushPromises();
    expect(w.text()).not.toContain("simulated");
    expect(w.get("[data-test=phone-leaving]").text()).toContain("7.00 is still set aside for phone-c");
    expect(w.get("[data-test=give-back]").attributes("disabled")).toBeDefined();
    await w.get("[name=offline-amount]").setValue("50");
    await w.get("[aria-label='set aside for offline payments']").trigger("submit");
    await flushPromises();
    expect(w.get("[data-test=rights]").text()).toContain("50.00");
    await w.get("[name=offline-amount]").setValue("20");
    await w.get("[data-test=give-back]").trigger("click");
    await flushPromises();
    expect(w.get("[data-test=rights]").text()).toContain("30.00");
    expect(w.get("[role=status]").text()).toContain("20.00 goes back to your account");
  });

  it("syncs a linked phone when the app opens and when the network is back", async () => {
    let n = 0;
    const s = { ...(await standIn().status()), walletId: ACCOUNT, hubConfigured: true };
    const api = { ...standIn(), status: async () => s, sync: async () => { n++; throw new Error("no network"); } };
    const stop = keepSynced(api, 0);
    await flushPromises();
    window.dispatchEvent(new Event("online"));
    await flushPromises();
    stop();
    window.dispatchEvent(new Event("online"));
    s.walletId = "wallet-demo";
    keepSynced(api, 0)();
    await flushPromises();
    expect(n).toBe(2);
  });

  it("counts a phone linked again as new", () => {
    markSeen(phone("phone-a"));
    expect(unseen([phone("phone-a"), phone("phone-a", "2026-12-26T10:00:00Z")])).toEqual([phone("phone-a", "2026-12-26T10:00:00Z")]);
    localStorage.setItem("difme-phones-seen", "{broken");
    expect(unseen([phone("phone-a")])).toHaveLength(1);
  });

  it("tells the customer of a new phone until they know it or remove it", async () => {
    const list = [phone("phone-a"), phone("phone-b"), { ...phone("phone-c"), removedAt: "2026-12-25T11:00:00Z" }];
    const home = async () => { const w = mount(App, { props: { phones: bank(list) } }); await flushPromises(); return w; };
    let w = await home();
    expect(w.findAll("[data-test=phone-notice]")).toHaveLength(3);
    expect(w.findAll("[data-test=phone-notice]")[2].text()).toContain("check your transactions");
    await w.findAll("[data-test=phone-known]")[0].trigger("click");
    await w.get("[data-test=phone-stop]").trigger("click");
    await flushPromises();
    expect(list.map((p) => p.id)).toEqual(["phone-a", "phone-c"]);
    w = await home();
    expect(w.findAll("[data-test=phone-notice]").map((n) => n.text().includes("phone-c"))).toEqual([true]);
  });

  it("lists them in the wallet; removing takes a second tap and this phone can be linked again", async () => {
    const list = [phone("browser"), phone("phone-b")];
    const s = { ...(await standIn().status()), walletId: ACCOUNT };
    const api = { ...standIn(), status: async () => s, link: async () => { list.push(phone("browser", "2026-12-26T10:00:00Z")); return { state: "LINKED" as const, status: s }; } };
    const w = mount(WalletView, { props: { api, phones: bank(list) } });
    await flushPromises();
    expect(w.findAll("[data-test=phone]")[0].text()).toContain("This phone");
    expect(w.find("[data-test=link]").exists()).toBe(false);
    await w.findAll("[data-test=phone-remove]")[0].trigger("click");
    expect(list).toHaveLength(2);
    await w.get("[data-test=phone-remove-confirm]").trigger("click");
    await flushPromises();
    expect(w.get("[role=status]").text()).toBe("browser can no longer pay from your account.");
    expect(w.findAll("[data-test=phone]")).toHaveLength(1);
    await w.get("[data-test=link]").trigger("click");
    await flushPromises();
    expect(w.findAll("[data-test=phone]")).toHaveLength(2);
    // the customer linked it here, so it is no news
    expect(unseen(list).map((p) => p.id)).toEqual(["phone-b"]);
  });

  it("waits for a linked phone's word, showing the code, and hears the yes", async () => {
    vi.useFakeTimers();
    try {
      const list = [phone("phone-b")], s = { ...(await standIn().status()) };
      const says: Linking[] = [{ state: "WAITING", code: "123456", freeAt: null }, { state: "WAITING", code: "654321", freeAt: "2026-12-26T10:00:00Z" }, { state: "LINKED", status: s }];
      const api = { ...standIn(), status: async () => s, link: async () => { const l = says.shift()!; if (l.state === "LINKED") { s.walletId = ACCOUNT; list.push(phone("browser")); } return l; } };
      const w = mount(WalletView, { props: { api, phones: bank(list) } });
      await flushPromises();
      await w.get("[data-test=link]").trigger("click");
      await flushPromises();
      expect(w.get("[data-test=link-waits]").text()).toContain("123456");
      expect(w.find("[data-test=link]").exists()).toBe(false);
      await vi.advanceTimersByTimeAsync(10_000);
      expect(w.get("[data-test=link-waits]").text()).toMatch(/654321.*can be linked from/s);
      expect(w.text()).toContain("declined");
      await vi.advanceTimersByTimeAsync(10_000);
      expect(w.find("[data-test=link-waits]").exists()).toBe(false);
      expect(w.text()).toContain("Approved: this phone may now pay");
      await vi.advanceTimersByTimeAsync(60_000);
      expect(says).toHaveLength(0);
      w.unmount();
    } finally {
      vi.useRealTimers();
    }
  });

  it("asks about another phone, answers with the code that was shown, and leaves this phone's own request alone", async () => {
    let asking: Asking[] = [{ request: "r1", id: "phone-new", code: "123456", askedAt: "2026-12-25T10:00:00Z" }, { request: "r2", id: "browser", code: "1", askedAt: "2026-12-25T10:00:00Z" }];
    const list = [phone("browser")], said: unknown[] = [];
    let fails = true;
    const wallet = { ...standIn(), answerPhone: async (...a: unknown[]) => {
      if (fails) { fails = false; throw new Error("the bank did not take the answer"); }
      said.push(a);
      asking = [];
      list.push(phone("phone-new"));
    } };
    markSeen(list[0]);
    const w = mount(PhoneNotice, { props: { wallet, phones: { ...bank(list), asking: async () => asking } } });
    await flushPromises();
    expect(w.findAll("[data-test=phone-asks]")).toHaveLength(1);
    expect(w.get("[data-test=phone-code]").text()).toBe("123456");
    await w.get("[data-test=phone-approve]").trigger("click");
    await flushPromises();
    expect(w.get("[role=alert]").text()).toContain("did not take the answer");
    await w.get("[data-test=phone-approve]").trigger("click");
    await flushPromises();
    expect(said).toEqual([["r1", "123456", true]]);
    expect(w.text()).toBe("");
  });

  it("says so when the bank can't list them, and offers no second link", async () => {
    const s = { ...(await standIn().status()), walletId: ACCOUNT };
    const w = mount(WalletView, { props: { api: { ...standIn(), status: async () => s }, phones: { asking: async () => [], list: async () => { throw new Error("can't be shown now"); }, remove: async () => {}, setAside: async () => true } } });
    await flushPromises();
    expect(w.get("[aria-label='linked phones']").text()).toContain("can't be shown now");
    expect(w.find("[data-test=link]").exists()).toBe(false);
  });
});
