// Drives the film copy of the app and films it. node record.cjs dry [from] = no filming, a picture per line, as fast as the app allows
const {chromium}=require('playwright'),fs=require('fs');
const dry=process.argv[2]==='dry',out=__dirname+'/frames',css=fs.readFileSync(__dirname+'/fonts.css','utf8');
(async()=>{
fs.rmSync(out,{recursive:true,force:true});fs.mkdirSync(out);if(dry){fs.rmSync(__dirname+'/x',{recursive:true,force:true});fs.mkdirSync(__dirname+'/x')}
const b=await chromium.launch(),ctx=await b.newContext({viewport:{width:1920,height:1080},locale:'en-IN',timezoneId:'Asia/Kolkata'}),p=await ctx.newPage();
await ctx.route('**/*',r=>{const u=new URL(r.request().url());if(u.pathname==='/stage.html')return r.fulfill({contentType:'text/html',body:fs.readFileSync(__dirname+'/stage.html')});if(u.pathname==='/fonts-play.woff2')return r.fulfill({contentType:'font/woff2',body:fs.readFileSync(__dirname+'/font/package/files/playfair-display-latin-700-normal.woff2')});if(u.pathname==='/fonts-stage.css')return r.fulfill({contentType:'text/css',body:css});return u.hostname==='127.0.0.1'?r.continue():r.abort()});
ctx.on('page',q=>{if(q!==p)q.close().catch(()=>{})});
// the app's clock: starts at seven in the evening, can run slower or faster, and can skip days
await ctx.addInitScript(()=>{if(window===top)return;const D=Date,n=D.now.bind(D),d=new D();d.setHours(19,4,0,0);let b=n(),v=+d,r=1;const now=()=>Math.floor(v+(n()-b)*r);
 class F extends D{constructor(...a){a.length?super(...a):super(now())}}F.now=now;window.Date=F;const set=()=>{const t=n();v+=(t-b)*r;b=t};window.__rate=x=>{set();r=x};window.__jump=ms=>{set();v+=ms};
 // what the phone's own speech engine wrote down for the two spoken lines
 const said=[];window.__say=t=>said.push(t);let on=false;window.__films={status:async()=>({can:true,english:on,hindi:false,fetching:false}),fetch:async(_,f)=>{for(let i=1;i<=20;i++){f(i/20);await new Promise(r=>setTimeout(r,70))}on=true},forget:async()=>{on=false},
  listen:(_,__,level)=>{let stop=false,done;const words=new Promise(res=>{done=res});(async()=>{while(!stop&&!said.length)await new Promise(r=>setTimeout(r,60));const s=said.shift();if(!s)return done('');for(let i=0;i<s.ms/90&&!stop;i++){level(.25+.6*Math.random());await new Promise(r=>setTimeout(r,90))}level(0);await new Promise(r=>setTimeout(r,450));done(stop?'':s.t)})();return{stop(){stop=true;done('')},cancel(){stop=true;done('')},words}}}});
await p.goto('http://127.0.0.1:5199/stage.html');const a=p.frameLocator('#app');await a.getByText('Continue with mobile').waitFor({timeout:60000});
await a.locator('html').evaluate(h=>{const s=h.ownerDocument.createElement('style');s.textContent='::-webkit-scrollbar{display:none}.film-hide{display:none!important}';h.appendChild(s)});
const W=ms=>p.waitForTimeout(ms),miss=[];let cur='';
const bad=m=>{miss.push(cur+': '+m);console.log('MISS',cur,m)};
const dlg=()=>a.locator('[role=dialog]').last();
const top=async()=>await a.locator('[role=dialog]').count()?dlg():a.locator('.om-app');
const ev=(l,f,x)=>l.first().evaluate(f,x,{timeout:5000}).catch(e=>bad('ev '+e.message.split('\n')[0]));
const see=async(l,block='center',ms=850)=>{await ev(l,(e,b)=>e.scrollIntoView({behavior:'smooth',block:b}),block);await W(ms)};
const hit=async(l,opt)=>{l=l.first();try{await l.waitFor({state:'visible',timeout:opt?1200:6000});const vis=await l.evaluate(e=>{const r=e.getBoundingClientRect();return r.top>60&&r.bottom<innerHeight-80});if(!vis){await l.evaluate(e=>e.scrollIntoView({behavior:'smooth',block:'center'}));await W(750)}
 const x=await l.boundingBox();await p.evaluate(([x,y])=>window.tap(x,y),[x.x+Math.min(x.width/2,x.width-20),x.y+x.height/2]);await W(330);await l.click({timeout:4000});await W(450);return true}catch(e){if(!opt)bad(String(l).split('contentFrame().')[1]+' '+e.message.split('\n')[0])}};
const c=async(t,o)=>hit((await top()).getByRole('button',{name:t}),o);
const x=async(t,sel='button',o)=>hit((await top()).locator(sel,{hasText:t}),o);
const type=async(s,v,d=60)=>{const l=a.locator(s).last();if(!await hit(l))return;await l.fill('');await l.pressSequentially(v,{delay:d})};
const close=async()=>{for(let i=0;i<3&&await a.locator('[role=dialog]').count();i++){await dlg().getByRole('button',{name:'Close'}).first().click({timeout:3000}).catch(()=>{});await W(350)}};
const tab=async t=>{await close();for(let i=0;i<4&&!await a.locator('.om-tabs').count();i++)await hit(a.getByRole('button',{name:'Back',exact:true}));await hit(a.locator('.om-tabs button',{hasText:t}))};
const home=async()=>{await tab('Agents');for(const n of ['Your agents','Back'])if(await a.getByRole('button',{name:n,exact:true}).count())await hit(a.getByRole('button',{name:n,exact:true}));await up(300)};
const up=async(ms=500)=>{await ev(a.locator('html'),h=>h.ownerDocument.defaultView.scrollTo({top:0,behavior:'smooth'}));await W(ms)};
const scroll=async(y,ms=900)=>{await ev(a.locator('html'),(h,y)=>{const d=h.ownerDocument,s=[...d.querySelectorAll('[role=dialog]')].pop();const e=s?[s,...s.querySelectorAll('*'),s.parentElement].find(e=>e.scrollHeight>e.clientHeight+20&&/auto|scroll/.test(getComputedStyle(e).overflowY)):null;(e||d.defaultView).scrollBy({top:y,behavior:'smooth'})},y);await W(ms)};
const rate=x=>ev(a.locator('html'),(h,x)=>h.ownerDocument.defaultView.__rate(x),x);
const jump=d=>ev(a.locator('html'),(h,d)=>h.ownerDocument.defaultView.__jump(d*864e5),d);
const days=async(d,t,s,after)=>{const k=p.evaluate(([t,s])=>window.days(t,s,2100),[t,s]);await W(600);await jump(d);if(after)await after();await k;await W(300)};
const push=(b,t,ms)=>p.evaluate(([b,t,ms])=>window.push(b,t,ms),[b,t,ms]);
const wait=async(l,what,ms=20000)=>l.first().waitFor({timeout:ms}).then(()=>true,()=>bad('no '+what));
const lit=(s,i)=>a.locator(s).evaluateAll((l,i)=>{l.forEach((e,j)=>{e.style.transition='all .35s';e.style.opacity=i<0||i===j?1:.35;e.style.background=i===j?'#fff1e8':'';e.style.boxShadow=i===j?'0 0 0 8px #fff1e8':'';e.style.borderRadius='10px'});if(i>=0&&l[i])l[i].scrollIntoView({behavior:'smooth',block:'center'});return l.length},i).then(n=>{if(i>=n)bad('lit '+s+' '+n)});
const glow=(sel,g)=>a.locator(sel).evaluateAll((l,g)=>l.forEach((e,i)=>{e.style.transition='all .35s';const on=!g||g.includes(i);e.style.opacity=on?1:.28;e.style.transform=g&&on?'scale(1.1)':''}),g);
const ask=async(q,d=45)=>{await home();await type('#om-ask',q,d);await c('Ask your agent');await W(600)};
const go=t=>a.locator('.om-tile',{hasText:t});
const track=async()=>{await wait(a.getByRole('button',{name:'Track the order'}),'purchase');await c('Track the order')};
const WAY='.om-way',LIM='[aria-label="Your limits"]>*',WHY='[aria-label="What keeps your agents inside it"] .om-li';
const act={
'start-0':async()=>{await c('Continue with mobile');await type('#om-phone','9876543210',90)},
'start-1':async()=>{await c('Continue');await W(500);await push('Messages · now','482913 is your OfferMate code. Never share it.',1500);await type('#om-code','482913',110)},
'start-2':async()=>{await c('Continue');await type('#om-name','Asha Verma',80);await W(500);await x('Earn with my card','button',true);await W(700);await x('Earn with my card','button',true)},
'setup-0':async()=>{await c('Get started');await W(900);await lit(LIM,0);await W(1700);await lit(LIM,1);await W(1500);await lit(LIM,-1)},
'setup-1':async()=>{await c('Add a card');await W(500);await type('#fc-pan','4000123456787742',55);await type('#fc-exp','09/2029',60)},
'setup-2':async()=>{await c('Add card');await W(300);await push('Your bank · now','Code 730164 to add your card ending 7742.',1300);await type('#fc-code','730164',90)},
'setup-3':async()=>{await c('Verify');await W(700)},
'setup-4':async()=>{await c('Continue');await W(1600);await c('Create passkey');await W(900);await lit(LIM,2);await W(1500);await lit(LIM,-1)},
'setup-5':async()=>{await c('Add an address');await type('#om-aline','14, Palm Grove Road, Bandra West',28);await type('#om-acity','Mumbai',28);await type('#om-apin','400050',28);await type('#om-aphone','9876543210',25);await c('Save address')},
'words-0':async()=>{await c('Say it in your own words');await type('#om-al-words','Up to 25,000 an order and 75,000 a month, for 3 months. Rated 4 or more, by at least 100 people.',34)},
'words-1':async()=>{await c('Show me my limits');await W(700);for(const i of [0,1,4,5]){await lit(LIM,i);await W(1150)}await lit(LIM,-1)},
'words-2':async()=>{const s=dlg().locator('summary');await see(s,'start');await scroll(300,2200);await scroll(260,1800)},
'words-3':async()=>{const s=dlg().locator('summary',{hasText:'Card network details'});await hit(s);await see(s,'start',1200);await scroll(420,1700);await scroll(420,1700);await see(s,'center');await hit(s)},
'approve-0':async()=>{await lit(WHY,-1);await c('Edit all limits');await W(900);await see(a.locator('#om-al-save'),'center',500);await type('#om-al-save','0',120);await W(400);await scroll(430,1500);await scroll(500,1600);},
'trust-0':async()=>{if(!await a.locator('[role=dialog]').count()){await c('Limits',true)}const s=dlg().locator('summary',{hasText:'What keeps your agents'});if(!await dlg().locator(WHY).first().isVisible().catch(()=>0))await hit(s);await see(dlg().locator('[aria-label="What keeps your agents inside it"]'),'start')},
'trust-1':()=>lit(WHY,0),'trust-2':()=>lit(WHY,1),'trust-3':()=>lit(WHY,2),'trust-4':()=>lit(WHY,3),'trust-5':()=>lit(WHY,4),
'approve-1':async()=>{await c('Confirm my budget');await W(900);await c('Use fingerprint');await W(1500);await c('Approve with passkey')},
'approve-2':async()=>{await W(1500)},
'home-0':async()=>{await up();await W(600)},
'home-1':async()=>{const t='[aria-label="Everything you pay for"] .om-tile, .om-section .om-tiles .om-tile';const n=await a.locator('.om-tile').count();await see(go('Shopping'),'center');await W(300);for(const g of [[0,1,2],[3,4,5,6],[7,8,9],[10,11]]){await glow('.om-tile',g);await W(1850)}await glow('.om-tile',null)},
'home-2':async()=>{await see(a.locator('.om-deal'),'center',2200);await see(a.getByText('In minutes'),'center',2200);await see(a.getByText('Shop in the real store'),'center',1500)},
'home-3':async()=>{await see(a.getByText('Four AI agents work for you'),'start')},
'voice-0':async()=>{await up();await hit(a.locator('[aria-label="Speak to OfferMate"]'));await W(1500);await hit(dlg().getByRole('radio').nth(1));await W(600);await hit(dlg().getByRole('radio').first());await c(/^Download/);await W(1500)},
'voice-1':async()=>{await a.locator('html').evaluate(h=>h.ownerDocument.defaultView.__say({t:'Book a flight to Goa on Saturday for two people.',ms:2900}))},
'voice-2':async()=>{await wait(a.locator('[aria-label="When and where"]'),'flights after voice',6000)},
'voice-3':async()=>{await hit(a.locator('[aria-label="Speak to OfferMate"]'));await a.locator('html').evaluate(h=>h.ownerDocument.defaultView.__say({t:'Ok, now approve it.',ms:1700}))},
'voice-4':async()=>{await W(700)},
'ask-0':async()=>{await rate(1);await ask('Smartwatch with GPS',60);await rate(.2)},
'ask-1':async()=>{await W(1200);await see(a.locator('[aria-label="Price check"]'),'start')},
'ask-2':async()=>{await see(a.locator('.om-ways'),'center')},
'ways-0':()=>lit(WAY,0),'ways-1':()=>lit(WAY,1),'ways-2':()=>lit(WAY,2),'ways-3':()=>lit(WAY,3),
'ways-4':async()=>{await lit(WAY,-1);await see(a.getByRole('button',{name:'Stop',exact:true}),'center')},
'browser-0':async()=>{await rate(6);await wait(a.getByRole('button',{name:'Track the order'}),'watch bought');await rate(1);await c('Track the order');await rate(2);await wait(a.locator('[aria-label="Your agent at the checkout"]'),'browser',9000);await rate(.1);await see(a.locator('[aria-label="Your agent at the checkout"]'))},
'browser-1':async()=>{const k='[aria-label="Your agent at the checkout"] .om-kv';await lit(k,0);await W(2200);await lit(k,1)},
'browser-2':async()=>{await lit('[aria-label="Your agent at the checkout"] .om-kv',2)},
'browser-3':async()=>{await rate(5);await W(1100);await rate(1);await up();await push('OfferMate · now','Your Smartwatch with GPS has been ordered.',2200)},
'partner-0':async()=>{await ask('Noise-cancelling headphones',50);await rate(.3);await see(a.locator('[aria-label="Price check"]'),'start')},
'partner-1':async()=>{await see(a.locator('.om-ways'),'center');await lit(WAY,0)},
'partner-2':async()=>{await lit(WAY,-1);await W(400);await rate(1);await c('Get offers');await up(300)},
'partner-3':async()=>{await wait(a.getByRole('button',{name:'Track the order'}),'deal');await rate(.5);await W(500);await see(a.locator('.om-price'),'center')},
'steps-0':async()=>{await hit(a.getByText('What your agents did'));await W(500);await see(a.getByText('Checked 4 coupons'))},
'steps-1':async()=>{await see(a.getByText('3 bank offers on'));await W(1800);await see(a.getByText('4 partners made an offer'));await W(1800);await see(a.getByText('Card hold placed'))},
'order-0':async()=>{await rate(1);await c('Track the order');await W(900);await see(a.getByText('Price at the store'),'start');await scroll(-90,300);},
'order-1':async()=>{await see(a.getByText('Held on your card'))},
'order-2':async()=>{await c('Proof of purchase');await W(1500);await scroll(260)},
'arrive-0':async()=>{await close();await up(300);await rate(3);await W(2600);await rate(1);await days(2,'Two days later','',async()=>{await a.locator('button',{hasText:'Skip to delivery'}).evaluate(e=>e.click()).catch(()=>bad('no delivery'))});await push('OfferMate · now','Delivered: Noise-cancelling headphones.',1800)},
'arrive-1':async()=>{await c('Return it');await W(900);await x('Half','[role=dialog] button, button',true);await W(1200);await x('All of it','button',true)},
'arrive-2':async()=>{await close()},
'limit-0':async()=>{await ask('Smartphone, 256 GB',50)},
'limit-1':async()=>{await see(a.getByText('This costs more than'))},
'turn-0':async()=>{await ask('Air purifier with HEPA filter',40);await rate(8);await track();await rate(3)},
'turn-1':async()=>{const y=a.locator('[aria-label="Your turn"]');await wait(y,'your turn',9000);await rate(1);await see(y)},
'turn-2':async()=>{await W(400);await c(/^Finish it at/);await W(900)},
'watch-0':async()=>{await ask('Running shoes',25);await c('Set my price');await W(250);await c(/10% less/);await W(250);await c('Start watching')},
'watch-1':async()=>{await rate(.05);await see(a.locator('[aria-label="Waiting for your price"]'))},
'watch-2':async()=>{await days(2,'Two days later','');await rate(1);await push('OfferMate · now','Your price came: Running shoes, bought for ₹6,731.24.',2300);await c('Track the order');await W(600);await see(a.getByText('Price at the store'))},
'compare-0':async()=>{await home();await c('Compare');await W(400);await type('#om-cmp-text','headphones',35);await W(500);await see(dlg().getByText('Bass headphones'));await W(1500);await scroll(-900,500);await c('4.0 and up');await c('100+ people')},
'compare-1':async()=>{await W(500);await x(/more stores?$/,'button',true);await scroll(260)},
'compare-2':async()=>{await close();await hit(a.locator('.om-deal',{hasText:'Running shoes'}).last());await W(1500);await scroll(260)},
'self-0':async()=>{await hit(a.getByRole('radio',{name:/Myntra/}).or(a.locator('.om-option',{hasText:'Myntra'})));await W(700);await c(/Buy it myself at/);await W(900)},
'self-1':async()=>{await tab('Orders');await W(700);await see(a.locator('[aria-label="Bought at the store yourself"]'))},
'stores-0':async()=>{await tab('Stores');await W(1800);await x('Amazon');await W(700);await scroll(330)},
'stores-1':async()=>{await W(1600);await c('Back');await see(a.getByText("Already in a store's app?"))},
'minutes-0':async()=>{await home();await hit(go('Groceries'));await W(1600);await hit(a.locator('.om-deal',{hasText:"Week's basics"}));await W(1500);await see(a.getByText('Delivery',{exact:true}),'center').catch(()=>{})},
'minutes-1':async()=>{await home();await hit(go('Medicines'));await W(900)},
'travel-0':async()=>{await days(1,'The next day','');await home();await hit(go('Flights'));await W(500);await hit(a.locator('.om-place',{hasText:'To'}));await W(500);await x('Bengaluru');await W(500);await scroll(250)},
'travel-1':async()=>{await hit(a.locator('.om-trip'));await W(2600);await c('Book it for me');await rate(8)},
'travel-2':async()=>{await track();const k=a.locator('.om-ticket');await wait(k,'ticket',9000);await rate(1);await see(k)},
'travel-3':async()=>{await home();await hit(go('Trains'));await W(500);await hit(a.locator('.om-trip'));await W(500);await scroll(300)},
'travel-4':async()=>{await close();for(const k of ['Buses','Hotels','Movies','Dining','Cabs']){await hit(a.locator('[aria-label="What to book"] button',{hasText:k}).or(a.locator('.om-chip',{hasText:k})));if(k==='Buses'){await scroll(230,300)}await W(700)}},
'trip-0':async()=>{await home();await c('Plan a trip');await W(1500);await x('Fly','button',true);await W(700);await x('₹30,000','button',true);await W(800);await see(a.locator('[aria-label="Your trip"]'),'start',1800)},
'trip-1':async()=>{await scroll(330,1500);await see(a.getByText('6 parts'),'center')},
'trip-2':async()=>{await c(/^Book \d/);await rate(9);await W(3500);await tab('Orders');await W(500);await rate(3)},
'recharge-0':async()=>{await rate(1);await home();await hit(go('Recharges'));await type('#om-pay-account','9876543210',60);await hit(a.locator('.om-trip',{hasText:'full year'}))},
'recharge-1':async()=>{await W(600);const g=dlg().getByText(/Three ways/);await see(g.first(),'center');await W(1700);await c('Pay it for me');await W(1000);await see(a.locator('.om-ways'),'center');await W(700);await c('Get offers',true);await rate(3);await W(2300)},
'bills-0':async()=>{await tab('Account');await x('Bills');await c('Add a bill');await W(400);await type('#om-account','EL12345678',50);await c('See the bill')},
'bills-1':async()=>{await W(900);await c("Continue in your bank");await W(1300);await c('Allow this limit')},
'bills-2':async()=>{await W(1500)},
'earn-0':async()=>{await tab('Earn');await W(1800);await see(a.locator('[aria-label="What you can earn from"]'))},
'earn-1':async()=>{await c(/^Verify/);await W(1500);await c('Share these two')},
'earn-2':async()=>{await c('Set limits');await W(700);const g=dlg().locator('.om-areas');await see(g);await hit(g.locator('button',{hasText:'Bills'}));await scroll(330);await W(300);await c(/^3%/,true)},
'earn-3':async()=>{await c('Add a rule');await W(600);await see(dlg().locator('.om-rule'));await c('Check my rules');await W(700)},
'earn-4':async()=>{await see(dlg().getByText('Before you start'),'start',1200);await scroll(420,2400);await scroll(420,2000);await x("I've read this",'button,label');},
'earn-5':async()=>{await c('Start earning');await W(700);await c('Confirm the card');await W(900);await c('Approve with passkey')},
'own-0':async()=>{await rate(6);const h=a.getByRole('heading',{name:'Yours to buy now'});await wait(h,'own-phone order',9000);await rate(1);await see(h,'start')},
'own-1':async()=>{await c('Start buying');await W(1800);await c(/^Open /);await W(700);const f=a.locator('.om-app input').last();await f.fill('OD118400777').catch(()=>bad('order no'));await c("I've bought it")},
'week-0':async()=>{await days(6,'A week later','');await tab('Orders');await tab('Earn');await up();await W(1800);await scroll(330,1800);await see(a.getByText('What your agent did'),'start')},
'settled-0':async()=>{await days(8,'Another week later','');await tab('Orders');await hit(a.getByRole('tab',{name:'Past'}));await x('Noise-cancelling');await W(900);await see(a.getByText('Return window closed'));await W(1500);await see(a.getByText('Paid to the partner'))},
'cash-0':async()=>{await days(20,'At the end of the month','');await tab('Agents');await tab('Orders');await W(500);await c('Active',true);await see(a.locator('[aria-label="Bought at the store yourself"]'));await W(600)},
'cash-1':async()=>{await see(a.locator('[aria-label=Cashback]'));await W(500);await c(/^Withdraw$/);await type('#om-upi','asha@bank',60);await c('Send to my UPI');await W(1200)},
'reports-0':async()=>{await tab('Account');await x('Mandates');await W(400);await c('Reports');await W(900);await hit(a.getByRole('tab',{name:'30 days'}).or(a.getByRole('button',{name:'30 days'})),true);await W(1000);await scroll(300,1500)},
'reports-1':async()=>{await up();await hit(a.getByRole('tab',{name:'For other shoppers'}));await W(1500);await scroll(330,1800)},
'control-0':async()=>{await tab('Account');await x('Mandates');await W(1300);await hit(a.getByRole('tab',{name:'For other shoppers'}));await W(1900);await hit(a.getByRole('tab',{name:'For myself'}))},
'control-1':async()=>{await c('Pause');await W(400);await c('Use fingerprint');await W(1200);await c('Resume');await W(400);await c('Use fingerprint')},
'control-2':async()=>{await c('Details');await W(1300);await scroll(330,1500);await scroll(330,1300)},
'control-3':async()=>{await close();await up(300);await hit(a.locator('.om-acts').getByRole('button',{name:'End',exact:true}));await W(900);await c('End it now');await W(500);await c('Use fingerprint');await W(1000)},
'account-0':async()=>{await tab('Account');await W(1500);await see(a.locator('[aria-label=Addresses]'));await W(900);await x('Notifications');await W(1500)},
'account-1':async()=>{await close();await x('Terms, privacy and help');await W(900);for(let i=0;i<3;i++)await scroll(300,1300)},
'end-0':async()=>{await home();await W(300);await scroll(380,1500)},
'end-1':async()=>{await up()},
};
const cdp=await ctx.newCDPSession(p),fr=[];let n=0,w=[];
cdp.on('Page.screencastFrame',f=>{const name=String(n++).padStart(6,'0')+'.jpg';fr.push([f.metadata.timestamp,name]);w.push(fs.promises.writeFile(out+'/'+name,Buffer.from(f.data,'base64')));cdp.send('Page.screencastFrameAck',{sessionId:f.sessionId}).catch(()=>{})});
if(!dry)await cdp.send('Page.startScreencast',{format:'jpeg',quality:88,everyNthFrame:1});
const dur=fs.existsSync(__dirname+'/dur.json')?JSON.parse(fs.readFileSync(__dirname+'/dur.json')):{},script=JSON.parse(fs.readFileSync(__dirname+'/script.json'));
const cues=[],total=script.reduce((s,x)=>s+x.lines.length,0);let k=0;await W(500);
for(const s of script){if(dry&&process.argv[3]&&s.id===process.argv[3])break;
 if(s.id==='open')await p.evaluate(()=>{window.full(false);document.body.className=''});
 if(s.id!=='title')await p.evaluate(([k,h,f])=>{window.scene(k,h,f)},[s.kick,s.head,s.facts]);if(!dry)await W(s.id==='title'?300:450);
 for(let i=0;i<s.lines.length;i++){const id=cur=s.id+'-'+i,l=s.lines[i],d=dur[id]??l.split(' ').length/2.6,t=Date.now();cues.push([id,t/1000,d,l]);
  await p.evaluate(([c,b,id])=>{if(id==='title-0')window.full(true);else if(id==='end-2'){document.body.className='cred';window.full(true)}else window.cap(c);window.bar(b)},[l,++k/total,id]);
  if(act[id])await act[id]();const left=d*1000-(Date.now()-t);console.log(id,'voice',d.toFixed(1),'spare',(left/1000).toFixed(1));
  if(dry){if(k<4)await W(900);await p.screenshot({path:`${__dirname}/x/${String(k).padStart(3,'0')}-${id}.jpg`,type:'jpeg',quality:70})}else await W(Math.max(0,left)+(id==='title-0'?900:i===s.lines.length-1?650:330));
}}
console.log('misses',miss.length);if(dry){await b.close();return}await W(6500);const end=Date.now()/1000;await cdp.send('Page.stopScreencast');await Promise.all(w);
fs.writeFileSync(__dirname+'/take.json',JSON.stringify({end,cues,fr}));console.log('frames',fr.length,'secs',(end-cues[0][1]).toFixed(0));await b.close()})()
