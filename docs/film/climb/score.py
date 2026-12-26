# The score, made with numpy: a lullaby on a music box, then horns over the clouds, then a march that climbs a tone with every camp. Nobody else's music.
import json,numpy as np,soundfile as sf
from sound import sr,rng,f,lp,T,Track,tick,whoosh,shimmer,pad,riser
D=json.load(open('time.json'));N=D['len'];sh={s['name']:s['at'] for s in D['shots']};L={l['id']:l for l in D['lines']};s=Track(N+.5)
def at(i,p):
    q=[t for w,t in L[i]['w'] if w.lower().startswith(p)];return q[0] if q else L[i]['at']+L[i]['dur']*L[i]['text'].lower().index(p)/len(L[i]['text'])
def box(m,d=1.8): t=T(d);return sum(np.sin(2*np.pi*f(m)*r*t)*g*np.exp(-k*t) for r,g,k in((1,1,3),(3.01,.3,6),(5.8,.12,11)))*np.minimum(1,t/.002)
def horn(ch,d,soft=.06):
    t=T(d+.25);y=np.zeros(len(t));a=np.minimum(1,t/soft)*np.minimum(1,np.maximum(0,d+.25-t)/.25)
    for m in ch:
        for det in(-.0022,.0019): y+=sum(np.sin(2*np.pi*f(m)*(1+det)*k*t+k)/k**1.45 for k in range(1,8))
    return lp(y,1700)*a*.16
def pluck(m,d=.32): t=T(d);return lp((np.sin(2*np.pi*f(m)*t)+.5*np.sin(4*np.pi*f(m)*t)+.3*np.sin(6*np.pi*f(m)*t))*np.exp(-11*t)*np.minimum(1,t/.003),2600)
def bass(m,d=.34): t=T(d);return lp((np.sin(2*np.pi*f(m)*t)+.4*np.sin(4*np.pi*f(m)*t))*np.exp(-5*t)*np.minimum(1,t/.004)*np.minimum(1,(d-t)/.03),900)
def drum(p=62,k=9): t=T(.5);return np.sin(2*np.pi*np.cumsum(p+60*np.exp(-28*t))/sr)*np.exp(-k*t)+.12*lp(rng.normal(size=len(t)),900)*np.exp(-30*t)
def step(): t=T(.16);return lp(rng.normal(size=len(t)),[1200,5200],'band')*np.exp(-26*t)*np.minimum(1,t/.012)
def snore(d=1.1): t=T(d);return lp(rng.normal(size=len(t)),[160,620],'band')*np.sin(np.pi*t/d)**2*(.6+.4*np.sign(np.sin(2*np.pi*24*t)))
# the lullaby
for i,m in enumerate([76,79,84,83,79,76,74,79,83,81,79,74]):
    q=.1+.4*i
    if q<sh['peak']-.25: s.add(box(m),q,.09,.3+.4*(i%2))
s.add(pad([48,55,64],max(1,sh['peak']-.2),.5,.4,.045),0,.5)
for q in(L['h0']['at']-1.05,L['h0']['at']+L['h0']['dur']-.35): s.add(snore(.95),max(0,q),.5,.4)
for i in range(3): s.add(box(96+i,.6),1.0+.28*i,.08,.3+.2*i)
# clouds part
p=sh['peak'];s.add(riser(min(1.2,p)),max(0,p-1.0),.28);s.add(drum(50,4),p+.12,.9);s.add(horn([43,55,62,67],1.3,.12),p+.12,.62);s.add(horn([48,60,64,72],1.5,.1),at('h1','crest')-.12,.55);s.add(shimmer(2),p+.2,.5)
# the march; every stop starts a tone higher
b=60/132;stop=sh['top']+.05;stops=[sh['ask'],sh['camp'],sh['rope'],stop];ch=[[60,64,67],[57,60,64],[53,57,60],[55,59,62]];tune=[72,None,76,79,None,76,74,72,71,None,74,79,None,74,71,67]
for z,(a,e) in enumerate(zip(stops,stops[1:])):
    up=2*z;n=0;t=a+.05
    while t<e-.12:
        c=ch[n//4%4];quiet=z==2 and at('h4','only')-.15<t;s.add(bass(c[0]-24+up+(7 if n%2 else 0)),t,.55);s.add(step(),t,.16,.35+.3*(n%2))
        if not quiet:
            for m in c: s.add(pluck(m+up),t+b/2,.085,.62)
            if n%4==0: s.add(drum(),t,.55)
            if n%4==2: s.add(drum(90,14),t,.3)
            m=tune[n%16]
            if m and z: s.add(box(m+up,.9),t,.06,.7)
            if z and n%8==7: s.add(horn([x+up for x in c],.2,.03),t,.3,.4)
        t+=b;n+=1
for q in D['shots'][1:]: s.add(whoosh(.42,300,3000),q['at']-.22,.2,.5)
for i in range(9): s.add(step(),at('h2','no')+.03+.055*i,.3,.2+.07*i)
s.add(shimmer(1),at('h3','new')+.6,.4)
for i,m in enumerate((84,88,91)): s.add(box(m,1),at('h3','interest')+.09*i,.11,.6)
q=at('h4','never')+.25;t=T(.5);s.add(np.sin(2*np.pi*np.cumsum(180+70*np.exp(-9*t))/sr)*np.exp(-9*t)*(1+.5*np.sin(2*np.pi*31*t)),q,.32,.55);s.add(horn([66,69,74],.9,.05),at('h4','sign')-.2,.4)
# the summit, and the joke
s.add(horn([50,57,62,66],1.5,.1),sh['top']+.15,.55);s.add(pad([50,57,62,66],L['h5']['at']+L['h5']['dur']-sh['top'],.3,.4,.05),sh['top'],.5)
for i in range(3): s.add(step(),sh['top']+.9+.16*i,.22,.45)
s.add(tick(1700),L['k2']['at']+.18,.5,.6);s.add(box(86,.7),L['k2']['at']+.2,.1,.6)
e=L['h5']['at']+L['h5']['dur'];s.add(drum(90,14),e+.08,.4);s.add(drum(70,10),e+.24,.5)
e=sh['end'];s.add(horn([43,55,62,67,71],1.6,.05),e+.1,.6);s.add(horn([48,60,67,72,76],2.4,.08),at('h6','your')-.05,.55);s.add(drum(50,4),e+.1,.8);s.add(shimmer(2),at('h6','your'),.5)
r=L['h7']['at'];s.add(pad([48,55,60,64],N-r+.3,.4,.8,.045),r-.1,.4)
for i,m in enumerate((79,84,88,91,96)): s.add(box(m,2),N-1.35+.09*i,.09,.3+.1*i)
s.room(.22);y=s.x[:int(N*sr)];y=y/np.sqrt((y**2).mean())*.075;y[-int(.3*sr):]*=np.linspace(1,0,int(.3*sr))[:,None];sf.write('bed.wav',np.tanh(y*1.4)/1.4,sr)
nar=np.zeros(len(y));oth=np.zeros(len(y))
for l in D['lines']:
    a,_=sf.read(f"v2/{l['id']}.wav");v=a[np.abs(a)>.02];a=a*(.11/np.sqrt((v**2).mean()));i=int(l['at']*sr);w=nar if l['who']=='n' else oth;w[i:i+len(a)]+=a[:len(w)-i]
sf.write('narr.wav',nar,sr);sf.write('cast.wav',oth,sr);print('len',N,'peak',round(np.abs(y).max(),2))
