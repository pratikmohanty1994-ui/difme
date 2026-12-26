# Chosen takes -> tightened voices, the mouth movements, the moment each word is said and the shots (time.json)
import json,subprocess,os,numpy as np,soundfile as sf
from faster_whisper import WhisperModel
PICK=json.load(open('pick.json'));SR=48000;FAST={'n':1.06,'kabir':1.03,'asha':1.04};os.makedirs('v2',exist_ok=True)
GAP=dict(k0=.4,h0=.95,h1=1.05,k1=.6,h2=.45,h3=.5,h4=.5,a1=1.3,k2=.4,h5=.4,h6=.7,h7=.45)
def tight(a,sr,most):
    h=sr//100;e=np.array([np.sqrt((a[i:i+h]**2).mean()) for i in range(0,len(a),h)]);q=e<.017*np.abs(a).max();out=[];run=0
    for i,s in enumerate(q):
        run=run+1 if s else 0
        if run*.01<=most: out.append(a[i*h:(i+1)*h])
    return np.concatenate(out)
def env(a,sr):
    h=sr//30;r=np.array([np.sqrt(np.mean(a[i:i+h]**2)) for i in range(0,len(a),h)]);r=r/np.percentile(r,92);r=np.clip((r-.12)*1.05,0,1);r=np.convolve(np.pad(r,1,'edge'),[.2,.6,.2],'valid');return [round(float(x),2) for x in r]
m=WhisperModel('base.en',device='cpu',compute_type='int8');t=0;L=[]
for i,who,_,text,_ in json.load(open('lines.json')):
    a,sr=sf.read(f'voice/{PICK.get(i,i+"-0")}.wav');sf.write('v2/x.wav',tight(a,sr,.24 if who=='n' else .16),sr)
    subprocess.run(['ffmpeg','-v','error','-y','-i','v2/x.wav','-af',f'atempo={FAST[who]}','-ar',str(SR),f'v2/{i}.wav'],check=True);a,_=sf.read(f'v2/{i}.wav')
    w=[(q.word.strip(' ,.?!'),q.start) for s in m.transcribe(a[::3].astype('float32'),word_timestamps=True,initial_prompt='CrestMate.' if 'Crest' in text else None,condition_on_previous_text=False)[0] for q in s.words]
    t+=GAP[i];d=len(a)/SR;L.append(dict(id=i,who=who,at=round(t,3),dur=round(d,3),text=text,env=env(a,SR),w=[[q,round(t+s,3)] for q,s in w]));t+=d;print(i,round(L[-1]['at'],2),round(d,2),' '.join(q for q,_ in w))
at={l['id']:l['at'] for l in L};S=[('sleep',0,0),('peak',at['h1']-.75,1),('ask',at['k1']-.35,1),('camp',at['h3']-.25,1),('rope',at['h4']-.25,1),('top',at['a1']-1.05,1),('end',at['h6']-.4,1)]
end=round(t+1.1,2);json.dump(dict(lines=L,shots=[dict(name=n,at=round(a,3),wipe=w) for n,a,w in S],len=end),open('time.json','w'));print('LENGTH',end,[(n,round(a,1)) for n,a,_ in S])
