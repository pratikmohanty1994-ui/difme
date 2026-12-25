# A soft pad and a slow piano-like arpeggio, made here: nobody else's music.
import numpy as np,soundfile as sf,sys
sr=24000;T=float(sys.argv[1]);n=int(T*sr);L=np.zeros(n);R=np.zeros(n);rng=np.random.default_rng(4)
f=lambda m:440*2**((m-69)/12)
prog=[[48,55,64,67,71],[45,52,60,64,67],[41,53,57,60,64],[43,50,59,62,67]];bar=5.2
def add(sig,t0,pan):
    i=int(t0*sr);m=min(len(sig),n-i)
    if m>0:L[i:i+m]+=sig[:m]*(1-pan);R[i:i+m]+=sig[:m]*pan
for b in range(int(T/bar)+1):
    ch=prog[b%4];d=bar+1.8;t=np.arange(int(d*sr))/sr;env=np.minimum(1,t/1.6)*np.minimum(1,(d-t)/1.8)
    for j,m in enumerate(ch):
        s=sum(np.sin(2*np.pi*f(m)*(1+det)*t+rng.uniform(0,6.28))+.25*np.sin(4*np.pi*f(m)*(1+det)*t) for det in(-.0016,0,.0017))
        add(.03*s*env,b*bar,.3+.1*j)
    if b>=2:
        for q in range(8):
            m=(ch+[ch[2]+12,ch[3]+12,ch[1]+12])[[1,2,3,5,4,6,3,2][q]]+12;t=np.arange(int(2.2*sr))/sr
            add(.05*np.exp(-2.6*t)*np.minimum(1,t/.008)*(np.sin(2*np.pi*f(m)*t)+.3*np.sin(4*np.pi*f(m)*t)*np.exp(-3*t)),b*bar+q*bar/8,.35+.3*(q%2))
x=np.stack([L,R],1)
for d,g in((.31,.32),(.47,.22),(.73,.14)):
    k=int(d*sr);x[k:]+=g*x[:-k][:,::-1]
fade=np.minimum(1,np.arange(n)/sr/2)*np.minimum(1,(n-np.arange(n))/sr/4)
x*=fade[:,None];sf.write('music.wav',x/np.abs(x).max()*.8,sr)
