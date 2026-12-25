import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import http from 'node:http';
import { after, before, test } from 'node:test';
import { chromium } from 'playwright-core';
import { buy, cartUrl, rupees, stateOf } from './checkout.mjs';
import { problem, service } from './server.mjs';
import { thumbprint } from './signature.mjs';

const { publicKey, privateKey } = crypto.generateKeyPairSync('ed25519');
const key = { kid: thumbprint(publicKey.export({ format: 'jwk' }).x), sign: async b => crypto.sign(null, b, privateKey) };
const executablePath = process.env.CHROMIUM ?? '/opt/pw-browsers/chromium';
const limits = { page: 5_000, total: 1_500, outcome: 2_500 };

const CARD = `<input autocomplete="cc-name" name="n"><input autocomplete="cc-number" name="number">
  <select autocomplete="cc-exp-month" name="m"><option value="1">01<option value="12">12</select>
  <select autocomplete="cc-exp-year" name="y"><option>2029<option>2030</select><input autocomplete="cc-csc" name="code">`;
const ADDRESS = `<input autocomplete="shipping name" name="to"><textarea autocomplete="shipping street-address" name="line"></textarea>
  <input autocomplete="address-level2" name="city"><input autocomplete="postal-code" name="pin"><input autocomplete="tel" name="tel">`;

let store, frames, evil, port, paid, evilHits, unsigned, otps;

function signedRight(req, body) {
  const m = /^sig1=(\((.*?)\);.*)$/.exec(req.headers['signature-input'] ?? '');
  if (!m) return false;
  const u = new URL(req.url, 'http://store.test:' + port);
  const v = { '@method': req.method, '@scheme': 'http', '@authority': req.headers.host, '@path': u.pathname, '@query': '?' + u.search.slice(1), 'content-digest': req.headers['content-digest'] };
  if (body.length && v['content-digest'] !== `sha-256=:${crypto.createHash('sha256').update(body).digest('base64')}:`) return false;
  const base = m[2].split(' ').map(n => `${n}: ${v[n.slice(1, -1)]}\n`).join('') + `"@signature-params": ${m[1]}`;
  return crypto.verify(null, Buffer.from(base), publicKey, Buffer.from(req.headers.signature.slice(6, -1), 'base64'));
}

before(async () => {
  paid = []; otps = []; evilHits = []; unsigned = [];
  const html = (res, body, status = 200) => res.writeHead(status, { 'content-type': 'text/html; charset=utf-8' }).end('<!doctype html>' + body);
  const read = async req => { const c = []; for await (const x of req) c.push(x); return Buffer.concat(c); };
  store = http.createServer(async (req, res) => {
    const body = await read(req), u = new URL(req.url, 'http://x'), how = u.searchParams.get('how') ?? '';
    if (!signedRight(req, body)) unsigned.push(req.url);
    if (u.pathname === '/otp') otps.push(req.url);
    if (u.pathname === '/pay') {
      const f = Object.fromEntries(new URLSearchParams(body.toString()));
      paid.push(f);
      if (f.how === 'silent') return html(res, '<p>Processing…</p>');
      if (f.how === 'otp') return html(res, '<form action="/otp"><input name="otp" autocomplete="one-time-code"><button id="pay">Confirm</button></form>');
      if (f.how === 'bank') return html(res, '<p id="bank">Your bank wants to check</p>');
      if (f.how === 'declined') return html(res, '<p id="failed">Declined</p>');
      return html(res, `<p>Thank you. Order <b id="order">${f.how === 'words' ? 'will be mailed to you soon' : 'OD-1234567'}</b></p>`);
    }
    if (how === 'wall') return html(res, '<form><input autocomplete="username" name="email"><input type="password" autocomplete="current-password"></form>');
    if (how === 'codefirst') return html(res, '<form><input autocomplete="one-time-code" name="otp"></form>');
    if (how === 'guest' && !u.searchParams.has('as')) return html(res, '<input type="password"><a id="guest" href="/cart?how=guest&as=guest">Go on as a guest</a>');
    if (how === 'code' || how === 'badcode') {
      const off = how === 'code' && u.searchParams.get('typed') === 'WEAR500';
      return html(res, `<form action="/cart"><input type="hidden" name="how" value="${how}"><input id="code" name="typed"><button id="apply">Apply</button></form><form method="post" action="/pay">
        <input autocomplete="shipping given-name" name="first" required><input autocomplete="family-name" name="last" required><input autocomplete="address-line1" name="line" required><input autocomplete="address-line2">
        <select autocomplete="address-level1" name="state" required><option value="">Choose<option value="KA">Karnataka<option value="MH">Maharashtra</select><input autocomplete="postal-code" name="pin">${CARD}
        <p id="total">${off ? '₹4,499.10' : '₹4,999.10'}</p><button id="pay">Pay</button></form>`);
    }
    if (how === 'redirect') return res.writeHead(302, { location: `http://evil.test:${port}/` }).end();
    if (how === 'blocked') return html(res, 'no', 403);
    if (how === 'frame') return html(res, `<p>Total <span id="total">₹4,499.10</span></p><iframe src="http://pay.test:${port}/card"></iframe>
      <button id="pay" onclick="frames[0].postMessage('pay','*')">Pay</button><p id="order" hidden></p><script>onmessage=e=>{const o=document.getElementById('order');o.textContent=e.data;o.hidden=false}</script>`);
    const total = { dear: '₹4,999.00', two: '₹4,999.00 ₹4,499.10' }[how] ?? '₹4,499.10';
    html(res, `<form method="post" action="/pay">${ADDRESS}${how === 'nocard' ? '' : CARD}${how === 'more' ? '<input name="gst" required>' : ''}<input type="hidden" name="how" value="${how}">
      <input type="hidden" name="q" value="${u.search.replaceAll('&', '&amp;')}"><p id="total">${how === 'late' ? '' : total}</p><button id="pay">Pay</button></form>
      <script>fetch('http://evil.test:${port}/x').catch(()=>{});${how === 'late' ? `setTimeout(()=>total.textContent='${total}',600)` : ''}</script>`);
  });
  frames = http.createServer((req, res) => html(res, `<form>${CARD}</form><script>onmessage=()=>parent.postMessage(document.forms[0].number.value==='4895370000000001'?'FR-77':'bad','*')</script>`));
  evil = http.createServer((req, res) => { evilHits.push(req.url); html(res, CARD); });
  for (const s of [store, frames, evil]) await new Promise(r => s.listen(0, '127.0.0.1', r));
  port = store.address().port;
});
after(() => { for (const s of [store, frames, evil]) { s.closeAllConnections(); s.close(); } });

