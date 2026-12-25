// The app's real screens for the short film (dev server on 5199; the speech engine is stood in for)
const { chromium } = require('playwright'), fs = require('fs');
(async () => {
const b = await chromium.launch(), p = await b.newPage({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 3, locale: 'en-IN', timezoneId: 'Asia/Kolkata' }); p.setDefaultTimeout(6000);
await p.addInitScript(()=>{const n=Date.now.bind(Date);let b=n(),v=b,r=1;Date.now=()=>Math.floor(v+(n()-b)*r);window.__rate=x=>{const t=n();v+=(t-b)*r;b=t;r=x}});
await p.route('**/src/offermate/voice.ts*', async (r) => { const x = await r.fetch(); await r.fulfill({ response: x, body: await x.text() + `
;given = { status: async () => ({ can: true, english: true, hindi: false, fetching: false }), fetch: async () => {}, forget: async () => {}, listen: (l, n, lv) => { let e; const w = new Promise(r => { e = r; }); window.__lv = lv; window.__say = e; return { stop() { e(''); }, cancel() { e(''); }, words: w }; } };` }); });
await p.goto('http://127.0.0.1:5199/offermate.html'); await p.addStyleTag({content:'::-webkit-scrollbar{display:none}'});
const W=(ms)=>p.waitForTimeout(ms), miss=[];
const s=async(n,w=500)=>{await W(w);await p.screenshot({path:`scr/${n}.png`})};
const el=async(n,l)=>{try{await l.first().screenshot({path:`scr/${n}.png`})}catch(e){miss.push('el '+n)}};
const hit=async(l)=>{try{await l.waitFor({state:'visible',timeout:5000});await l.evaluate(e=>e.scrollIntoView({block:'center'}));await l.click({timeout:4000});await W(400)}catch(e){miss.push(String(l).slice(0,110));await p.screenshot({path:`scr/miss-${miss.length}.png`})}};
const top=async()=>{const d=p.locator('[role=dialog]').last();return await d.count()?d:p.locator('.om-app')};
const c=async t=>hit((await top()).getByRole('button',{name:t}).first());
const type=async(q,v)=>{try{await p.locator(q).last().fill(v,{timeout:4000})}catch{miss.push(q)}};
const tab=async t=>{const cl=p.locator('[role=dialog]').last().getByRole('button',{name:'Close'});if(await cl.count())await cl.first().click().catch(()=>{});await hit(p.locator('.om-tabs button',{hasText:t}))};
const home=async()=>{await tab('Agents');const k=p.locator('.om-back');if(await k.count())await k.first().click().catch(()=>{});await W(400);await up()};
const up=()=>p.evaluate(()=>scrollTo(0,0));
const mid=async(q,bl='center')=>{await p.locator(q).first().evaluate((e,b)=>e.scrollIntoView({block:b}),bl).catch(()=>miss.push('mid '+q));await W(300)};
await c('Continue with mobile');await type('#om-phone','9876543210');await c('Send code');await type('#om-code','482913');await p.getByRole('button',{name:'Verify and continue'}).click({timeout:1500}).catch(()=>{});await type('#om-name','Asha Verma');await c('Get started');await W(700);
await type('#om-al-words','Up to 25,000 an order and 75,000 a month, for 3 months. Rated 4 or more. Only buy if I save at least 500.');await s('words');
await c('Show me my limits');await W(700);await s('limits');
await c('Add a card');await hit((await top()).locator('label,button,[role=radio]',{hasText:'SBI Card Visa'}).first());await c('Add this card');
await c('Add an address');for(const [k,v] of [['aname','Asha Verma'],['aline','12 Lake View Road'],['acity','Pune'],['apin','411001'],['aphone','9876543210']])await type('#om-'+k,v);await c('Save address');
await mid('[aria-label="Your limits"]','start');await s('limits2');await mid('[aria-label="What keeps your agents inside it"]','start');await s('trust');
await c('Confirm my budget');await s('finger',600);await c('Use fingerprint');await s('passkey',900);await c('Approve with passkey');await W(1800);await up();await s('home');
await mid('[aria-label=Concierge]');await s('tiles');
await up();await c('Speak to OfferMate');await p.waitForFunction(()=>window.__say).catch(()=>miss.push('say'));for(let i=0;i<4;i++){await p.evaluate(i=>window.__lv&&window.__lv([.2,.9,.5,1][i]),i);await s('mic'+i,180)}
await p.evaluate(()=>{const f=window.__say;f&&f('Book a flight to Goa on Saturday, for two people.')});await s('heard',300);await s('flights',2200);
await hit(p.locator('.om-trip').first());await W(900);await s('flight');await c('Book it for me');await p.evaluate(()=>window.__rate(8));await p.getByRole('button',{name:'Track the order'}).waitFor({timeout:9000}).catch(()=>{});await c('Track the order');await p.locator('.om-ticket').waitFor({timeout:9000}).catch(()=>miss.push('ticket'));await p.evaluate(()=>window.__rate(1));await mid('.om-ticket');await s('ticket');await el('e-ticket',p.locator('.om-ticket'));
await home();await type('#om-ask','Smartwatch with GPS');await c('Ask your agent');await p.evaluate(()=>window.__rate(.33));await s('work1',500);await s('work2',900);await p.evaluate(()=>window.__rate(1));await p.locator('.om-ways').waitFor({timeout:9000}).catch(()=>miss.push('ways'));await W(500);await up();await s('best',500);await mid('.om-ways');await s('ways');for(let i=0;i<4;i++)await el('way'+i,p.locator('.om-way').nth(i));
await home();await hit(p.locator('.om-tile',{hasText:'Groceries'}).first());await s('grocery',1500);
await home();await hit(p.locator('.om-strip',{hasText:'Plan a whole trip'}));await s('trip',1500);await p.evaluate(()=>scrollBy(0,450));await s('trip2');
await home();await hit(p.locator('.om-tile',{hasText:'Dining'}).first());await s('dining',1500);
await home();await hit(p.locator('.om-tile',{hasText:'Cabs'}).first());await s('cabs',1500);
await home();await hit(p.locator('.om-tile',{hasText:'Recharges'}).first());await type('#om-pay-account','9876543210');await s('recharge',900);
await tab('Account');await hit(p.locator('.om-app button',{hasText:'Bills'}).first());await c('Add a bill');await type('#om-account','EL12345678');await c('See the bill');await s('bill',900);
await tab('Stores');await s('stores',1200);await p.evaluate(()=>scrollBy(0,330));await s('stores2');
await tab('Earn');await s('earn',2500);await c(/^Verify/);await c('Share these two');await c('Set limits');await W(400);await hit((await top()).locator('button',{hasText:"I've read this"}).first());await c('Start earning');await c('Confirm the card');await c('Approve with passkey');await s('earn2',2000);
await tab('Account');await hit(p.locator('.om-app button',{hasText:'Mandates'}).first());await s('mandates',900);await c('Reports');await s('report',900);await hit(p.getByRole('tab',{name:'For other shoppers'}));await c('Show an example month');await s('report2',900);
await tab('Orders');await s('orders',900);
console.log('miss',miss);await b.close()})().catch(e=>{console.log(String(e).slice(0,600));process.exit(1)});
