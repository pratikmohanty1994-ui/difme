// Reads public pages from Node under the rules the app's shell keeps (src-tauri/src/page.rs): only named hosts, only what
// robots.txt allows (RFC 9309), a truthful User-Agent, no cookies, and limits on size and redirects. Used by the build
// (scripts/bank-offers.mjs) and the offer feed (scripts/offer-feed.mjs).
import type { Read } from "./offers";

const AGENT = "offermate", MAX_PAGE = 4 << 20, MAX_ROBOTS = 512 << 10, MAX_HOPS = 5;

/** A robots.txt path pattern: a prefix, where `*` is anything and a final `$` is the end. */
function matches(pattern: string, path: string): boolean {
  const toEnd = pattern.endsWith("$"), [first, ...parts] = (toEnd ? pattern.slice(0, -1) : pattern).split("*");
  if (!path.startsWith(first)) return false;
  let rest = path.slice(first.length);
  for (const [i, part] of parts.entries()) {
    if (toEnd && i === parts.length - 1) return rest.endsWith(part);
    const at = rest.indexOf(part);
    if (at < 0) return false;
    rest = rest.slice(at + part.length);
  }
  return !toEnd || rest === "";
}

/** Whether `robots` lets OfferMate fetch `path`: its own groups if any, else the `*` ones; the longest rule wins, allow on a tie. */
export function robotsAllow(robots: string, path: string): boolean {
  const own: [boolean, string][] = [], any: [boolean, string][] = [];
  let hasOwn = false, inOwn = false, inAny = false, inAgents = false;
  for (const raw of robots.split(/\r?\n/)) {
    const m = /^\s*([\w-]+)\s*:\s*(.*?)\s*$/.exec(raw.split("#")[0]);
    if (!m) continue;
    const key = m[1].toLowerCase(), value = m[2];
    if (key === "user-agent") {
      if (!inAgents) inOwn = inAny = false;
      inAgents = true;
      inOwn ||= value.toLowerCase() === AGENT;
      inAny ||= value === "*";
      hasOwn ||= inOwn;
    } else if (key === "allow" || key === "disallow") {
      inAgents = false;
      if (value && inOwn) own.push([key === "allow", value]);
      if (value && inAny) any.push([key === "allow", value]);
    }
  }
  const best = (hasOwn ? own : any).filter(([, p]) => matches(p, path)).sort((a, b) => b[1].length - a[1].length || Number(b[0]) - Number(a[0]))[0];
  return best?.[0] ?? true;
}

async function body(r: Response, max: number): Promise<string> {
  const chunks: Uint8Array[] = [];
  let size = 0;
  const reader = r.body?.getReader();
  for (let c = await reader?.read(); c && !c.done; c = await reader!.read()) {
    if ((size += c.value.length) > max) {
      await reader!.cancel();
      throw new Error("The page is too large.");
    }
    chunks.push(c.value);
  }
  const all = new Uint8Array(size);
  let at = 0;
  for (const c of chunks) {
    all.set(c, at);
    at += c.length;
  }
  return new TextDecoder().decode(all);
}

/** A reader for one round: each host's robots.txt is asked once. `hosts`: exactly the hosts it may read. */
export function politeReader(hosts: string[], userAgent: string, get: typeof fetch = fetch): Read {
  const robots = new Map<string, Promise<string>>();
  const fetchOnce = (url: URL) => get(url, { redirect: "manual", headers: { "User-Agent": userAgent, Accept: "text/html" }, signal: AbortSignal.timeout(30_000) });
  const rules = async (origin: string): Promise<string> => {
    let url = new URL("/robots.txt", origin);
    for (let hop = 0; hop <= MAX_HOPS; hop++) {
      const r = await fetchOnce(url), to = r.headers.get("location");
      if (r.ok) return body(r, MAX_ROBOTS);
      await r.body?.cancel();
      if (r.status >= 300 && r.status < 400 && to) url = allowed(new URL(to, url));
      else if (r.status >= 400 && r.status < 500) return "";                 // RFC 9309 §2.3.1.3: no robots.txt, no restriction
      else break;                                                            // §2.3.1.4: unreachable, everything is disallowed
    }
    throw new Error("robots.txt couldn't be read.");
  };
  const allowed = (url: URL): URL => {
    if (url.protocol !== "https:" || url.username || url.password || url.port || !hosts.includes(url.hostname)) throw new Error("Not a page this may read.");
    return url;
  };
  return async (link) => {
    let url = allowed(new URL(link));
    for (let hop = 0; hop <= MAX_HOPS; hop++) {
      if (!robots.has(url.origin)) robots.set(url.origin, rules(url.origin));
      if (!robotsAllow(await robots.get(url.origin)!, url.pathname + url.search)) throw new Error("robots.txt doesn't allow this page.");
      const r = await fetchOnce(url), to = r.headers.get("location");
      if (r.ok) return body(r, MAX_PAGE);
      await r.body?.cancel();
      if (r.status < 300 || r.status >= 400 || !to) throw new Error(`HTTP ${r.status}`);
      url = allowed(new URL(to, url));
    }
    throw new Error("Too many redirects.");
  };
}