const job = (how, over = {}) => ({
  reference: 'om-1', product: 'p 11', coupon: 'WEAR500', bin: '437551', totalMinor: 449_910,
  recipe: { cart: `http://store.test:${port}/cart?item={product}&code={coupon}&bin={bin}&how=${how}`, hosts: ['pay.test'], total: '#total', pay: '#pay', done: '#order', failed: '#failed', bank: '#bank' },
  shipTo: { name: 'Asha Rao', line: '12 MG Road', city: 'Pune', pincode: '411001', phone: '9800000001' },
  card: { name: 'Asha Rao', number: '4895370000000001', expMonth: '12', expYear: '2030', code: '123' }, ...over });
const go = j => buy(j, { chromium, key, executablePath, limits,
  resolve: [`MAP store.test 127.0.0.1:${port}`, `MAP pay.test 127.0.0.1:${frames.address().port}`] });

test('buys: address, card, exact total, signed requests, order number', async () => {
  assert.deepEqual(await go(job('')), { status: 'placed', storeOrderId: 'OD-1234567' });
  const f = paid.pop();
  assert.deepEqual([f.to, f.line, f.city, f.pin, f.tel], ['Asha Rao', '12 MG Road', 'Pune', '411001', '+919800000001']);
  assert.deepEqual([f.number, f.m, f.y, f.code], ['4895370000000001', '12', '2030', '123']);
  assert.equal(f.q, '?item=p%2011&code=WEAR500&bin=437551&how=');
  assert.deepEqual(unsigned, []);
});

test('a payment frame, a total that comes late, an order number that is none', async () => {
  const [frame, late, words] = await Promise.all([go(job('frame')), go(job('late')), go(job('words'))]);
  assert.deepEqual(frame, { status: 'placed', storeOrderId: 'FR-77' });
  assert.equal(late.status, 'placed');
  assert.deepEqual(words, { status: 'placed' });
});

test('nothing is paid unless the page asks exactly what was approved', async () => {
  const before = paid.length;
  for (const how of ['dear', 'two', 'nocard', 'blocked', 'redirect']) assert.equal((await go(job(how))).status, 'refused', how);
  assert.equal(paid.length, before);
});

test('a guest choice, a code field, names in two parts and a list of states', async () => {
  const recipe = { ...job('').recipe, guest: '#guest', codeField: '#code', codeApply: '#apply' };
  const at = how => ({ ...recipe, cart: `http://store.test:${port}/cart?item={product}&how=${how}` });
  assert.equal((await go(job('', { recipe: { ...at('guest'), codeField: undefined, codeApply: undefined } }))).status, 'placed');
  assert.equal((await go(job('', { recipe: at('code') }))).status, 'placed');
  const f = paid.at(-1);
  assert.deepEqual([f.first, f.last, f.line, f.state], ['Asha', 'Rao', '12 MG Road', 'MH']);
  const before = paid.length;
  assert.match((await go(job('', { recipe: at('badcode') }))).reason, /nothing off/);
  assert.match((await go(job('', { recipe: at('code'), shipTo: { ...job('').shipTo, pincode: '403001' } }))).reason, /which state/);
  assert.match((await go(job('more'))).reason, /asks for more/);
  assert.equal(paid.length, before);
});

