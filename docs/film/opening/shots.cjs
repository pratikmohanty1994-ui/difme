// The app's real screens for the spoken scene: the engine is stood in for, with the words it wrote for the same recordings.
const { chromium } = require('playwright'), fs = require('fs');
const said = JSON.parse(fs.readFileSync(__dirname + '/heard.json'));
(async () => {
  const b = await chromium.launch(), p = await b.newPage({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, locale: 'en-IN', timezoneId: 'Asia/Kolkata' }); p.setDefaultTimeout(6000);
  await p.route('**/src/offermate/voice.ts*', async (r) => { const x = await r.fetch(); await r.fulfill({ response: x, body: await x.text() + `
;given = { status: async () => ({ can: true, english: true, hindi: false, fetching: false }), fetch: async () => {}, forget: async () => {}, listen: (l, n, lv) => { let e; const w = new Promise(r => { e = r; }); window.__lv = lv; window.__say = e; return { stop() { e(''); }, cancel() { e(''); }, words: w }; } };` }); });
  p.on('pageerror', (e) => console.log('ERR', e.message));
  await p.goto('http://127.0.0.1:5199/offermate.html');
  const c = (t) => p.getByRole('button', { name: t }).first().click();
  const s = async (n, w = 450) => { await p.waitForTimeout(w); await p.screenshot({ path: `${__dirname}/scr/${n}.png` }); };
  await c('Continue with mobile number'); await p.fill('#om-phone', '9876543210'); await c('Send code'); await p.fill('#om-code', '482913'); await p.getByRole('button', { name: 'Verify and continue' }).click({ timeout: 1500 }).catch(() => {});
  await p.fill('#om-name', 'Asha Verma'); await c('Get started'); await p.waitForTimeout(500); await p.keyboard.press('Escape'); await s('home');
  fs.writeFileSync(__dirname + '/scr/icons.json', JSON.stringify(await p.locator('[aria-label=Concierge] .om-tile').evaluateAll((l) => l.map((e) => [e.textContent.trim(), e.querySelector('svg').outerHTML]))));
  const talk = async (id, words, go) => {
    await c('Speak to OfferMate'); await p.waitForFunction(() => window.__say);
    for (let i = 0; i <= 5; i++) { await p.evaluate((i) => window.__lv(i / 5), i); await s(`${id}-l${i}`, i ? 200 : 500); }
    await p.evaluate((w) => { const f = window.__say; window.__say = null; f(w); }, words); await s(`${id}-heard`, 350);
    if (go) { await p.waitForTimeout(1500); await s(`${id}-done`, 600); }
  };
  await talk('t1', said.t1, true); await p.locator('.om-tabs button', { hasText: 'Agents' }).click(); await s('home2');
  await talk('t2', said.t2, true); await p.locator('.om-tabs button', { hasText: 'Agents' }).click();
  await talk('t3', said.t3, false);
  await b.close();
})().catch((e) => { console.log(String(e).slice(0, 600)); process.exit(1); });
