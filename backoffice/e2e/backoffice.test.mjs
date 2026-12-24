// The built back office in a real browser (ADR-014): sign-in, every part a team sees, the payment-file screen. Files are
// served under the edge's paths (gateway-config/routes.yaml); Keycloak, the flags and the APIs are stand-ins.
// pnpm build && pnpm e2e      CHROMIUM=<path> picks the browser; ONLY_BUILT=1 leaves out parts that are not built
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { extname, join, normalize } from 'node:path';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright-core';

const APPS = fileURLToPath(new URL('../apps/', import.meta.url));
const TYPES = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json', '.svg': 'image/svg+xml', '.woff2': 'font/woff2' };
const dist = (app) => join(APPS, app, app === 'analytics' ? 'dist/browser' : 'dist');
const config = JSON.parse(await readFile(join(dist('shell'), 'config.json'), 'utf8'));
const b64 = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
const FILE = { fileId: 'f1', name: 'march.csv', format: 'csv', sizeBytes: 9, status: 'VALIDATED', uploadedBy: 'asha', uploadedAt: '2026-12-24T10:00:00Z', decidedBy: null, decidedAt: null,
  valid: 2, rejected: 1, totals: '{"INR":235100}', accepted: null, refused: null, error: null };
const OPENING = { applicationId: 'c-1', path: 'FULL_KYC_VCIP', status: 'AWAITING_VCIP', holderName: 'Priya Sharma', startedAt: '2026-12-24T10:00:00Z', esigned: true, waitingFor: 'vcip' };
let browser, server, origin;

before(async () => {
  server = createServer(async (req, res) => {
    const path = normalize(decodeURIComponent(new URL(req.url, 'http://x').pathname));
    const m = path.match(/^\/remotes\/([a-z-]+)(\/.*)$/);
    const [app, file] = m ? [m[1], m[2]] : ['shell', path];
    const body = await readFile(join(dist(app), file === '/' ? 'index.html' : file)).catch(() => null);
    res.writeHead(body ? 200 : 404, { 'Content-Type': TYPES[extname(file)] ?? 'text/html' }).end(body ?? '');
  }).listen(0, '127.0.0.1');
  await new Promise((r) => server.once('listening', r));
  origin = `http://localhost:${server.address().port}`;
  browser = await chromium.launch(process.env.CHROMIUM ? { executablePath: process.env.CHROMIUM } : {});
});
after(async () => { await browser?.close(); server?.close(); });

