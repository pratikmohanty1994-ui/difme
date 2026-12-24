// One purchase on a store's own card form. The page is found and read by the store's recipe, which the operator writes and
// tests; the form is filled by the web's own autofill names (HTML `autocomplete`), in the page or the payment frame.
// Nothing is paid unless the page shows exactly the approved total, and the pay button is pressed at most once.
//
// Outcomes: placed (with the store's order number when it shows one); refused (nothing was paid: the button was never
// pressed); declined; challenge (the bank wants its cardholder, and nobody answers for them); unknown (pressed, and the
// page never said how it ended: the card network knows).
import { signatureHeaders } from './signature.mjs';

export const LIMITS = { page: 25_000, total: 10_000, outcome: 60_000 };
const ORDER = /^[A-Za-z0-9#/_-]{3,64}$/;

/** The one rupee amount in a text, in paise; null when there is none or more than one. */
export function rupees(text) {
  const found = [...String(text).matchAll(/(?:₹|\bINR|\bRs\.?)\s*(\d[\d,]*)(?:\.(\d{1,2}))?(?![\d.,]*\d)/gi)];
  if (found.length !== 1) return null;
  const minor = Number(found[0][1].replaceAll(',', '')) * 100 + Number((found[0][2] ?? '').padEnd(2, '0'));
  return Number.isSafeInteger(minor) ? minor : null;
}

export function cartUrl(recipe, values) {
  return recipe.cart.replace(/\{(product|coupon|bin)\}/g, (_, k) => encodeURIComponent(values[k] ?? ''));
}

class Refused extends Error {}

export async function buy(job, { chromium, key, executablePath, resolve = [], limits = LIMITS }) {
  const { recipe } = job, url = cartUrl(recipe, job), cart = new URL(url);
  const hosts = [...new Set([cart.hostname, ...(recipe.hosts ?? [])])];
  // the browser can look up the store's hosts and nothing else, so no redirect or script can carry the card elsewhere
  const mapped = resolve.map(r => r.split(' ')[1]);
  const rules = [...resolve, 'MAP * ~NOTFOUND', ...hosts.filter(h => !mapped.includes(h)).map(h => `EXCLUDE ${h}`)];
  const browser = await chromium.launch({ executablePath, args: [`--host-resolver-rules=${rules.join(', ')}`, '--no-proxy-server', '--disable-dev-shm-usage'] });
  let pressed = false;
  try {
    const context = await browser.newContext({ locale: 'en-IN', serviceWorkers: 'block', acceptDownloads: false });
    context.setDefaultTimeout(limits.page);
    await context.routeWebSocket(/.*/, ws => ws.close());
    await context.route('**/*', async route => {
      const q = route.request(), to = new URL(q.url());
      if (!hosts.includes(to.hostname) || to.protocol !== cart.protocol || ['image', 'media', 'font'].includes(q.resourceType())) return route.abort();
      if (to.host !== cart.host) return route.continue();
      try {
        await route.continue({ headers: { ...q.headers(), ...await signatureHeaders(key, q.method(), q.url(), q.postDataBuffer()) } });
      } catch {
        await route.abort().catch(() => {});
      }
    });
    const page = await context.newPage();
    const answer = await page.goto(url, { waitUntil: 'domcontentloaded' });
    if (!answer?.ok()) throw new Refused(`the store answered HTTP ${answer?.status()}`);

    await page.locator('[autocomplete~="cc-number"], iframe').first().waitFor({ state: 'attached' });
    await address(page, job.shipTo);
    await card(page, job.card, limits.total);
    const total = page.locator(recipe.total);
    let shown = null;
    for (const until = Date.now() + limits.total; Date.now() < until; await page.waitForTimeout(200)) {
      shown = await total.count() === 1 ? rupees(await total.innerText()) : null;
      if (shown === job.totalMinor) break;
    }
    if (shown !== job.totalMinor) throw new Refused(shown === null ? 'no total on the page' : `total ${shown}, approved ${job.totalMinor}`);

    const pay = page.locator(recipe.pay);
    if (await pay.count() !== 1 || !await pay.isEnabled()) throw new Refused('no one pay button');
    const ends = [['placed', recipe.done], ['challenge', recipe.bank], ['declined', recipe.failed]].filter(([, s]) => s);
    pressed = true;
    await pay.click({ noWaitAfter: true });
    await page.locator(ends.map(([, s]) => s).join(', ')).first().waitFor({ state: 'visible', timeout: limits.outcome });
    for (const [status, selector] of ends) {
      const at = page.locator(selector).first();
      if (!await at.isVisible()) continue;
      if (status !== 'placed') return { status };
      const order = (await at.innerText()).trim();
      return ORDER.test(order) ? { status, storeOrderId: order } : { status };
    }
    return { status: 'unknown', reason: 'the page moved on' };
  } catch (e) {
    return { status: pressed ? 'unknown' : 'refused', reason: e instanceof Refused ? e.message : e.name ?? 'error' };
  } finally {
    await browser.close().catch(() => {});
  }
}

/** The field for an autofill name, in the page or one of its frames; null when there is none. */
async function field(page, name) {
  for (const f of page.frames()) {
    const at = f.locator(`:is(input, select, textarea)[autocomplete~="${name}"]`).first();
    if (await at.count().catch(() => 0)) return at;
  }
  return null;
}

/** Fills a field by its autofill name; a list takes the first of `values` it offers. False when there is no such field. */
async function fill(page, name, ...values) {
  const at = await field(page, name);
  if (!at) return false;
  if (await at.evaluate(e => e.tagName) !== 'SELECT') {
    await at.fill(values[0]);
    return true;
  }
  const offered = await at.evaluate(e => [...e.options].map(o => [o.value, o.label.trim()]));
  const pick = values.map(v => offered.find(o => o.includes(v))).find(Boolean);
  if (!pick) throw new Refused(`${name}: not in the store's list`);
  await at.selectOption(pick[0]);
  return true;
}

async function address(page, to) {
  await fill(page, 'name', to.name);
  if (!await fill(page, 'street-address', to.line)) await fill(page, 'address-line1', to.line);
  await fill(page, 'address-level2', to.city);
  await fill(page, 'postal-code', to.pincode);
  await fill(page, 'country', 'IN', 'India');
  if (!await fill(page, 'tel', '+91' + to.phone)) await fill(page, 'tel-national', to.phone);
}

async function card(page, c, wait) {
  // a payment frame loads after the page
  for (const until = Date.now() + wait; !await field(page, 'cc-number') && Date.now() < until;) await page.waitForTimeout(200);
  const short = c.expYear.slice(-2), month = String(Number(c.expMonth));
  await fill(page, 'cc-name', c.name);
  const number = await fill(page, 'cc-number', c.number);
  const expiry = await fill(page, 'cc-exp', `${c.expMonth}/${short}`)
    || await fill(page, 'cc-exp-month', c.expMonth, month) && await fill(page, 'cc-exp-year', c.expYear, short);
  if (!number || !expiry || !await fill(page, 'cc-csc', c.code)) throw new Refused('no card form');
}
