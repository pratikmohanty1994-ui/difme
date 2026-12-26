// CrestMate's real screens for the ad (dev server on 5199). The made-up customer is called Kabir here, as in the film.
const { chromium } = require('playwright'), fs = require('fs');
(async () => {
  const b = await chromium.launch(), p = await b.newPage({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 3, locale: 'en-IN', timezoneId: 'Asia/Kolkata' });
  p.setDefaultTimeout(8000); fs.mkdirSync('scr', { recursive: true });
  await p.route('**/src/**', async (r) => { const x = await r.fetch(); await r.fulfill({ response: x, body: (await x.text()).replace(/Priya/g, 'Kabir') }); });
  const s = async (n, w = 450) => { await p.waitForTimeout(w); await p.screenshot({ path: `scr/${n}.png` }); }, c = (q) => p.click(q);
  const mid = (q, block = 'center') => p.locator(q).first().evaluate((e, block) => e.scrollIntoView({ block }), block);
  await p.goto('http://127.0.0.1:5199/index.html'); await p.addStyleTag({ content: '::-webkit-scrollbar{display:none}' }); await p.waitForSelector('[data-test=total]'); await s('home', 800);
  await c('[data-test=tab-ask]'); await s('ask'); await c('text=Start a ₹5,000 monthly SIP'); await p.waitForSelector('[data-test=outcome]'); await s('ready');
  await c('[data-test=review]'); await s('surface'); await p.evaluate(() => scrollTo(0, 330)); await s('limits'); await c('[data-test=sign]'); await s('signed');
  await c('[data-test=tab-home]'); await c('[data-test=go-apply]'); await s('open'); await c('[data-test=share-identity]'); await s('share'); await c('[data-test=consent-approve]'); await p.waitForSelector('[data-test=formio]'); await s('form');
  for (const x of await p.locator('input[type=checkbox]').all()) await x.check(); await mid('[data-test=formio] button[type=submit]'); await s('agreed'); await c('[data-test=formio] button[type=submit]'); await p.waitForSelector('[data-test=application]'); await s('number'); await c('[data-test=send-message]'); await p.waitForSelector('[data-status=CAPPED]'); await p.evaluate(() => scrollTo(0, 0)); await s('applied');
  await b.close();
})().catch((e) => { console.log(String(e).slice(0, 500)); process.exit(1); });
