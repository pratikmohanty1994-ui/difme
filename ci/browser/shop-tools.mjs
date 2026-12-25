// The shop's page tools (WebMCP, ADR-043) in a real browser: node shop-tools.mjs <shop URL, http://localhost:<port> or https>.
// Through the browser's own API where it has one, and through a stand-in for the draft's window.toolManager.
import { chromium } from 'playwright';

const base = process.argv[2]?.replace(/\/$/, '');
if (!base) { console.error('usage: shop-tools.mjs <shop URL>'); process.exit(2); }
const fails = [];
const check = (ok, what) => { console.log(`  shop tools: ${ok ? 'ok' : 'FAILED'}: ${what}`); if (!ok) fails.push(what); };
const address = { recipient: 'A Buyer', address_line: '1 Test Street', city: 'Pune', postal_code: '411001' };

const browser = await chromium.launch({ executablePath: process.env.CHROMIUM || undefined, args: ['--enable-blink-features=WebMCP'] });
try {
  await walk('stand-in for window.toolManager', () => {
    const tools = [];
    window.toolManager = { registerTool: async t => { tools.push(t); }, waitForToolsUntil: p => { window.ready = p; } };
    window.list = async () => { await window.ready; return tools.map(t => ({ name: t.name, ...t.naturalLanguageProperties })); };
    window.run = (name, input) => tools.find(t => t.name === name).execute(input, { signal: new AbortController().signal });
  });
  await walk("the browser's own API", () => {
    window.list = () => document.modelContext.getTools();
    window.run = async (name, input) => {
      const r = await document.modelContext.executeTool((await window.list()).find(t => t.name === name), input);
      return typeof r === 'string' ? JSON.parse(r) : r;
    };
  }, () => typeof document.modelContext?.getTools === 'function');
} finally { await browser.close(); }
process.exit(fails.length ? 1 : 0);

async function walk(how, setup, available) {
  const context = await browser.newContext();
  await context.addInitScript(setup);
  const page = await context.newPage();
  const errors = [], posts = [];
  page.on('pageerror', e => errors.push(String(e)));
  // the browser logs a tool's refusal itself, and this walk asks for one: the wrong PIN code
  const expected = /^WebMCP tool execution failed: .*postal_code must be a six-digit PIN code/;
  page.on('console', m => { if (['error', 'warning'].includes(m.type()) && !expected.test(m.text())) errors.push(m.text()); });
  page.on('request', r => { if (r.method() !== 'GET') posts.push(r.url()); });
  await page.goto(base + '/checkout');
  if (available && !await page.evaluate(available)) { console.log(`  shop tools: not run: ${how} (this browser has none)`); return context.close(); }
  const run = (name, input) => page.evaluate(([n, i]) => window.run(n, i), [name, input]);

  const tools = await page.evaluate(async () => (await window.list()).map(t => t.name).sort());
  check(tools.join() === 'fill_delivery,find_products,view_checkout', `${how}: tools ${tools.join(', ')}`);
  const found = (await run('find_products', { query: '' })).products;
  check(found.length > 0 && found.every(p => p.checkout_url), `${how}: ${found.length} products found`);
  const before = await run('view_checkout', {});
  check(before.state === 'open' && !!before.total && before.delivery_missing.length === 5, `${how}: checkout open, ${before.total}`);
  const bad = await run('fill_delivery', { ...address, city: 'Wrong', postal_code: '12' }).then(() => 'taken', () => 'refused');
  check(bad === 'refused' && await page.inputValue('[name=ship_city]') === '', `${how}: an address with a wrong PIN code ${bad}, nothing filled in`);
  const after = await run('fill_delivery', address);
  check(after.delivery_missing.join() === 'phone' && await page.inputValue('[name=ship_pin]') === address.postal_code, `${how}: address filled in`);
  check(posts.length === 0 && page.url().startsWith(base + '/checkout'), `${how}: nothing sent or paid`);
  check(errors.length === 0, `${how}: no page errors ${errors.join('; ')}`);
  await context.close();
}
