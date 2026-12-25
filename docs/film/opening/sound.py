# Everything heard besides the voices, made here with numpy: nobody else's music or recordings.
import numpy as np,json
from scipy.signal import butter,sosfilt
sr=48000;rng=np.random.default_rng(7);f=lambda m:440*2**((m-69)/12)
def lp(x,c,k='low',o=2): return sosfilt(butter(o,c,k,fs=sr,output='sos'),x)
def T(d): return np.arange(int(d*sr))/sr
class Track:
    def __init__(s,d): s.x=np.zeros((int(d*sr)+sr,2));s.d=d
    def add(s,sig,at,g=1,pan=.5):
        i=max(0,int(at*sr));m=min(len(sig),len(s.x)-i)
        if m>0: s.x[i:i+m,0]+=sig[:m]*g*np.sqrt(2*(1-pan));s.x[i:i+m,1]+=sig[:m]*g*np.sqrt(2*pan)
    def room(s,g=.25,ts=((.053,.5),(.097,.42),(.151,.35),(.233,.28),(.347,.2),(.51,.14),(.73,.1))):
        dry=s.x.copy()
        for d,a in ts:
            k=int(d*sr);s.x[k:]+=g*a*dry[:-k][:,::-1]
        return s
def pluck(m,d=.5):
    t=T(d);return (np.sin(2*np.pi*f(m)*t)+.35*np.sin(4*np.pi*f(m)*t)*np.exp(-9*t)+.12*np.sin(12.2*np.pi*f(m)*t)*np.exp(-30*t))*np.exp(-7*t)*np.minimum(1,t/.003)
def pop(p=620):
    t=T(.12);return np.sin(2*np.pi*(p*t+900*t*t))*np.exp(-34*t)*np.minimum(1,t/.002)
def buzz():
    t=T(.34);return lp(np.sign(np.sin(2*np.pi*139*t))+np.sign(np.sin(2*np.pi*147*t)),900)*.5*np.minimum(1,t/.01)*np.minimum(1,(.34-t)/.05)
def tick(p=2400):
    t=T(.05);return np.sin(2*np.pi*p*t)*np.exp(-140*t)+.4*rng.normal(size=len(t))*np.exp(-300*t)
def whoosh(d=.7,lo=300,hi=3800):
    t=T(d);n=rng.normal(size=len(t));y=np.zeros(len(t));e=np.sin(np.pi*np.minimum(1,t/d)**1.6)**2
    for c in np.geomspace(lo,hi,7):
        w=np.exp(-.5*((np.log(lo+(hi-lo)*(t/d)**1.5)-np.log(c))/.33)**2);y+=lp(n,[c*.8,c*1.25],'band')*w
    return y*e*1.6
def hit(d=2.6,p=62):
    t=T(d);ph=2*np.pi*np.cumsum(p*.55+p*1.1*np.exp(-16*t))/sr
    y=np.tanh(1.9*np.sin(ph)*np.exp(-2.1*t));y+=lp(rng.normal(size=len(t)),1500)*np.exp(-22*t)*.7
    return y*np.minimum(1,t/.002)
def riser(d):
    t=T(d);u=t/d;y=lp(rng.normal(size=len(t)),2600,'high')*u**3*.35
    for r in(1,1.5,2.01): y+=.16*np.sin(2*np.pi*np.cumsum(55*r*2**(1.6*u**2))/sr)*u**2
    return y*np.minimum(1,(d-t)/.03)
def shimmer(d=2.4):
    t=T(d);y=np.zeros(len(t))
    for _ in range(46):
        a=rng.uniform(0,d*.6);k=int(a*sr);q=t[:len(t)-k];y[k:]+=np.sin(2*np.pi*f(rng.choice([84,86,88,91,93,96,98,100]))*q)*np.exp(-6*q)*rng.uniform(.02,.07)
    return y
def pad(ch,d,a=.8,r=1.2,g=.05):
    t=T(d+r);y=np.zeros(len(t))
    for m in ch:
        for det in(-.0018,0,.0021): y+=np.sin(2*np.pi*f(m)*(1+det)*t+rng.uniform(0,6))+.3*np.sin(4*np.pi*f(m)*(1+det)*t)
    return y*g*np.minimum(1,t/a)*np.minimum(1,(d+r-t)/r)