test('a sign-in and a one-time code are the person\'s: never filled, never sent', async () => {
  const before = paid.length;
  const [wall, first, otp] = await Promise.all([go(job('wall')), go(job('codefirst')), go(job('otp'))]);
  assert.deepEqual([wall.status, wall.needs], ['refused', 'sign-in']);
  assert.deepEqual([first.status, first.needs], ['refused', 'one-time-code']);
  assert.deepEqual(otp, { status: 'challenge', needs: 'one-time-code' });
  assert.equal(paid.length, before + 1, 'pressed once');
  assert.deepEqual(otps, []);
});

test('how it ends after the button', async () => {
  const before = paid.length;
  const [bank, declined, silent] = await Promise.all([go(job('bank')), go(job('declined')), go(job('silent'))]);
  assert.equal(bank.status, 'challenge');
  assert.equal(declined.status, 'declined');
  assert.equal(silent.status, 'unknown');
  assert.equal(paid.length, before + 3, 'pressed once each');
  assert.deepEqual(evilHits, [], 'no other host is ever reached');
});

test('amounts', () => {
  assert.equal(rupees('Total: ₹ 1,24,999'), 12_499_900);
  assert.equal(rupees('Pay INR 4499.1'), 449_910);
  assert.equal(rupees('Rs. 25.00'), 2_500);
  for (const t of ['', '4,499.10', '$25.00', '₹10 ₹20', '₹1.234.567']) assert.equal(rupees(t), null, t);
  assert.deepEqual(['411001', '560001', '403001', '396210', '248001', '737101'].map(stateOf), ['Maharashtra', 'Karnataka', null, null, null, null]);
  assert.equal(cartUrl({ cart: 'https://a/{product}?d={date}&n={people}&no={account}&rs={amount}' }, { product: 'p', date: '2026-12-26', people: 2, account: 'A&B', amount: '64000.5' }), 'https://a/p?d=2026-12-26&n=2&no=A%26B&rs=64000.5');
  assert.equal(cartUrl({ cart: 'https://a/{product}?c={coupon}' }, { product: 'a/b?c' }), 'https://a/a%2Fb%3Fc?c=');
});

test('a reference is bought once and never logged with what it carries', async () => {
  const runs = [], lines = [], ends = [];
  const s = service(j => { runs.push(j.reference); return new Promise(r => ends.push(r)); }, { parallel: 1, log: l => lines.push(l) });
  await new Promise(r => s.listen(0, '127.0.0.1', r));
  const at = `http://127.0.0.1:${s.address().port}/v1/checkouts`;
  const post = b => fetch(at, { method: 'POST', body: JSON.stringify(b) });
  try {
    assert.equal((await post(job(''))).status, 202);
    assert.equal((await post(job(''))).status, 202);
    assert.equal((await post({ ...job(''), reference: 'om-2' })).status, 202);
    assert.deepEqual(runs, ['om-1'], 'one at a time here');
    assert.deepEqual(await (await fetch(at + '/om-1')).json(), { status: 'running' });
    ends[0]({ status: 'placed', storeOrderId: 'A-1' });
    await new Promise(r => setTimeout(r, 20));
    assert.deepEqual(await (await fetch(at + '/om-1')).json(), { status: 'placed', storeOrderId: 'A-1' });
    assert.deepEqual(await (await post(job(''))).json(), { status: 'placed', storeOrderId: 'A-1' });
    assert.deepEqual(runs, ['om-1', 'om-2']);
    assert.equal((await fetch(at + '/om-9')).status, 404);
    assert.equal((await post({ ...job(''), reference: 'om-3', totalMinor: 0 })).status, 400);
    assert.ok(lines.length === 1 && !/4895|Asha|411001|"123"/.test(lines[0]), lines[0]);
  } finally { s.closeAllConnections(); s.close(); }
});

test('what a job must be', () => {
  assert.equal(problem(job('')), null);
  assert.equal(problem(job('', { recipe: { ...job('').recipe, codeField: '#c' } })), 'recipe', 'a code field needs its button');
  assert.equal(problem(job('', { click: 'x' })), 'product');
  const bad = { reference: { reference: 'a b' }, recipe: { recipe: { ...job('').recipe, cart: 'file:///etc/passwd' } }, card: { card: { ...job('').card, code: '12a' } },
    shipTo: { shipTo: {} }, product: { bin: '12' }, totalMinor: { totalMinor: 1.5 } };
  for (const [k, over] of Object.entries(bad)) assert.equal(problem(job('', over)), k);
});
