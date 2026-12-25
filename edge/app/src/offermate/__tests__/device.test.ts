import { describe, expect, it, vi } from "vitest";
import { noDevice, simulatedDevice, teeDevice } from "../device";
import { ApiError } from "../model";

describe("the device", () => {
  it("in the app, signs and confirms through the shell's TEE commands", async () => {
    const call = vi.fn(async (cmd: string) => {
      if (cmd === "mandate_sign") return { jws: "h.p.s", digest: "d1" };
      if (cmd === "surface_confirm") return { eventJws: "ev", deviceEat: "eat", jti: "j" };
      if (cmd === "holder_identity") return { jwk: { kty: "EC" }, iss: "urn:ietf:params:oauth:jwk-thumbprint:sha-256:t" };
      if (cmd === "presentation_open") return { verifier: "vc", queries: [{ claims: ["AgeAbove18"] }, { claims: ["MaskedUID"] }] };
      return undefined;
    });
    const d = teeDevice(call as never);
    expect(await d.holder()).toEqual({ jwk: { kty: "EC" }, iss: "urn:ietf:params:oauth:jwk-thumbprint:sha-256:t" });
    expect(await d.signMandate({ a: 1 })).toEqual({ jws: "h.p.s", digest: "d1" });
    expect(await d.confirm("register", "om-1", "d1")).toEqual({ action: "register", subject: "om-1", eventJws: "ev", deviceEat: "eat", simulated: false });
    expect(call).toHaveBeenCalledWith("surface_confirm", { action: "register", mandateId: "om-1", digest: "d1" });
    expect(await d.present("openid4vp://?x")).toEqual(["AgeAbove18", "MaskedUID"]);
    expect(call).toHaveBeenCalledWith("presentation_answer", undefined);
  });

  it("turns the shell's errors into one plain sentence", async () => {
    const d = teeDevice((async () => { throw "keystore: user cancelled"; }) as never);
    const e = await d.confirm("approve", "run-1").catch((x) => x);
    expect(e).toBeInstanceOf(ApiError);
    expect(e.message).toBe("Your phone didn't confirm it. Please try again.");
  });

  it("in the sample, says every proof is simulated; in a bare browser, refuses", async () => {
    expect(await simulatedDevice().confirm("approve", "run-1")).toMatchObject({ simulated: true });
    await expect(noDevice().holder()).rejects.toBeInstanceOf(ApiError);
    await expect(noDevice().confirm("approve", "run-1")).rejects.toMatchObject({ message: "Approve this in the OfferMate app on your phone." });
    for (const url of ["https://evil.example/of/oauth/authorize?x", "http://openfinance.difme.local/of/oauth/authorize", "https://openfinance.difme.local/other"])
      await expect(noDevice().openBank(url)).rejects.toBeInstanceOf(ApiError);
    await expect(noDevice().open("https://evil.example/consent/x")).rejects.toBeInstanceOf(ApiError);
  });
});
