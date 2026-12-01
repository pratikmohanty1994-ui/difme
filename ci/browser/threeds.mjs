// The cardholder's browser for 3-D Secure (ADR-027): real Chromium, real WebAuthn / Secure Payment Confirmation, a CDP
// virtual authenticator for the passkey store and SPC's transaction dialog auto-accepted (CDP Page.setSPCTransactionMode).
// Reads JSON commands, one per line, and prints one JSON line each:
//   {"op":"enrol","url":...}                       the issuer's passkey enrolment page: click, wait for the result
//   {"op":"open","url":...}                        the merchant checkout: wait for the ACS challenge in its iframe; answers ui
//   {"op":"act","action":"passkey"|"oob"|"otp","otp":"123456"}   answer the open challenge; wait for the bank's answer
// Hosts: --host name=ip (port-forwards); CONSENT_ORIGINS: those http origins are treated as secure.
import { chromium } from 'playwright';
import readline from 'node:readline';

const hosts = process.argv.filter((a, i) => process.argv[i - 1] === '--host');
const origins = (process.env.CONSENT_ORIGINS || '').split(',').filter(Boolean);
const args = [];
if (hosts.length) args.push('--host-resolver-rules=' + hosts.map(h => 'MAP ' + h.replace('=', ' ')).join(','));
if (origins.length) args.push('--unsafely-treat-insecure-origin-as-secure=' + origins.join(','));
const browser = await chromium.launch({ args, channel: 'chromium' });
const page = await browser.newPage();
const cdp = await page.context().newCDPSession(page);
await cdp.send('WebAuthn.enable');
const { authenticatorId } = await cdp.send('WebAuthn.addVirtualAuthenticator', { options: {
  protocol: 'ctap2', transport: 'internal', hasResidentKey: true, hasUserVerification: true, isUserVerified: true, automaticPresenceSimulation: true } });
let spc = 'off';
try { await cdp.send('Page.setSPCTransactionMode', { mode: 'autoAccept' }); spc = 'autoAccept'; } catch (e) { spc = 'unavailable: ' + e.message; }

const frame = () => page.frameLocator('#challenge');
async function ui() {
  for (let i = 0; i < 60; i++) {
    if (await page.locator('#spc').count()) return 'spc'; // merchant-initiated SPC: the merchant's own button
    for (const [name, sel] of [['passkey', '#go'], ['oob', 'button[name=oobContinue]'], ['otp', 'input[name=challengeDataEntry]'], ['select', 'button[name=challengeDataEntry]']]) {
      if (await frame().locator(sel).count().catch(() => 0)) return name;
    }
    await page.waitForTimeout(500);
  }
  return 'none';
}
const rl = readline.createInterface({ input: process.stdin });
for await (const line of rl) {
  if (!line.trim()) continue;
  const c = JSON.parse(line);
  let out = {};
  try {
    if (c.op === 'enrol') {
      await page.goto(c.url, { waitUntil: 'domcontentloaded' });
      await page.click('#approve');
      await page.waitForFunction(() => document.getElementById('status').dataset.done, null, { timeout: 30000 });
      out = await page.evaluate(() => ({ done: document.getElementById('status').dataset.done, text: document.getElementById('status').textContent }));
    } else if (c.op === 'open') {
      await page.goto(c.url, { waitUntil: 'domcontentloaded' });
      out = { ui: await ui(), spc };
    } else if (c.op === 'act') {
      const f = frame();
      if (c.action === 'spc') await page.locator('#spc').click();
      else if (c.action === 'passkey') await f.locator('#go').click();
      else if (c.action === 'oob') await f.locator('button[name=oobContinue]').click();
      else { await f.locator('input[name=challengeDataEntry]').fill(c.otp || ''); await f.locator('button:not([name])').first().click(); }
      await page.waitForFunction(() => document.getElementById('status').dataset.done, null, { timeout: 40000 });
      out = await page.evaluate(() => ({ done: document.getElementById('status').dataset.done, text: document.getElementById('status').textContent }));
    }
  } catch (e) { out = { done: 'error', text: String(e).slice(0, 300) }; }
  const n = (await cdp.send('WebAuthn.getCredentials', { authenticatorId })).credentials.length;
  console.log(JSON.stringify({ op: c.op, ...out, passkeys: n }));
}
await browser.close();
