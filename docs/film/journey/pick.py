# Every take is written down by a recogniser; for the name, the vowel of "mate" is measured (F2 is high in "mate", low in "mote")
import json,glob,numpy as np,soundfile as sf
from scipy.signal import resample_poly
from scipy.linalg import solve_toeplitz
def lpc(w,p):
    r=np.correlate(w,w,"full")[len(w)-1:len(w)+p];r[0]*=1.0001;return np.r_[1,-solve_toeplitz(r[:p],r[1:p+1])]
from faster_whisper import WhisperModel
L={l[0]:l[3] for l in json.load(open('lines.json'))};named=lambda k:'Mate' in L.get(k.split('-')[0],'')
m=WhisperModel('base.en',device='cpu',compute_type='int8');out={}
def f2(x,sr):
    x=resample_poly(x,5,12);r=[]
    for i in range(0,len(x)-250,100):
        w=x[i:i+250]*np.hamming(250)
        if np.sqrt((w**2).mean())<.03: continue
        a=lpc(np.append(w[0],w[1:]-.97*w[:-1]),11);z=[q for q in np.roots(a) if q.imag>0];f=sorted((np.angle(q)*10000/2/np.pi,-np.log(abs(q))*10000/np.pi) for q in z)
        f=[a for a,b in f if a>200 and b<450]
        if len(f)>1: r.append(f[1])
    return round(float(np.median(r))) if r else 0
for f in sorted(glob.glob('voice/*.wav')):
    a,sr=sf.read(f,dtype='float32');n=int(len(a)*16000/sr);x=np.interp(np.arange(n)*sr/16000,np.arange(len(a)),a).astype('float32')
    w=[(q.word.strip(),round(q.start,2),round(q.end,2)) for s in m.transcribe(x,word_timestamps=True,initial_prompt=('CrestMate.' if 'CrestMate' in str(L) else 'OfferMate.') if named(f.split('/')[1]) else None)[0] for q in s.words]
    k=f.split('/')[1][:-4];out[k]=dict(dur=round(len(a)/sr,2),words=w);e=''
    if named(k):
        e=[q for q in w if q[0].lower().startswith(('offermate','crestmate','mate','offer','crest'))];t=e[-1] if len(e)>1 and e[-1][0].lower().startswith('mate') else (e[0] if e else None)
        if t: s0=t[1] if t[0].lower().startswith('mate') else t[1]+.55*(t[2]-t[1]);e='F2 %s'%f2(a[int(s0*sr):int(t[2]*sr)],sr)
    print(k,out[k]['dur'],' '.join(q[0] for q in w),e)
json.dump(out,open('heard.json','w'))
