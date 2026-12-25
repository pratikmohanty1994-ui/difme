import json,sys,numpy as np,soundfile as sf
from kokoro_onnx import Kokoro
k=Kokoro('kokoro-v1.0.onnx','voices-v1.0.bin')
part=int(sys.argv[1])
v=k.get_voice_style('af_heart')
i=0
for sid,_,_,lines in json.load(open('script.json')):
    for n,l in enumerate(lines):
        i+=1
        if part<2 and i%2!=part: continue
        s=l.replace('OfferMate','Offer Mate').replace('Aadhaar','Aadhar').replace('Asha ','Aasha ')
        s=s.replace('masked ID','masked I D').replace('GPS','G P S').replace('UPI','U P I')
        s=s.replace('KYC','K Y C')
        import os
        if len(sys.argv)==2 and os.path.exists(f'voice/{sid}-{n}.wav'): continue
        if len(sys.argv)>2 and f'{sid}-{n}' not in sys.argv[2:]: continue
        a,sr=k.create(s,voice=v,speed=0.94,lang='en-us')
        nz=np.where(np.abs(a)>0.004)[0]; a=a[max(0,nz[0]-600):nz[-1]+2400]
        sf.write(f'voice/{sid}-{n}.wav',a,sr)
