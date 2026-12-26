# The narrator's lines; the ones with the name are said several ways so that the best can be picked (pick.py)
import json,os,sys,numpy as np,soundfile as sf,torch,librosa
from chatterbox.tts import ChatterboxTTS
torch.set_num_threads(4);W=os.environ.get('OUT','./');m=ChatterboxTTS.from_local(os.environ['CHATTERBOX'],'cpu');L=json.load(open(W+'lines.json'));only=sys.argv[1:]
for i,who,e,t,seeds in sorted(L,key=lambda x:x[1]):
    if who!=globals().get('was'): was=who;m.prepare_conditionals({'n':'ref-narrator.wav','kabir':'ref-kabir.wav','asha':'ref-asha.wav'}[who],exaggeration=.65)
    if only and i not in only: continue
    name=next((x for x in ('OfferMate','CrestMate') if x in t),'')
    for n,(say,s) in enumerate([(v,s) for v in ([name.replace('Mate',' Mayt'),name.replace('Mate',' Mate')] if name else ['']) for s in seeds]):
        o=W+f'voice/{i}-{n}.wav'
        if os.path.exists(o): continue
        torch.manual_seed(s);a=m.generate(t.replace(name,say) if name else t,exaggeration=e,cfg_weight=.35,temperature=.75).squeeze().numpy()
        k=np.where(np.abs(librosa.effects.preemphasis(a))>.004)[0];a=a[max(0,k[0]-400):k[-1]+2200];a=librosa.resample(a,orig_sr=m.sr,target_sr=int(m.sr*1.11)) if who=='n' else a;sf.write(o,a/np.abs(a).max()*.85,m.sr);print(i,n,say,round(len(a)/m.sr,1),flush=True)
