# skit + reveal + the recorded film from its first tap, with the talking scene after the tour of areas: one picture, one track
set -e
V=../video/v/bin/python
$V - <<'P'
import json,sys,os,subprocess,numpy as np,soundfile as sf
sys.path.insert(0,'.');import sound
from scipy.signal import resample_poly
sr=48000;R='../video/';F=24;D=json.load(open('time.json'));t=json.load(open(R+'take.json'))
voice=[(s,s+d+.35) for _,s,d,_ in t['cues']];cuts=[];P=t['fr']
for (a,_),(b,_) in zip(P,P[1:]):
    s=max([a]+[e for v,e in voice if v<b and e>a]);e=min([b]+[v for v,_ in voice if v>=s and v<b])
    if e-s>2: cuts.append((s+1.2,e))
m=lambda x:x-sum(min(x,b)-a for a,b in cuts if x>a)
fr=[(m(a),n) for a,n in P];cue=[[i,m(s),d,l] for i,s,d,l in t['cues']];end=m(t['end']);C={c[0]:c for c in cue}
t0=C['start-0'][1]-.9;tm=C['areas-1'][1]+C['areas-1'][2]+.55
sk,rv,tk=(D[q]['len'] for q in('skit','reveal','talk'));A=tm-t0;B=end-tm
at={'skit':0,'reveal':sk,'a':sk+rv,'talk':sk+rv+A,'b':sk+rv+A+tk};T=at['b']+B
o=open('list.txt','w')
def still(q):
    for i in range(round(D[q]['len']*F)): o.write(f"file 'fr/{q}/{i:05d}.jpg'\nduration {1/F:.6f}\n")
def rec(x,y):
    p=[(max(a,x),n) for a,n in fr if a<y];k=max(i for i,(a,_) in enumerate(p) if a<=x);p=p[k:]
    for i,(a,n) in enumerate(p):
        b=p[i+1][0] if i+1<len(p) else y
        if b>a:o.write(f"file '{R}frames/{n}'\nduration {b-a:.6f}\n")
still('skit');still('reveal');rec(t0,tm);still('talk');rec(tm,end);o.write(f"file '{R}frames/{fr[-1][1]}'\n");o.close()
N=int((T+1)*sr);narr=np.zeros(N);cast=np.zeros(N);bed=np.zeros((N,2));subs=[]
def put(w,p,at,txt):
    a,r=sf.read(p);a=resample_poly(a,sr//r if sr%r==0 else sr,1 if sr%r==0 else r);v=a[np.abs(a)>.02];a=a*(.11/np.sqrt((v**2).mean()));k=int(at*sr);w[k:k+len(a)]+=a;subs.append((at,at+len(a)/sr+.2,txt))
for q in('skit','reveal','talk'):
    for l in D[q]['lines']: put(narr if l['who']=='n' else cast,f"voice/{l['id']}.wav",at[q]+l['at'],{'n':'','asha':'Asha: ','kabir':'Kabir: '}[l['who']]+l['text'])
for i,s,d,l in cue:
    if s<t0: continue
    put(narr,R+f'voice/{i}.wav',(at['a']+s-t0 if s<tm else at['b']+s-tm)+.12,l)
subprocess.run([sys.executable,R+'music.py',str(A+B)],check=True);x,r=sf.read('music.wav');x=resample_poly(x,2,1)*.30
rms=lambda y:np.sqrt((y**2).mean());ref=rms(x)
def lay(y,s,a=.05,z=.05):
    n=len(y);e=np.minimum(1,np.arange(n)/sr/a)*np.minimum(1,(n-np.arange(n))/sr/z);k=int(s*sr);n=min(n,N-k);bed[k:k+n]+=(y*e[:,None])[:n]
k=int(A*sr);lay(x[:k],at['a'],.4,1.2);lay(x[k:],at['b'],1,.2)
for q,g in(('skit',1.5),('reveal',2.3),('talk',1.0)):
    y=getattr(sound,q)(D[q]).x[:int((D[q]['len']+(.6 if q=='reveal' else 0))*sr)];y=y*ref*g/rms(y);lay(np.tanh(y*1.1)/1.1,at[q],.02,.6)
print('beds',round(ref,3),'peak',round(np.abs(bed).max(),2),'T',round(T,1),{k:round(v,1) for k,v in at.items()})
sf.write('narr.wav',narr,sr);sf.write('cast.wav',cast,sr);sf.write('bed.wav',bed,sr);open('T','w').write(str(T));open('talk.at','w').write(str(at['talk']))
h=lambda s:'%02d:%02d:%02d,%03d'%(s//3600,s//60%60,s%60,s*1000%1000)
with open('offermate.srt','w') as f:
    for i,(a,b,l) in enumerate(sorted(subs)): f.write(f"{i+1}\n{h(a)} --> {h(b)}\n{l}\n\n")
P
T=$(cat T); K=$(python3 -c "print(float(open('talk.at').read())+4)")
note(){ echo "drawtext=fontfile=/usr/share/fonts/opentype/inter/Inter-Medium.otf:text='$1':x=56:y=40:fontsize=26:fontcolor=white@0.62:enable='between(t,$2,$3)'"; }
ffmpeg -v error -y -i narr.wav -i cast.wav -i bed.wav -filter_complex "[0:a]highpass=f=55,equalizer=f=130:t=q:w=0.9:g=3.5,equalizer=f=320:t=q:w=1.2:g=-1.5,equalizer=f=3200:t=q:w=1:g=2,acompressor=threshold=0.14:ratio=2.2:attack=12:release=160:makeup=1.3[a];[1:a]highpass=f=80,equalizer=f=3500:t=q:w=1:g=2,acompressor=threshold=0.14:ratio=2.2:attack=8:release=140:makeup=1.3,aecho=0.9:0.5:23|41:0.12|0.08,volume=1.25[b];[a][b]amix=inputs=2:normalize=0,asplit[v][k];[2:a][k]sidechaincompress=threshold=0.03:ratio=4:attack=60:release=600[d];[v][d]amix=inputs=2:normalize=0,volume=1.85,alimiter=limit=0.84:level=false,aresample=48000,aformat=channel_layouts=stereo[o]" -map "[o]" -t $T mix.wav
[ "$1" = sound ] || ffmpeg -v error -y -f concat -safe 0 -i list.txt -i mix.wav -filter_complex "[0:v]scale=1920:1080,fps=24,$(note 'Animated characters, computer-made voices' 0.8 6),$(note 'Screens of the demo app. Its own speech engine heard these words' $K $(python3 -c "print($K+7)")),fade=t=out:st=$(python3 -c "print($T-1)"):d=1,format=yuv420p[v]" -map "[v]" -map 1:a -t $T -c:v libx264 -preset fast -crf 20 -c:a aac -b:a 160k -movflags +faststart OfferMate-journey.mp4
