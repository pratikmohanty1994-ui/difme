set -e
${PY:-python3} - <<'P'
import json,numpy as np,soundfile as sf,subprocess
t=json.load(open('take.json'))
# still pictures with nobody speaking are cut to 1.2 s
voice=[(s,s+d+.35) for _,s,d,_ in t['cues']];cuts=[];F=t['fr']
for (a,_),(b,_) in zip(F,F[1:]):
    s=max([a]+[e for v,e in voice if v<b and e>a]);e=min([b]+[v for v,_ in voice if v>=s and v<b])
    if e-s>2: cuts.append((s+1.2,e))
print('cuts',[(round(a-F[0][0]),round(b-a,1)) for a,b in cuts])
m=lambda x:x-sum(min(x,b)-a for a,b in cuts if x>a)
t['fr']=[[m(a),n] for a,n in F];t['cues']=[[i,m(s),d,l] for i,s,d,l in t['cues']];t['end']=m(t['end'])
t0=t['cues'][0][1]-.9;fr=[f for f in t['fr'] if f[0]>=t0-.5]
T=t['end']-t0;o=open('list.txt','w')
for i,(ts,n) in enumerate(fr):
    a=max(0,ts-t0);b=(fr[i+1][0]-t0) if i+1<len(fr) else T
    if b-a>0:o.write(f"file 'frames/{n}'\nduration {b-a:.5f}\n")
o.write(f"file 'frames/{fr[-1][1]}'\n");o.close()
sr=24000;x=np.zeros(int((T+1)*sr))
srt=open('OfferMate-by-Kaveq-journey.srt','w');f=lambda s:'%02d:%02d:%02d,%03d'%(s//3600,s//60%60,s%60,s*1000%1000)
for i,(id,s,d,l) in enumerate(t['cues']):
    a,_=sf.read(f'voice/{id}.wav');k=int((s-t0+.12)*sr);x[k:k+len(a)]+=a
    srt.write(f"{i+1}\n{f(s-t0)} --> {f(s-t0+d+.2)}\n{l.replace('asha:','Asha: ')}\n\n")
# one chapter per part, so that the team can jump to it
S=json.load(open('script.json'));at={i:s-t0 for i,s,_,_ in t['cues']};c=[(max(0,at[p['id']+'-0']-.6),p) for p in S]
with open('chapters.txt','w') as o:
    o.write(';FFMETADATA1\ntitle=OfferMate by Kaveq: the whole journey\n')
    for (a,p),b in zip(c,[a for a,_ in c[1:]]+[T]):o.write(f"[CHAPTER]\nTIMEBASE=1/1000\nSTART={int(a*1000)}\nEND={int(b*1000)}\ntitle={p['kick'].split('· ')[-1] or 'OfferMate by Kaveq'}\n")
sf.write('voice.wav',x/np.abs(x).max()*.9,sr);open('T','w').write(str(T))
P
T=$(cat T); ${PY:-python3} ../music.py $T
ffmpeg -v error -y -f concat -safe 0 -i list.txt -i voice.wav -i music.wav -i chapters.txt -map_metadata 3 -map_chapters 3 -filter_complex "[0:v]fps=30,fade=t=in:d=0.6,fade=t=out:st=$(python3 -c "print($T-1)"):d=1,format=yuv420p[v];[1:a]highpass=f=55,equalizer=f=130:t=q:w=0.9:g=3.5,equalizer=f=320:t=q:w=1.2:g=-1.5,equalizer=f=3200:t=q:w=1:g=2,acompressor=threshold=0.14:ratio=2.2:attack=12:release=160:makeup=1.3,asplit[n][k];[2:a]volume=0.30[m];[m][k]sidechaincompress=threshold=0.03:ratio=5:attack=60:release=700[d];[n][d]amix=inputs=2:normalize=0,loudnorm=I=-16:TP=-1.5:LRA=9,aresample=48000,aformat=channel_layouts=stereo[a]" -map "[v]" -map "[a]" -t $T -c:v libx264 -preset fast -crf 19 -c:a aac -b:a 160k -movflags +faststart OfferMate-by-Kaveq-journey.mp4