def skit(D):
    """A light pizzicato walk, a clock, and a sound for each thing that pops up."""
    L={l['id']:l for l in D['lines']};s=Track(D['len']);b=.46
    bars=[[45,60,64,69],[45,60,64,69],[50,62,65,69],[52,62,64,68]];stop=L['s7']['at']-.35;k=0;t=.35
    while t<stop:
        c=bars[(k//8)%4];s.add(pluck(c[0]-(0 if k%8<4 else 5) if k%4==0 else 0,.7),t,.34,.45) if k%4==0 else None
        if k%2==1: [s.add(pluck(m+12,.3),t,.085,.35+.1*i) for i,m in enumerate(c[1:])]
        if k%8 in(3,6): s.add(pluck(c[2]+24,.35),t+b/4,.07,.7)
        t+=b/2;k+=1
    for i in range(int(D['len'])): s.add(tick(2600 if i%2 else 2100),i+.1,.05 if i+.1<stop else .13,.62)
    o=L['s0']['at']+L['s0']['dur']*.55;s.add(pop(),o,.3,.4);s.add(shimmer(1.2),o,.5,.4);s.add(pop(),L['s2']['at']+.75,.2,.45);s.add(buzz(),L['s2']['at']+.85,.13,.45)
    for i,q in enumerate((.12,.42,.68)): o=L['s4']['at']+L['s4']['dur']*q;s.add(pop(500+90*i),o,.24,.5+.1*i);s.add(buzz(),o+.28,.08,.5+.1*i)
    for i in range(15): s.add(pop(420+37*(i*5%9)),L['s6']['at']+.35+.13*i,.13,.2+.6*((i*7)%10)/10)
    s.add(whoosh(1.1,200,1600)[::-1],L['s6']['at']+2.1,.18)
    s.add(pad([57,69,76],.05,.002,1.7,.05),L['s7']['at']-.62,.4)       # the clock strikes
    for i,m in enumerate((57,60,64,67,72)): s.add(pad([m],3.6-.25*i,1.1,1.2,.055),L['s8']['at']+2.2+.25*i,.55,.3+.1*i)
    return s.room(.18)
def reveal(D):
    L={l['id']:l for l in D['lines']};c=D['cuts'];s=Track(D['len']);r1=L['r1']['at'];r2=L['r2']['at'];r3=L['r3']['at']
    s.add(lp(pad([33,45],c[0],1.4,.6,.13),240),0,.9);s.add(riser(c[0]-.4),.4,.38)
    for i in range(4): s.add(hit(2.4 if i<3 else 3.6,60-3*i),c[i],.62);s.add(whoosh(.55)[::-1],c[i]-.5,.24,.3+.4*(i%2))
    s.add(riser(r1-.55-c[3]),c[3],.42);s.add(shimmer(2.6),c[3]+.4,.8)
    bpm=.62;ch=[[45,57,64,69,72],[41,53,60,65,69],[48,55,64,67,72],[43,55,62,67,71]]
    at=L['r1']['at']+.45;s.add(hit(4.2,56),at,.8);s.add(whoosh(1.2,250,5000),at-.75,.3);s.add(shimmer(3),at,1)
    i=0;t=at
    while t<D['len']-.2:
        q=ch[i%4];d=min(bpm*4,D['len']-t);s.add(pad(q,d,.12 if i==0 else .5,.9,.042),t,1,.45);s.add(pad([q[0]-12],d,.05,.5,.11),t,.8)
        for j in range(8):
            if t+j*bpm/2<D['len']-.4: s.add(pluck(q[[1,2,3,4,3,2,4,3][j]]+12,.8),t+j*bpm/2,.1,.3+.4*(j%2))
            if j%2==0 and t+j*bpm/2<D['len']-.6: s.add(hit(.5,50),t+j*bpm/2,.17 if j%4 else .28)
        t+=bpm*4;i+=1
    for i in range(12): s.add(pop(520+45*(i%6)),r2+.25+.14*i,.1,.15+.7*((i*5)%12)/12)
    s.add(whoosh(.9),r3-.5,.25,.6)
    return s.room(.32)
def talk(D):
    L={l['id']:l for l in D['lines']};s=Track(D['len']);b=2.3;ch=[[48,55,64,67],[45,52,60,64],[41,53,57,60],[43,50,59,62]];t=.2;i=0
    while t<D['len']-1:
        q=ch[i%4];s.add(pad(q,b,.6,1,.03),t);[s.add(pluck(q[[1,2,3,2][j]]+12,.7),t+j*b/4,.075,.35+.3*(j%2)) for j in range(4)];t+=b;i+=1
    def say(k,ok=True):
        a,e=L[k]['at'],L[k]['at']+L[k]['dur']
        s.add(pluck(79,.4),a-.42,.16);s.add(pluck(84,.4),a-.32,.14)
        s.add(pluck(84,.4),e+.35,.14);s.add(pluck(88 if ok else 80,.6),e+.45,.16)
        if ok: s.add(whoosh(.5),e+1.15,.15,.75)
        else: s.add(buzz(),e+.55,.07,.7)
    say('t1');say('t2');say('t3',False)
    return s.room(.22)
