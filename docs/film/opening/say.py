import json,os,sys,re,numpy as np,soundfile as sf,torch,librosa
from chatterbox.tts import ChatterboxTTS
torch.set_num_threads(4);m=ChatterboxTTS.from_local('../cb/m','cpu');only=sys.argv[1:];seed=int(os.environ.get('SEED','7'));os.makedirs('voice',exist_ok=True)
L=[x for v in json.load(open('lines.json')).values() for x in v]
for who,ref,deep in (('kabir','ref-kabir.wav',1.0),('asha','ref-asha.wav',1.0),('n','../video/ref.wav',1.11)):
    todo=[x for x in L if x[1]==who and (x[0] in only if only else not os.path.exists(f'voice/{x[0]}.wav'))]
    if not todo:continue
    m.prepare_conditionals(ref,exaggeration=.65)
    for i,_,e,t in todo:
        torch.manual_seed(seed);t=t.replace('OfferMate','Offer Mate')
        a=m.generate(t,exaggeration=e,cfg_weight=.4,temperature=.75).squeeze().numpy();k=np.where(np.abs(librosa.effects.preemphasis(a))>.004)[0];a=a[max(0,k[0]-500):k[-1]+2600]
        if deep>1:a=librosa.resample(a,orig_sr=m.sr,target_sr=int(m.sr*deep))
        sf.write(f'voice/{i}.wav',a/np.abs(a).max()*.85,m.sr);print(i,round(len(a)/m.sr,1),flush=True)
