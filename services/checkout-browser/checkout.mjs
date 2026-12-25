// One purchase on a store's own card form. The page is found and read by the store's recipe, which the operator writes and
// tests; the form is filled by the web's own autofill names (HTML `autocomplete`), in the page or the payment frame.
// Nothing is paid unless the page shows exactly the approved total, and the pay button is pressed at most once.
//
// Outcomes: placed (with the store's order number when it shows one); refused (nothing was paid: the button was never
// pressed); declined; challenge (the bank wants its cardholder, and nobody answers for them); unknown (pressed, and the
// page never said how it ended: the card network knows). A refusal or a challenge says what the page `needs` from the
// person when it is a sign-in or a one-time code: this browser never fills, reads or asks for either.
import { signatureHeaders } from './signature.mjs';

export const LIMITS = { page: 25_000, total: 10_000, outcome: 60_000 };
const ORDER = /^[A-Za-z0-9#/_-]{3,64}$/;

// The state of an Indian PIN code by its first digits, only where those digits belong to one state.
const STATES = [[/^11/, 'Delhi'], [/^1[23]/, 'Haryana'], [/^1[45]/, 'Punjab'], [/^17/, 'Himachal Pradesh'], [/^2([0-3]|[578])/, 'Uttar Pradesh'], [/^3[0-4]/, 'Rajasthan'],
  [/^3([678]|9[0-5])/, 'Gujarat'], [/^4(0[0-24-9]|[1-4])/, 'Maharashtra'], [/^4[5-8]/, 'Madhya Pradesh'], [/^49/, 'Chhattisgarh'], [/^50/, 'Telangana'], [/^5[12]/, 'Andhra Pradesh'],
  [/^5[6-9]/, 'Karnataka'], [/^6(0[0-46-9]|[1-4])/, 'Tamil Nadu'], [/^6([79]|8[013-9])/, 'Kerala'], [/^7([012]|3[0-6]|4[0-3])/, 'West Bengal'], [/^7[567]/, 'Odisha'], [/^78/, 'Assam']];
export const stateOf = pin => STATES.find(([p]) => p.test(pin))?.[1] ?? null;

/** The one rupee amount in a text, in paise; null when there is none or more than one. */
export function rupees(text) {
  const found = [...String(text).matchAll(/(?:₹|\bINR|\bRs\.?)\s*(\d[\d,]*)(?:\.(\d{1,2}))?(?![\d.,]*\d)/gi)];
  if (found.length !== 1) return null;
  const minor = Number(found[0][1].replaceAll(',', '')) * 100 + Number((found[0][2] ?? '').padEnd(2, '0'));
  return Number.isSafeInteger(minor) ? minor : null;
}

export function cartUrl(recipe, values) {
  return recipe.cart.replace(/\{(product|coupon|bin|click|date|people|nights|account|amount)\}/g, (_, k) => encodeURIComponent(values[k] ?? ''));
}

class Refused extends Error {
  constructor(message, needs) { super(message); this.needs = needs; }
}
const PASSWORD = 'input[type="password"]', CODE = '[autocomplete~="one-time-code"]', CARD = '[autocomplete~="cc-number"], iframe';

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

    await page.locator([CARD, PASSWORD, CODE, recipe.guest].filter(Boolean).join(', ')).first().waitFor({ state: 'attached' });
    if (recipe.guest && await page.locator(recipe.guest).count() === 1) {
      await page.locator(recipe.guest).click();
      await page.locator([CARD, CODE].join(', ')).first().waitFor({ state: 'attached' });
    }
    await personOnly(page);
    const total = page.locator(recipe.total);
    if (recipe.codeField && job.coupon) await code(page, recipe, job.coupon, total, limits.total);
    await address(page, job.shipTo);
    await card(page, job.card, limits.total);
    let shown = null;
    for (const until = Date.now() + limits.total; Date.now() < until; await page.waitForTimeout(200)) {
      shown = await total.count() === 1 ? rupees(await total.innerText()) : null;
      if (shown === job.totalMinor) break;
    }
    if (shown !== job.totalMinor) throw new Refused(shown === null ? 'no total on the page' : `total ${shown}, approved ${job.totalMinor}`);

    const pay = page.locator(recipe.pay);
    if (await pay.count() !== 1 || !await pay.isEnabled()) throw new Refused('no one pay button');
    // a form the browser itself would hold back is never submitted: pressing it would leave the outcome open
    if (!await pay.evaluate(b => !b.form || b.form.noValidate || b.formNoValidate || b.form.checkValidity())) throw new Refused('the form asks for more than the agent knows');
    const ends = [['placed', recipe.done], ['challenge', recipe.bank], ['declined', recipe.failed]].filter(([, s]) => s);
    pressed = true;
    await pay.click({ noWaitAfter: true });
    for (const until = Date.now() + limits.outcome; Date.now() < until; await page.waitForTimeout(100)) {
      for (const [status, selector] of ends) {
        const at = page.locator(selector).first();
        if (!await at.isVisible().catch(() => false)) continue;
        if (status !== 'placed') return { status };
        const order = (await at.innerText()).trim();
        return ORDER.test(order) ? { status, storeOrderId: order } : { status };
      }
      if (await visible(page, CODE)) return { status: 'challenge', needs: 'one-time-code' };
    }
    return { status: 'unknown', reason: 'the page never said how it ended' };
  } catch (e) {
    return { status: pressed ? 'unknown' : 'refused', reason: e instanceof Refused ? e.message : e.name ?? 'error', ...(!pressed && e.needs && { needs: e.needs }) };
  } finally {
    await browser.close().catch(() => {});
  }
}

/** Whether the page or one of its frames shows such a field. */
async function visible(page, selector) {
  for (const f of page.frames()) if (await f.locator(selector).first().isVisible().catch(() => false)) return true;
  return false;
}

/** Stops where only the person can go on: a sign-in or a one-time code, with no card form beside it. */
async function personOnly(page) {
  if (await field(page, 'cc-number')) return;
  if (await visible(page, CODE)) throw new Refused('the store asks for a one-time code first', 'one-time-code');
  if (await visible(page, PASSWORD)) throw new Refused('the store sells to signed-in customers only', 'sign-in');
}

/** Types the discount code where the store has a field for it, and waits until the total has changed. */
async function code(page, recipe, value, total, wait) {
  const shown = () => total.innerText({ timeout: 1_000 }).catch(() => null), before = await shown();
  await page.locator(recipe.codeField).fill(value);
  await page.locator(recipe.codeApply).click();
  for (const until = Date.now() + wait; Date.now() < until; await page.waitForTimeout(100)) {
    const now = await shown();
    if (now !== null && now !== before) return page.waitForLoadState('domcontentloaded');
  }
  throw new Refused('the store took nothing off for the code');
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
  if (!await fill(page, 'name', to.name)) {
    const words = to.name.trim().split(/\s+/);
    await fill(page, 'given-name', words.slice(0, -1).join(' ') || words[0]);
    await fill(page, 'family-name', words.at(-1));
  }
  if (!await fill(page, 'street-address', to.line)) await fill(page, 'address-line1', to.line);
  await fill(page, 'address-level2', to.city);
  await fill(page, 'postal-code', to.pincode);
  if (await field(page, 'address-level1')) {
    const state = stateOf(to.pincode);
    if (!state) throw new Refused('the address doesn\'t say which state it is in');
    await fill(page, 'address-level1', state);
  }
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
