import json,glob,numpy as np,soundfile as sf
from faster_whisper import WhisperModel
m=WhisperModel('base.en',device='cpu',compute_type='int8',cpu_threads=1)
def rd(f):
    a,sr=sf.read(f,dtype='float32');n=int(len(a)*16000/sr);return np.interp(np.arange(n)*sr/16000,np.arange(len(a)),a).astype('float32')
for sid,_,_,ls in json.load(open('script.json')):
    for i,l in enumerate(ls):
        s,_=m.transcribe(rd(f'voice/{sid}-{i}.wav'),beam_size=1);print(f'{sid}-{i}:',' '.join(x.text.strip() for x in s))
