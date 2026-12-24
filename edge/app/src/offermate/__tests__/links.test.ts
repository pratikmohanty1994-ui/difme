import { describe, expect, it } from "vitest";
import { looksLikeLink, parseLink } from "../links";
import { STORES } from "../stores";

describe("pasted product links", () => {
  it("recognises the store from the host only", () => {
    const l = parseLink("https://www.amazon.in/Noise-Cancelling-Headphones-Black/dp/B0X1234?ref=x#reviews", STORES)!;
    expect(l.store).toBe("amazon");
    expect(l.title).toBe("Noise Cancelling Headphones Black");
    expect(l.url).not.toContain("#");
    expect(parseLink("www.flipkart.com/some-tv/p/itm1", STORES)?.store).toBe("flipkart");
    expect(parseLink("https://amzn.in/d/abc", STORES)?.store).toBe("amazon");
  });

  it("refuses anything that only looks like a store", () => {
    for (const bad of [
      "http://www.amazon.in/x", // not https
      "https://amazon.in.example.com/x", // store name as a subdomain of another site
      "https://notamazon.in/x",
      "https://user:pw@www.amazon.in/x",
      "https://www.amazon.in:8443/x",
      "https://example.com/?u=https://www.amazon.in/x",
      "javascript:alert(1)",
      "not a link",
    ]) expect(parseLink(bad, STORES), bad).toBeNull();
  });

  it("tells links from search words", () => {
    expect(looksLikeLink(" https://x")).toBe(true);
    expect(looksLikeLink("www.myntra.com")).toBe(true);
    expect(looksLikeLink("running shoes")).toBe(false);
  });
});
