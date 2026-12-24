import { describe, expect, it } from "vitest";
import { politeReader, robotsAllow } from "../robots";

describe("robots.txt", () => {
  it("is read as the app's shell reads it", () => {
    const r = "User-agent: *\nDisallow: /cart\n\nUser-agent: OfferMate\nUser-agent: other\nDisallow: /p/\nAllow: /p/ok/";
    expect([robotsAllow(r, "/p/1"), robotsAllow(r, "/p/ok/1"), robotsAllow(r, "/cart")]).toEqual([false, true, true]);
    const any = "User-agent: *\nDisallow: /cart/\nAllow: /cart/help$\nDisallow: /*?ref=";
    expect([robotsAllow(any, "/cart/1"), robotsAllow(any, "/cart/help"), robotsAllow(any, "/cart/help/2"), robotsAllow(any, "/x?ref=1"), robotsAllow(any, "/x?a=1")])
      .toEqual([false, true, false, false, true]);
    expect([robotsAllow("User-agent: *\nDisallow: /", "/x"), robotsAllow("User-agent: *\nDisallow:", "/x"), robotsAllow("", "/x")]).toEqual([false, true, true]);
  });
});

describe("the polite reader", () => {
  const site = (pages: Record<string, Response | (() => Response)>) => {
    const asked: string[] = [];
    const get = (async (u: URL) => {
      asked.push(u.toString());
      const p = pages[u.toString()];
      return typeof p === "function" ? p() : p?.clone() ?? new Response("", { status: 404 });
    }) as unknown as typeof fetch;
    return { asked, read: politeReader(["bank.example"], "test", get) };
  };
  const to = (location: string) => () => new Response(null, { status: 302, headers: { location } });

  it("asks robots.txt once and keeps to it, also after a redirect", async () => {
    const s = site({
      "https://bank.example/robots.txt": new Response("User-agent: *\nDisallow: /private"), "https://bank.example/offers": new Response("hello"),
      "https://bank.example/moved": to("/offers"), "https://bank.example/trick": to("/private/x"),
    });
    expect(await s.read("https://bank.example/offers")).toBe("hello");
    expect(await s.read("https://bank.example/moved")).toBe("hello");
    await expect(s.read("https://bank.example/trick")).rejects.toThrow("robots.txt");
    expect(s.asked.filter((u) => u.endsWith("robots.txt"))).toHaveLength(1);
    expect(s.asked).not.toContain("https://bank.example/private/x");
  });

  it("reads only the named hosts over https", async () => {
    const s = site({ "https://bank.example/out": to("https://elsewhere.example/") });
    for (const u of ["https://elsewhere.example/", "http://bank.example/", "https://a@bank.example/", "https://bank.example:8443/", "https://bank.example/out"])
      await expect(s.read(u)).rejects.toThrow("Not a page");
    expect(s.asked.every((u) => u.startsWith("https://bank.example/"))).toBe(true);
  });

  it("reads nothing when robots.txt can't be reached, and stops at a page that is too large", async () => {
    const down = site({ "https://bank.example/robots.txt": () => new Response("", { status: 503 }), "https://bank.example/offers": new Response("hello") });
    await expect(down.read("https://bank.example/offers")).rejects.toThrow("robots.txt");
    const big = site({ "https://bank.example/big": () => new Response("x".repeat((4 << 20) + 1)) });
    await expect(big.read("https://bank.example/big")).rejects.toThrow("too large");
  });
});
