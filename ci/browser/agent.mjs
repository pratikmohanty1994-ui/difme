// A browser-driving AI agent (ADR-030 step 6): real Chromium buying on a merchant's card form with an agentic
// credential (network token, its expiry, the one-time 3-digit code from the agent's PSP), every request to the
// merchant signed with RFC 9421 / Web Bot Auth (tag agent-browser-auth) with this agent's own Ed25519 key, which it
// registers in the card network's agent registry first (SCHEME_URL).
// Input: one JSON line {agentId, url, card: {number, exp_month, exp_year, cvc, name}}; output: one JSON line.
import { chromium } from 'playwright';
import crypto from 'node:crypto';
import readline from 'node:readline';

const hosts = process.argv.filter((a, i) => process.argv[i - 1] === '--host');
const args = hosts.length ? ['--host-resolver-rules=' + hosts.map(h => 'MAP ' + h.replace('=', ' ')).join(',')] : [];
const rl = readline.createInterface({ input: process.stdin });
const job = JSON.parse((await rl[Symbol.asyncIterator]().next()).value);

const { publicKey, privateKey } = crypto.generateKeyPairSync('ed25519');
const spki = publicKey.export({ type: 'spki', format: 'der' });
const raw = spki.subarray(spki.length - 32);
const b64u = b => Buffer.from(b).toString('base64url');
const kid = b64u(crypto.createHash('sha256').update(`{"crv":"Ed25519","kty":"OKP","x":"${b64u(raw)}"}`).digest());
const reg = await fetch(process.env.SCHEME_URL + '/vars/v1/agents', { method: 'POST', headers: { 'content-type': 'application/json' },
  body: JSON.stringify({ agentId: job.agentId, keyId: 'browser-' + kid.slice(0, 8), alg: 'Ed25519', publicKey: spki.toString('base64') }) });

const target = new URL(job.url);
let signed = 0;
const browser = await chromium.launch({ args });
const page = await browser.newPage();
await page.route(u => u.host === target.host, async route => {
  // DIFME's RFC 9421 profile (services/scheme-sim/internal/webbotauth): @method @scheme @authority @path @query,
  // content-digest for a body, 60 s, keyid = thumbprint, a fresh nonce
  const req = route.request(), u = new URL(req.url());
  const now = Math.floor(Date.now() / 1000);
  const comps = ['@method', '@scheme', '@authority', '@path', '@query'];
  const vals = { '@method': req.method().toUpperCase(), '@scheme': u.protocol.replace(':', ''), '@authority': u.host.toLowerCase(),
    '@path': u.pathname, '@query': '?' + u.search.replace(/^\?/, '') };
  const extra = {};
  const body = req.postDataBuffer();
  if (body && body.length) {
    extra['content-digest'] = 'sha-256=:' + crypto.createHash('sha256').update(body).digest('base64') + ':';
    comps.push('content-digest');
    vals['content-digest'] = extra['content-digest'];
  }
  const list = comps.map(c => `"${c}"`).join(' ');
  const params = `;created=${now};expires=${now + 60};keyid="${kid}";alg="ed25519";nonce="${crypto.randomBytes(12).toString('hex')}";tag="agent-browser-auth"`;
  const base = comps.map(c => `"${c}": ${vals[c]}`).join('\n') + `\n"@signature-params": (${list})${params}`;
  const sig = crypto.sign(null, Buffer.from(base), privateKey).toString('base64');
  signed++;
  await route.continue({ headers: { ...req.headers(), ...extra, 'signature-input': `sig1=(${list})${params}`, signature: `sig1=:${sig}:` } });
});
let out;
try {
  const resp = await page.goto(job.url, { waitUntil: 'domcontentloaded' });
  if (!(await page.locator('input[name=number]').count())) throw new Error(`no card form (HTTP ${resp && resp.status()}): ${(await page.innerText('body')).slice(0, 200)}`);
  const c = job.card;
  await page.fill('input[name=name]', c.name || 'Agent Buyer');
  await page.fill('input[name=number]', c.number);
  await page.fill('input[name=exp_month]', c.exp_month);
  await page.fill('input[name=exp_year]', c.exp_year);
  await page.fill('input[name=cvc]', c.cvc);
  await Promise.all([page.waitForNavigation({ waitUntil: 'domcontentloaded' }), page.click('#pay')]);
  out = await page.evaluate(() => { const r = document.getElementById('result'); return r ? { status: r.dataset.status, text: r.textContent } : { status: 'error', text: document.body.innerText.slice(0, 200) }; });
} catch (e) { out = { status: 'error', text: String(e).slice(0, 300) }; }
console.log(JSON.stringify({ ...out, keyRegistered: reg.status, signedRequests: signed }));
await browser.close();
