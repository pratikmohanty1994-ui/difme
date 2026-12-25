# The score: a small late-night band made with numpy. Walking bass, brushes, vibraphone, finger snaps and soft brass; nobody else's music.
import json,numpy as np,soundfile as sf
from sound import sr,rng,f,lp,T,Track,tick,whoosh,shimmer,pad
D=json.load(open('time.json'));N=D['len'];sh={s['name']:s['at'] for s in D['shots']};L={l['id']:l for l in D['lines']};s=Track(N+.5)
wd=lambda i,p,n=0:[t for q,t in L[i]['w'] if q.lower().startswith(p)][n]
def bass(m,d=.42):
    t=T(d);return lp((np.sin(2*np.pi*f(m)*t)+.45*np.sin(4*np.pi*f(m)*t+.3)+.2*np.sin(6*np.pi*f(m)*t))*np.exp(-4.2*t)*np.minimum(1,t/.004)*np.minimum(1,(d-t)/.03)+.12*rng.normal(size=len(t))*np.exp(-160*t),1400)
def vibe(m,d=1.6):
    t=T(d);return (np.sin(2*np.pi*f(m)*t)+.28*np.sin(8*np.pi*f(m)*t)*np.exp(-9*t))*np.exp(-2.6*t)*np.minimum(1,t/.002)*(1+.18*np.sin(2*np.pi*5.4*t))
def snap():
    t=T(.12);n=rng.normal(size=len(t));return (lp(n,[1700,3400],'band')*np.exp(-60*t)+.6*lp(n,[900,1500],'band')*np.exp(-38*t))*2.2
def brush(d=.22):
    t=T(d);return lp(rng.normal(size=len(t)),4200,'high')*np.sin(np.pi*np.minimum(1,t/d))**1.5
def ride():
    t=T(.5);return sum(np.sin(2*np.pi*q*t+q) for q in(3130,4270,5310,6790,8120))*np.exp(-9*t)*.2+lp(rng.normal(size=len(t)),7000,'high')*np.exp(-26*t)*.35
def kick():
    t=T(.3);return np.sin(2*np.pi*np.cumsum(48+70*np.exp(-34*t))/sr)*np.exp(-11*t)
def brass(ch,d=.5,soft=.0):
    t=T(d+.15);y=np.zeros(len(t));a=np.minimum(1,t/(.03+soft))*np.minimum(1,np.maximum(0,d+.15-t)/.15)
    for m in ch:
        for det in(-.002,.0017): y+=sum(np.sin(2*np.pi*f(m)*(1+det)*k*t+k)/k**1.25 for k in range(1,9))
    return lp(y,1900)*a*(.65+.35*np.exp(-5*t))*.2
def bell(m): t=T(1.4);return sum(np.sin(2*np.pi*f(m)*r*t)*g*np.exp(-k*t) for r,g,k in((1,1,4),(2.76,.5,7),(5.4,.25,12)))
b=60/126;start=L['h0']['at']-.05;stop=L['a1']['at']-.12
# before he comes: a clock, a low string
for i in range(int(start*2)): s.add(tick(2500 if i%2 else 2000),i*.5+.15,.09,.62)
s.add(pad([45,52,60],start-.6,.8,.5,.05),.2,.5)
# E minor with a raised step: four bars, over and over, thicker as the journey goes
walk=[[40,43,47,49],[45,48,52,51],[47,51,54,53],[40,47,43,42]];ch=[[64,67,71,73],[64,69,72,76],[63,66,69,75],[64,67,71,78]];t=start;k=0
fade=lambda x:np.clip((x-start)/1.5,.45,1)
while t<stop-.05:
    bar,q=k//4%4,k%4;on=t>=sh['name']-.02;full=t>=sh['goa']-.02;quiet=sh['boss']-.05<=t<sh['job']-.1
    s.add(bass(walk[bar][q]),t,.62*fade(t),.48);
    if q%2: s.add(snap(),t,.42,.6)
    if on: s.add(brush(),t,.09,.35);s.add(brush(.12),t+b*.66,.07,.35)
    if full and not quiet:
        s.add(ride(),t,.12,.7);
        if q%2: s.add(ride(),t+b*.66,.08,.7)
        if q%2==0: s.add(kick(),t,.4)
    if on and q in(0,2): [s.add(vibe(m),t+(b*.66 if q==2 else 0)+.012*i,.05,.3+.12*i) for i,m in enumerate(ch[bar])]
    if full and not quiet and bar in(1,3) and q==3: s.add(brass(ch[bar][:3],.16),t+b*.66,.55,.4)
    if quiet and q==0: s.add(pad([c-12 for c in ch[bar][:3]],b*4,.3,.5,.035),t,.6)
    t+=b;k+=1
# the turns of the story
s.add(brass([64,67,71,75],.34,.02),L['h1']['at']-.42,.55,.45);s.add(shimmer(1.8),L['h1']['at'],.5)
for q in D['shots'][1:]:
    if q['wipe']: s.add(whoosh(.42,300,3000),q['at']-.22,.2,.5)
for i in range(3): s.add(bell([52,52,59][i]),[wd('h3','expired'),wd('h3','expired',1),wd('h3','vintage')][i],.1 if i<2 else .12)
w=wd('h3','works');[s.add(vibe(m,2),w+.05*i,.13,.3+.13*i) for i,m in enumerate((71,76,80,83))]
for i,q in enumerate((wd('h4','your'),wd('h4','partner'),wd('h4','another'),wd('h4','wait'))): s.add(brush(.16),q-.14,.4);s.add(vibe([71,74,76,79][i]),q,.13)
for i in range(4): s.add(tick(2500 if i%2 else 2000),wd('h4','patient')-.35+.28*i,.3)
for i,p in enumerate(('dinner','cab','groceries','bills')): s.add(bell([76,79,83,88][i]),wd('h5',p)-.02,.09,.35+.1*i)
s.add(kick(),wd('h5','paid')+.3,.5)
c=wd('h6','boss');s.add(shimmer(1),c-.1,.45)
for i in range(3): s.add(vibe([76,79,83][i],.8),sh['gate']+.75+.28*i,.12)
s.add(vibe(88,1),sh['finger']+.65,.12)
for i in range(12): s.add(bell(88+(i*5)%7),wd('h7','job')+.35+.075*i,.03,.35+.04*i)
for p,n,m in(('you',0,[64,68,71]),('you',1,[66,69,73]),('i',0,[64,68,71,76])): s.add(brass(m,.42),wd('h8',p,n)-.03,.65)
e=sh['card'];s.add(brass([52,59,64,68,71,78],1.3,.02),e,.75);s.add(bass(40,1.4),e,.8);s.add(ride(),e,.3);s.add(shimmer(1.7),e,.6)
for i,m in enumerate((76,80,83,87,90)): s.add(vibe(m,2),e+.07*i,.1,.2+.15*i)
s.room(.2);y=s.x[:int(N*sr)];y=y/np.sqrt((y**2).mean())*.075;sf.write('bed.wav',np.tanh(y*1.4)/1.4,sr)
nar=np.zeros(len(y));oth=np.zeros(len(y))
for l in D['lines']:
    a,_=sf.read(f"v2/{l['id']}.wav");v=a[np.abs(a)>.02];a=a*(.11/np.sqrt((v**2).mean()));i=int(l['at']*sr);w=nar if l['who']=='n' else oth;w[i:i+len(a)]+=a[:len(w)-i]
sf.write('narr.wav',nar,sr);sf.write('cast.wav',oth,sr);print('beats',k,'len',N,'peak',round(np.abs(y).max(),2))
