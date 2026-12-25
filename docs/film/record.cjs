const {chromium}=require('playwright'),fs=require('fs');
const dry=process.argv[2]==='dry',out=__dirname+'/frames';
const css=fs.readFileSync(__dirname+'/fonts.css','utf8');
(async()=>{
fs.rmSync(out,{recursive:true,force:true});fs.mkdirSync(out);
const b=await chromium.launch(),ctx=await b.newContext({viewport:{width:1920,height:1080},locale:'en-IN',timezoneId:'Asia/Kolkata'}),p=await ctx.newPage();
await ctx.route('**/*',r=>{const u=new URL(r.request().url());if(u.pathname==='/stage.html')return r.fulfill({contentType:'text/html',body:fs.readFileSync(__dirname+'/stage.html')});if(u.pathname==='/fonts-stage.css')return r.fulfill({contentType:'text/css',body:css});return u.hostname==='127.0.0.1'?r.continue():r.abort()});
ctx.on('page',q=>{if(q!==p)q.close().catch(()=>{})});
await ctx.addInitScript(()=>{const n=Date.now.bind(Date);let b=n(),v=b,r=1;Date.now=()=>Math.floor(v+(n()-b)*r);window.__rate=x=>{const t=n();v+=(t-b)*r;b=t;r=x}});
await p.goto('http://127.0.0.1:5199/stage.html');const a=p.frameLocator('#app');await a.getByText('Continue with mobile').waitFor();
await a.locator('html').evaluate(h=>{const s=h.ownerDocument.createElement('style');s.textContent='::-webkit-scrollbar{display:none}';h.appendChild(s)});
const W=ms=>p.waitForTimeout(ms);
const top=async()=>{const d=a.locator('[role=dialog]').last();return await d.count()?d:a.locator('.om-app')};
const miss=[];
const hit=async l=>{try{await l.waitFor({state:'visible',timeout:6000});const vis=await l.evaluate(e=>{const r=e.getBoundingClientRect();return r.top>70&&r.bottom<innerHeight-90});if(!vis){await l.evaluate(e=>e.scrollIntoView({behavior:'smooth',block:'center'}));await W(750)}
 const x=await l.boundingBox();await p.evaluate(([x,y])=>window.tap(x,y),[x.x+x.width/2,x.y+x.height/2]);await W(330);await l.click({timeout:4000});await W(450)}catch(e){if(dry)await p.screenshot({path:__dirname+'/x/miss.jpg'}).catch(()=>{});miss.push(String(l)+' '+e.message.split('\n')[0]);console.log('MISS',miss.at(-1))}};
const c=async t=>hit((await top()).getByRole('button',{name:t}).first());
const x=async(t,sel='button')=>hit((await top()).locator(sel,{hasText:t}).first());
const type=async(s,v,d=70)=>{const l=a.locator(s).last();await hit(l);if(!await l.count())return;await l.fill('');await l.pressSequentially(v,{delay:d})};
const tab=t=>hit(a.locator('.om-tabs button',{hasText:t}));
const scroll=async(y,ms=900)=>{await a.locator('html').evaluate((h,y)=>{const d=h.ownerDocument,s=[...d.querySelectorAll('[role=dialog]')].pop();const e=s?[s,...s.querySelectorAll('*')].find(e=>e.scrollHeight>e.clientHeight+20&&/auto|scroll/.test(getComputedStyle(e).overflowY)):null;(e||d.defaultView).scrollBy({top:y,behavior:'smooth'})},y);await W(ms)};
const rate=x=>a.locator('html').evaluate((h,x)=>window.__rate(x),x);
const P='[aria-label="What keeps your agents inside it"] .om-li';
const lit=(s,i,n=99)=>a.locator(s).evaluateAll((l,[i,n])=>{l.forEach((e,j)=>{e.style.transition='all .35s';e.style.opacity=i<0||i===j?1:.35;e.style.background=i===j?'#fff1e8':'';e.style.boxShadow=i===j?'0 0 0 10px #fff1e8':'';e.style.borderRadius='10px'});if(i>=0&&n===99)l[i].scrollIntoView({behavior:'smooth',block:'center'})},[i,n]);
const way=i=>a.locator('.om-way').evaluateAll((l,i)=>l.forEach((e,j)=>{e.style.transition='all .35s';e.style.opacity=i<0||i===j?1:.4;e.style.transform=i===j?'scale(1.05)':'';e.style.boxShadow=i===j?'0 0 0 3px #ea580c,0 14px 34px #0003':''}),i);
const HEADS={'intro-0':["The problem","Thousands off. With someone else's card."],'intro-1':['The choice','Full price, or a lost evening'],'intro-2':['The idea','What if someone did it for you?'],'intro-3':['Meet OfferMate','AI agents shop. You save.']};
const act={
'start-0':async()=>{await c('Continue with mobile');await type('#om-phone','9876543210',90)},
'start-1':async()=>{await c('Send code');await type('#om-code','482913',90)},
'start-2':async()=>{await c('Verify');await type('#om-name','Asha Verma',80);await W(900);await c('Get started')},
'budget-0':async()=>{await W(1200);await type('#om-al-words','Spend up to 25,000 an order and 75,000 a month, for the next 3 months. Only buy if I save at least 500.',34)},
'budget-1':async()=>{await c('Show me my limits');await W(900)},
'budget-2':async()=>{await W(100);for(let i=0;i<4;i++){await lit('[aria-label="Your limits"] .om-li',i,4);await W(1350)}await lit('[aria-label="Your limits"] .om-li',-1)},
'budget-3':async()=>{await W(900)},
'budget-4':async()=>{await c('Add a card');await W(500);await x('SBI Card Visa','label,button,[role=radio]');await W(500);await c('Add this card')},
'budget-5':async()=>{await c('Add an address');await type('#om-aname','Asha Verma',30);await type('#om-aline','12 Lake View Road',25);await type('#om-acity','Pune',30);await type('#om-apin','411001',25);await type('#om-aphone','9876543210',25);await c('Save address')},
'trust-0':async()=>{await a.locator('[aria-label="What keeps your agents inside it"]').evaluate(e=>e.scrollIntoView({behavior:'smooth',block:'start'}));await W(900)},
'trust-1':()=>lit(P,0),'trust-2':()=>lit(P,1),'trust-3':()=>lit(P,2),'trust-4':()=>lit(P,3),'trust-5':()=>lit(P,4),
'approve-0':async()=>{await lit(P,-1);await c('Confirm my budget');await W(700);await c('Use fingerprint');await W(1300);await c('Approve with passkey')},
'approve-1':async()=>{await W(1500)},
'breach-0':async()=>{await type('#om-ask','Smartphone, 256 GB',50);await c('Ask your agent')},
'breach-1':async()=>{await W(400);await a.getByText('This costs more than').first().evaluate(e=>e.scrollIntoView({behavior:'smooth',block:'center'}));await W(700)},
'ask-0':async()=>{await a.locator('html').evaluate(h=>h.ownerDocument.defaultView.scrollTo({top:0,behavior:'smooth'}));await type('#om-ask','Smartwatch with GPS',55);await c('Ask your agent');await rate(.33)},
'ask-1':async()=>{await W(1500)},
'ask-2':async()=>{await W(600);await a.locator('.om-ways').evaluate(e=>e.scrollIntoView({behavior:'smooth',block:'center'}));await W(800)},
'ways-0':()=>way(0),'ways-1':()=>way(1),'ways-2':()=>way(2),'ways-3':()=>way(3),'ways-4':()=>way(-1),
'partner-0':async()=>{await a.locator('html').evaluate(h=>h.ownerDocument.defaultView.scrollTo({top:0,behavior:'smooth'}));await W(400);await type('#om-ask','Noise-cancelling headphones',45);await c('Ask your agent');await W(2600);await scroll(230)},
'partner-1':async()=>{await W(500);await scroll(160)},
'partner-2':async()=>{await a.getByRole('button',{name:'Track the order'}).waitFor({timeout:20000}).catch(()=>miss.push('no track'));await a.locator('html').evaluate(h=>h.ownerDocument.defaultView.scrollTo({top:0,behavior:'smooth'}))},
'partner-3':async()=>{await W(1200)},
'order-0':async()=>{await c('Track the order');await W(700)},
'order-1':async()=>{await W(400);await scroll(520)},
'order-2':async()=>{await W(1500);await scroll(130)},
'order-3':async()=>{await a.locator('html').evaluate(h=>h.ownerDocument.defaultView.scrollTo({top:0,behavior:'smooth'}));await W(700);await c('Skip to delivery');await W(1200);await scroll(140)},
'compare-0':async()=>{await tab('Agents');if(await a.locator('.om-back').count())await hit(a.locator('.om-back').first());await c('Compare prices');await c('4.0 and up');await c('100+ people')},
'compare-1':async()=>{await scroll(420)},
'compare-2':async()=>{await c('Running shoes');await W(700);await hit(a.getByRole('radio',{name:/Myntra/}).first());await c(/Buy it myself at/);await W(500)},
'watch-0':async()=>{await c('Set my price');await W(500);await c(/10%/);await W(500);await c('Start watching');await rate(1)},
'watch-1':async()=>{await W(2500)},
'watch-2':async()=>{await a.getByRole('button',{name:'Track the order'}).waitFor({timeout:25000}).catch(()=>miss.push('watch not bought'));await W(1500)},
'stores-0':async()=>{if(!await a.locator('.om-tabs').count())await hit(a.locator('.om-back').first());const cl=a.locator('[role=dialog]').last().getByRole('button',{name:'Close'});if(await cl.count())await hit(cl.first());await tab('Stores');await W(1500);await scroll(330)},
'cash-0':async()=>{await tab('Orders');await W(1300);await a.locator('[aria-label=Cashback]').evaluate(e=>e.scrollIntoView({behavior:'smooth',block:'center'}));await W(900)},
'cash-1':async()=>{await c(/^Withdraw$/);await type('#om-upi','asha@bank',80);await c('Send to my UPI');await W(1300)},
'bills-0':async()=>{await tab('Account');await x('Bills');await c('Add a bill');await type('#om-account','EL12345678',45);await c('See the bill');await W(900);const l=a.locator('#om-limit');if(!await l.count())await c(/Set|limit|Agree/);await c("Continue in your bank");await W(900);await c(/Approve|fingerprint|Allow|passkey|Confirm/i);await W(1500)},
'earn-0':async()=>{await tab('Earn');await W(900)},
'earn-1':async()=>{await c(/^Verify/);await W(700);await c('Share these two');await W(1000);await c('Set limits')},
'earn-2':async()=>{await W(300);await scroll(260);await scroll(500);await x("I've read this");await c('Start earning');await W(900);await c('Use fingerprint');await W(900);await c('Approve with passkey');await W(1800)},
'control-0':async()=>{await tab('Account');await x('Your budget');await W(500);await hit(a.locator('[role=dialog]').last().getByRole('button',{name:'Turn off'}));await W(900);await c('Use fingerprint');await W(1300)},
'end-0':async()=>{const cl=a.locator('[role=dialog]').last().getByRole('button',{name:'Close'});if(await cl.count())await cl.first().click();await a.locator('.om-tabs button',{hasText:'Agents'}).click();if(await a.locator('.om-back').count())await a.locator('.om-back').first().click();await W(500);await scroll(380,1400)},
'end-1':async()=>{await a.locator('html').evaluate(h=>h.ownerDocument.defaultView.scrollTo({top:0,behavior:'smooth'}))},
};
const cdp=await ctx.newCDPSession(p),fr=[];let n=0,w=[];
cdp.on('Page.screencastFrame',f=>{const name=String(n++).padStart(6,'0')+'.jpg';fr.push([f.metadata.timestamp,name]);w.push(fs.promises.writeFile(out+'/'+name,Buffer.from(f.data,'base64')));cdp.send('Page.screencastFrameAck',{sessionId:f.sessionId}).catch(()=>{})});
if(!dry)await cdp.send('Page.startScreencast',{format:'jpeg',quality:92,everyNthFrame:1});
const dur=JSON.parse(fs.readFileSync(__dirname+'/dur.json')),script=JSON.parse(fs.readFileSync(__dirname+'/script.json'));
const cues=[],total=script.reduce((s,x)=>s+x[3].length,0);let k=0;const t0=Date.now();await W(700);
const skip=(process.argv[3]||'').split(',');for(const [sid,kick,head,lines] of script){if(skip.includes(sid))continue;if(sid!=='intro')await p.evaluate(([k,h])=>{window.scene(k,h)},[kick,head]);await W(sid==='intro'?600:350);
 for(let i=0;i<lines.length;i++){const id=sid+'-'+i,t=Date.now();cues.push([id,t/1000,dur[id],lines[i]]);await p.evaluate(([c,b,id,H])=>{if(H[id])window.scene(...H[id]);if(id==='intro-3')document.body.className='';if(id==='end-2')document.body.className='fin';window.cap(c);window.bar(b)},[lines[i],++k/total,id,HEADS]);
  if(act[id])await act[id]();const left=dur[id]*1000-(Date.now()-t);console.log(id,'voice',dur[id].toFixed(1),'spare',(left/1000).toFixed(1));if(dry)await p.screenshot({path:`${__dirname}/x/dry-${String(k).padStart(2,'0')}.jpg`,type:'jpeg',quality:70});else await W(Math.max(0,left)+(i===lines.length-1?700:380));
}}
if(dry){await b.close();return}await W(2200);const end=Date.now()/1000;await cdp.send('Page.stopScreencast');await Promise.all(w);
fs.writeFileSync(__dirname+'/take.json',JSON.stringify({t0:t0/1000,end,cues,fr}));console.log('frames',fr.length,'secs',(end-t0/1000).toFixed(0),'fps',(fr.length/(end-t0/1000)).toFixed(1),'misses',miss.length);await b.close()})()