/** The back office opened by a member of the groups; `seen` collects API calls and page errors. */
async function open(user, groups, { flags = true, broken, width = 1280 } = {}) {
  const context = await browser.newContext({ viewport: { width, height: 800 } });
  const page = await context.newPage();
  const seen = { calls: [], errors: [] };
  page.on('pageerror', (e) => seen.errors.push(String(e)));
  const json = (route, body, status = 200) => route.fulfill({ status, contentType: 'application/json', headers: { 'Access-Control-Allow-Origin': '*' }, body: JSON.stringify(body) });
  const id = config.oidc.authority;
  await context.route(`${id}/**`, (route) => {
    const url = new URL(route.request().url());
    if (url.pathname.endsWith('/openid-configuration')) return json(route, { issuer: id, authorization_endpoint: `${id}/auth`, token_endpoint: `${id}/token`, end_session_endpoint: `${id}/logout`, jwks_uri: `${id}/certs` });
    if (url.pathname.endsWith('/auth')) {
      assert.equal(url.searchParams.get('code_challenge_method'), 'S256');
      const back = `${url.searchParams.get('redirect_uri')}?code=c&state=${url.searchParams.get('state')}`;
      return route.fulfill({ contentType: 'text/html', body: `<script>location.replace(${JSON.stringify(back)})</script>` });
    }
    const now = Math.floor(Date.now() / 1000);
    const token = `${b64({ alg: 'none' })}.${b64({ iss: id, sub: 'u1', aud: config.oidc.clientId, iat: now, exp: now + 900, preferred_username: user, groups: groups.map((g) => `/${g}`) })}.x`;
    return json(route, { access_token: 'the-token', id_token: token, token_type: 'Bearer', expires_in: 900 });
  });
  await context.route(`${origin}/api/**`, async (route) => {
    const r = route.request(), { pathname } = new URL(r.url());
    if (pathname.startsWith('/api/flags/')) {
      return flags ? json(route, { flags: config.remotes.filter((x) => x.flag).map((x) => ({ key: x.flag, value: true, reason: 'STATIC', variant: 'on' })) }) : json(route, {}, 503);
    }
    seen.calls.push({ method: r.method(), path: pathname, auth: await r.headerValue('authorization'), body: r.postData() });
    if (pathname === '/api/process/v1/bulk/files') return json(route, [FILE]);
    if (r.method() === 'POST') return json(route, {});
    if (pathname === '/api/exchange/orders') return json(route, { orders: [], totals: {} });
    return json(route, [], 404);
  });
  let waiting = true, reported = true;
  await context.route(new RegExp(`^${origin}/v1/(exchange|operator)/`), async (route) => {
    const r = route.request(), { pathname } = new URL(r.url());
    seen.calls.push({ method: r.method(), path: pathname, auth: await r.headerValue('authorization'), body: r.postData() });
    if (r.method() === 'POST') { reported = false; return json(route, {}); }
    if (pathname.endsWith('/reported')) return json(route, { orders: reported ? [{ order_id: 'o-1', seller_name: 'Books', state: 'DELIVERED', amount_minor: 200_000, refunded_minor: 0, currency: 'INR', tracking: 'T1', reported: 'a page is missing' }] : [] });
    return json(route, { stores: [], offers: [], products: [], coupons: [], sample: true });
  });
  await context.route(`${origin}/v1/kyc/**`, async (route) => {
    const r = route.request(), { pathname } = new URL(r.url());
    seen.calls.push({ method: r.method(), path: pathname, key: await r.headerValue('idempotency-key'), body: r.postData() });
    if (r.method() === 'POST') { waiting = false; return route.fulfill({ status: 202, body: '' }); }
    if (pathname.endsWith('/applications')) return json(route, { items: waiting ? [OPENING] : [], more: false });
    return json(route, { path: OPENING.path, status: OPENING.status, esigned: true, vcipDone: false, addressConfirmed: false, reason: '' });
  });
  if (broken) await context.route(`${origin}/remotes/${broken}/**`, (route) => route.fulfill({ status: 503, body: '' }));
  await page.goto(origin);
  await page.getByRole('heading', { name: 'DIFME' }).waitFor({ timeout: 15_000 }).catch(async () => assert.fail(`did not open: ${await page.locator('body').innerText()} ${seen.errors}`));
  await page.getByText(user, { exact: true }).waitFor();
  return { page, seen, close: () => context.close() };
}

test('each team sees its own parts, and every part opens', async () => {
  for (const groups of [['ops'], ['compliance'], ['kyc-officers'], ['process-designers'], ['collections'], []]) {
    const { page, seen, close } = await open('ravi', groups);
    const mine = config.remotes.filter((r) => r.groups.some((g) => groups.includes(g)));
    assert.deepEqual(await page.locator('nav li').allInnerTexts(), mine.map((r) => r.label));
    for (const r of mine) {
      if (process.env.ONLY_BUILT && !existsSync(dist(r.remote ?? r.id))) continue;
      await page.getByRole('button', { name: r.label, exact: true }).click();
      await page.waitForFunction(() => { const m = document.querySelector('main'); return m.innerHTML.length > 60 && !/^Loading .*…$/.test(m.innerText.trim()); }, null, { timeout: 20_000 })
        .catch(async () => assert.fail(`${r.label} stays empty: ${await page.locator('main').innerHTML()} ${seen.errors}`));
      assert.ok(!/could not be opened/.test(await page.locator('main').innerText()), `${r.label} could not be opened: ${seen.errors}`);
      assert.ok(await page.getByRole('heading', { name: 'DIFME' }).isVisible(), `${r.label} took the page down: ${seen.errors}`);
    }
    assert.deepEqual(seen.errors, []);
    await close();
  }
});

test('a reported order is decided by a person, with a reason and a second look', async () => {
  const { page, seen, close } = await open('ravi', ['ops']);
  await page.getByRole('button', { name: 'Decisions & stores', exact: true }).click();
  await page.getByText('No return is waiting.').waitFor();
  await page.getByRole('tab', { name: 'Reported orders' }).click();
  await page.getByText('a page is missing').waitFor();
  assert.ok(await page.getByRole('button', { name: 'Give everything back' }).isDisabled(), 'decided without a reason');
  await page.getByLabel('Why (kept with the order)').fill("the customer's photo shows it");
  await page.getByLabel('Part of it, in INR').fill('150.50');
  await page.getByRole('button', { name: 'Give this back' }).click();
  await page.getByText('Give back ₹150.50?').waitFor();
  assert.ok(!seen.calls.some((c) => c.method === 'POST'));
  await page.getByRole('button', { name: 'Yes, it is final' }).click();
  await page.getByText('No report is waiting.').waitFor();
  assert.deepEqual(seen.calls.find((c) => c.method === 'POST'), { method: 'POST', path: '/v1/operator/commerce/orders/o-1/resolve', auth: 'Bearer the-token',
    body: '{"refund_minor":15050,"reason":"the customer\'s photo shows it"}' });
  assert.deepEqual(seen.errors, []);
  await close();
});

