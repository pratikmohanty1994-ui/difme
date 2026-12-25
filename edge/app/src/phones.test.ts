import { beforeEach, describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import App from "./App.vue";
import WalletView from "./views/WalletView.vue";
import { standIn } from "./api";
import { gatewayPhones, markSeen, unseen, type Phone, type PhonesApi } from "./phones";

const ACCOUNT = "0b5e1f3a-9d2c-3c4d-8e5f-6a7b8c9d0e1f";
const phone = (id: string, linkedAt = "2026-12-25T10:00:00Z"): Phone => ({ id, linkedAt });
function bank(list: Phone[]): PhonesApi {
  return { list: async () => [...list], remove: async (id) => { list.splice(list.findIndex((p) => p.id === id), 1); } };
}
beforeEach(() => localStorage.clear());

describe("the phones that may pay", () => {
  it("reads and removes them through the bank", async () => {
    const calls: string[] = [];
    let status = 204;
    const api = gatewayPhones(async (method, path) => {
      calls.push(`${method} ${path}`);
      return method === "GET"
        ? { status: 200, body: JSON.stringify({ devices: [{ device_id: "phone-a", registered_at: "t1" }], removed: [{ device_id: "phone-b", registered_at: "t0", removed_at: "t2" }] }) }
        : { status, body: "" };
    });
    expect(await api.list()).toEqual([{ id: "phone-a", linkedAt: "t1" }, { id: "phone-b", linkedAt: "t0", removedAt: "t2" }]);
    await api.remove("phone-a");
    status = 404;
    await api.remove("phone-a");
    status = 503;
    await expect(api.remove("phone-a")).rejects.toThrow("not removed");
    expect(calls.slice(0, 2)).toEqual(["GET /bank/v1/wallet/devices", "DELETE /bank/v1/wallet/devices/phone-a"]);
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
    const api = { ...standIn(), status: async () => s, link: async () => { list.push(phone("browser", "2026-12-26T10:00:00Z")); return s; } };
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

  it("says so when the bank can't list them, and offers no second link", async () => {
    const s = { ...(await standIn().status()), walletId: ACCOUNT };
    const w = mount(WalletView, { props: { api: { ...standIn(), status: async () => s }, phones: { list: async () => { throw new Error("can't be shown now"); }, remove: async () => {} } } });
    await flushPromises();
    expect(w.get("[aria-label='linked phones']").text()).toContain("can't be shown now");
    expect(w.find("[data-test=link]").exists()).toBe(false);
  });
});
