# Every line of the journey in the ad's narrator voice. SEED picks another take. python say.py [id ...]
import json,os,re,sys,numpy as np,soundfile as sf,torch,librosa
from chatterbox.tts import ChatterboxTTS
torch.set_num_threads(4);m=ChatterboxTTS.from_local(os.environ['CHATTERBOX'],'cpu');only=sys.argv[1:];seed=int(os.environ.get('SEED','7'))
FIX=[('OfferMate','Offer Mate'),('Kaveq','Kaveck'),('UPI','U.P.I.'),('GPS','G.P.S.'),('ID ','I.D. '),('Aadhaar','Aadhar'),('passkey','pass key'),('Passkey','Pass key')]
def parts(t):
    o=['']
    for s in re.split(r'(?<=[.?!])\s+',t):
        if o[-1] and len(o[-1])+len(s)>150:o.append('')
        o[-1]=(o[-1]+' '+s).strip()
    return o
m.prepare_conditionals('ref.wav',exaggeration=.6)
for x in json.load(open('script.json')):
    for n,l in enumerate(x['lines']):
        i=f"{x['id']}-{n}";f=f'voice/{i}.wav'
        if l.startswith('asha:') or (only and i not in only) or (not only and os.path.exists(f)):continue
        for a,b in FIX:l=l.replace(a,b)
        y=[]
        for t in parts(l):
            torch.manual_seed(seed);a=m.generate(t,exaggeration=.58,cfg_weight=.37,temperature=.73).squeeze().numpy()
            k=np.where(np.abs(librosa.effects.preemphasis(a))>.004)[0];y+=[a[max(0,k[0]-450):k[-1]+2400],np.zeros(int(.14*m.sr))]
        a=librosa.resample(np.concatenate(y[:-1]),orig_sr=m.sr,target_sr=int(m.sr*1.11));sf.write(f,a/np.abs(a).max()*.85,m.sr);print(i,round(len(a)/m.sr,1),flush=True)