test('a payment file is released after a second look', async () => {
  const { page, seen, close } = await open('ravi', ['settlements']);
  await page.getByRole('tab', { name: 'Payment files' }).click();
  await page.getByRole('button', { name: 'Release' }).click();
  await page.getByText('Pay 2 records, ₹2,351.00?').waitFor();
  assert.ok(!seen.calls.some((c) => c.method === 'POST'));
  await page.getByRole('button', { name: 'Yes, pay them' }).click();
  await page.waitForFunction(() => !document.body.innerText.includes('Yes, pay them'));
  const post = seen.calls.find((c) => c.method === 'POST');
  assert.deepEqual(post, { method: 'POST', path: '/api/process/v1/bulk/files/f1/decision', auth: 'Bearer the-token', body: '{"decision":"RELEASE"}' });
  // the file itself goes up as it is
  await page.getByLabel('Payment file').setInputFiles({ name: 'april.csv', mimeType: 'text/csv', buffer: Buffer.from('a,b\n1,2\n') });
  await page.waitForFunction(() => !document.body.innerText.includes('Uploading'));
  assert.equal(seen.calls.findLast((c) => c.method === 'POST').body, 'a,b\n1,2\n');
  await close();
});

test('an officer decides an account opening', async () => {
  const { page, seen, close } = await open('asha', ['kyc-officers']);
  await page.getByRole('button', { name: "Open Priya Sharma's application" }).click();
  await page.getByText('Signed by the customer').waitFor();
  const approve = page.getByRole('button', { name: 'Approve the video call' });
  assert.ok(await approve.isDisabled(), 'the day the identity data was obtained comes first');
  assert.ok(await page.getByRole('button', { name: 'Not approved' }).isDisabled(), 'a refusal needs a note');
  await page.getByLabel(/was obtained on/).fill('2026-12-24');
  await approve.click();
  await page.getByText('Video call approved (c-1)').waitFor();
  await page.getByText('No application waits for an officer.').waitFor();
  const post = seen.calls.find((c) => c.method === 'POST');
  assert.equal(post.path, '/v1/kyc/applications/c-1/vcip');
  assert.match(post.key, /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
  assert.deepEqual(JSON.parse(post.body), { approved: true, note: '', identityObtainedOn: '2026-12-24' });
  assert.deepEqual(seen.errors, []);
  await close();
});

test('without the flag service the back office still opens', async () => {
  const { page, close } = await open('ravi', ['ops'], { flags: false });
  assert.deepEqual(await page.locator('nav li').allInnerTexts(), config.remotes.filter((r) => !r.flag && r.groups.includes('ops')).map((r) => r.label));
  await close();
});

test('a part that is down leaves the others working', async () => {
  for (const [broken, group] of [['settlements', 'ops'], ['compliance', 'compliance'], ['analytics', 'ops']]) {
    const { page, close } = await open('ravi', [group], { broken });
    const down = config.remotes.find((r) => r.id === broken), other = config.remotes.find((r) => r.id === (group === 'ops' ? 'cards' : 'process-studio'));
    await page.getByRole('button', { name: down.label, exact: true }).click();
    await page.getByRole('alert').getByText(`${down.label} could not be opened`).waitFor({ timeout: 20_000 });
    await page.getByRole('button', { name: other.label, exact: true }).click();
    await page.waitForFunction(() => { const t = document.querySelector('main').innerText; return t.trim() && !/could not be opened|^Loading/.test(t); });
    await close();
  }
});

test('styled, and nothing runs off the screen', async () => {
  const { page, close } = await open('ravi', ['settlements']);
  await page.getByRole('tab', { name: 'Payment files' }).click();
  await page.getByText('march.csv').waitFor();
  const [nav, main, over] = await page.evaluate(() => [document.querySelector('nav').getBoundingClientRect(), document.querySelector('main').getBoundingClientRect(), document.documentElement.scrollWidth - innerWidth].map((x) => (x.toJSON ? x.toJSON() : x)));
  assert.equal(nav.width, 240);
  assert.equal(main.left, 240);
  assert.ok(over <= 0, `${over} px too wide`);
  if (process.env.SHOT) await page.screenshot({ path: process.env.SHOT });
  await close();
});
