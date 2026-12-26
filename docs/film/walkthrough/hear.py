# writes down what each narration take really says, next to what it should say; also dur.json. Args: only these ids
import json,re,sys,os,difflib,soundfile as sf
from faster_whisper import WhisperModel
m=WhisperModel('base.en',device='cpu',compute_type='int8',cpu_threads=2)
D='heard.json';h=json.load(open(D)) if os.path.exists(D) else {}
import numpy as np
def pcm(f):
    a,r=sf.read(f,dtype='float32');a=a if a.ndim==1 else a.mean(1)
    return np.interp(np.arange(0,len(a),r/16000),np.arange(len(a)),a).astype('float32')
n=lambda t:re.sub(r'[^a-z0-9 ]','',t.lower().replace('-',' ')).split()
for s in json.load(open('script.json')):
    for i,l in enumerate(s['lines']):
        k=f"{s['id']}-{i}";f=f'voice/{k}.wav'
        if not os.path.exists(f) or (sys.argv[1:] and k not in sys.argv[1:]):continue
        mt=os.path.getmtime(f)
        if h.get(k,{}).get('t')!=mt:
            t=' '.join(x.text.strip() for x in m.transcribe(pcm(f),language='en',beam_size=1)[0]);h[k]={'t':mt,'x':t,'d':sf.info(f).duration}
            json.dump(h,open(D,'w'))
        a,b=n(l.replace('asha:','')),n(h[k]['x']);r=difflib.SequenceMatcher(None,a,b).ratio();rate=len(a)/h[k]['d']
        if r<.86 or rate<1.7 or rate>4.2:print(f"{k} {r:.2f} {rate:.1f}w/s\n   {l}\n   {h[k]['x']}")
json.dump({k:v['d'] for k,v in h.items()},open('dur.json','w'));print('takes',len(h))
