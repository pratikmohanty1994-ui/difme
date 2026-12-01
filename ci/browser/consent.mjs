// The cardholder's browser for the agent PSP's consent pages (ADR-030 / ADR-027): real Chromium, real WebAuthn, with a
// CDP virtual authenticator (platform, user-verifying) standing in for the phone's passkey store. One page and one
// authenticator for the whole session, so the passkey created on the registration page is the one that approves the
// mandate and the step-up later.
//
// Reads one consent-page URL per line on stdin; for each, opens it, clicks the button and prints a JSON line:
// {"url", "done": "<status>|error", "text"}.
// Hosts: --host <name>=<ip> maps names (e.g. agent-psp.difme.local=127.0.0.1); those origins are treated as secure
// (WebAuthn needs a secure context) so a port-forwarded http:// page works.
import { chromium } from 'playwright';
import readline from 'node:readline';

const hosts = process.argv.filter((a, i) => process.argv[i - 1] === '--host');
const origins = (process.env.CONSENT_ORIGINS || '').split(',').filter(Boolean);
const args = [];
if (hosts.length) args.push('--host-resolver-rules=' + hosts.map(h => 'MAP ' + h.replace('=', ' ')).join(','));
if (origins.length) args.push('--unsafely-treat-insecure-origin-as-secure=' + origins.join(','));
// channel "chromium": the full browser in new headless mode (the headless shell ignores the secure-origin flag)
const opts = { args, channel: 'chromium' };
if (process.env.CHROMIUM_PATH) opts.executablePath = process.env.CHROMIUM_PATH;
const browser = await chromium.launch(opts);
const page = await browser.newPage();
const cdp = await page.context().newCDPSession(page);
await cdp.send('WebAuthn.enable');
const { authenticatorId } = await cdp.send('WebAuthn.addVirtualAuthenticator', { options: {
  protocol: 'ctap2', transport: 'internal', hasResidentKey: true, hasUserVerification: true, isUserVerified: true, automaticPresenceSimulation: true } });

const rl = readline.createInterface({ input: process.stdin });
for await (const line of rl) {
  const url = line.trim();
  if (!url) continue;
  let out;
  try {
    await page.goto(url, { waitUntil: 'domcontentloaded', timeout: 30000 });
    await page.click('#approve');
    await page.waitForFunction(() => document.getElementById('status').dataset.done, null, { timeout: 30000 });
    out = await page.evaluate(() => ({ done: document.getElementById('status').dataset.done, text: document.getElementById('status').textContent }));
  } catch (e) {
    out = { done: 'error', text: String(e).slice(0, 300) };
  }
  const creds = (await cdp.send('WebAuthn.getCredentials', { authenticatorId })).credentials.length;
  console.log(JSON.stringify({ url, ...out, passkeys: creds }));
}
await browser.close();
