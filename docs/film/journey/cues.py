# Chosen takes -> tightened voices, the timeline, the mouth movements and the moment each word is said (time.json)
import json,subprocess,sys,os,numpy as np,soundfile as sf
from faster_whisper import WhisperModel
PICK=json.load(open('pick.json'));SR=48000;FAST={'n':1.09,'kabir':1.04,'asha':1.05};os.makedirs('v2',exist_ok=True)
#      line, who, gap before, shown text
SEQ=[('k0','kabir',.35,"Five thousand off! But only on a card I don't have!"),('s7','asha',.12,"Kabir. It is midnight!"),('h0','n',.45,"Good evening. I hear there's a discount."),('k1','kabir',.12,"Who are you?"),
('h1','n',.3,"OfferMate. Your personal superagent."),('t1','asha',.4,"Book a flight to Goa on Saturday, for two people."),('h2','n',.45,"Goa. An excellent choice."),
('h3','n',.5,"But first, the coupons. Expired. Expired. Ah, vintage. And this one... works."),('h4','n',.4,"Four ways to pay less. Your card. A partner's card. Another card of yours. Or, we wait. I am very patient."),
('h5','n',.35,"Dinner? Booked. Cab? Outside. Groceries? On the way. Bills? Paid. All before your coffee gets cold."),('h6','n',.35,"You, of course, remain the boss. You set the limits. You approve, with your fingerprint. The card network checks my every move. And your card number? Even I can't see it."),
('h7','n',.3,"And that card you never use? I'll find it a job."),('h8','n',.4,"OfferMate. You save. You earn. I do the running."),('a1','asha',.3,"Can it do the dishes?"),('h9','n',.35,"Even I have limits.")]
def tight(a,sr,most):
    h=sr//100;e=np.array([np.sqrt((a[i:i+h]**2).mean()) for i in range(0,len(a),h)]);q=e<.012*np.abs(a).max()/.85*1.2;out=[];run=0
    for i,s in enumerate(q):
        run=run+1 if s else 0
        if run*.01<=most: out.append(a[i*h:(i+1)*h])
    return np.concatenate(out)
def env(a,sr):
    h=sr//30;r=np.array([np.sqrt(np.mean(a[i:i+h]**2)) for i in range(0,len(a),h)]);r=r/np.percentile(r,92);r=np.clip((r-.12)*1.05,0,1);r=np.convolve(np.pad(r,1,'edge'),[.2,.6,.2],'valid');return [round(float(x),2) for x in r]
m=WhisperModel('base.en',device='cpu',compute_type='int8');t=0;L=[]
for i,who,gap,text in SEQ:
    a,sr=sf.read(f"voice/{PICK.get(i,i)}.wav");a=tight(a,sr,.2 if who=='n' else .16);sf.write('v2/x.wav',a,sr)
    subprocess.run(['ffmpeg','-v','error','-y','-i','v2/x.wav','-af',f'rubberband=tempo={FAST[who]}:formant=preserved' if '--rb' in sys.argv else f'atempo={FAST[who]}','-ar',str(SR),f'v2/{i}.wav'],check=True)
    a,_=sf.read(f'v2/{i}.wav');x=a[::3].astype('float32');w=[(q.word.strip(' ,.?!'),q.start) for s in m.transcribe(x,word_timestamps=True,initial_prompt='OfferMate. Goa.',condition_on_previous_text=False)[0] for q in s.words];t+=gap;d=len(a)/SR
    L.append(dict(id=i,who=who,at=round(t,3),dur=round(d,3),text=text,env=env(a,SR),w=[[q,round(t+s,3)] for q,s in w]));t+=d;print(i,round(L[-1]['at'],2),round(d,2),' '.join(q for q,_ in w))
at={l['id']:l for l in L};wd=lambda i,p,n=0:[s for q,s in at[i]['w'] if q.lower().startswith(p)][n]
def parts(i,cut):   # long lines are shown a sentence at a time
    s=at[i]['text'];P=[];
    for (p,n,frm),nx in zip(cut,cut[1:]+[(0,0,len(s))]): P.append([wd(i,p,n) if p else at[i]['at'],s[frm:nx[2]].strip()])
    at[i]['parts']=P
f=lambda i,x:at[i]['text'].index(x)
parts('h3',[('',0,0),('expired',0,f('h3','Expired')),('and',0,f('h3','And this'))]);parts('h4',[('',0,0),('your',0,f('h4','Your card')),('or',0,f('h4','Or, we'))]);parts('h5',[('',0,0),('groceries',0,f('h5','Groceries')),('all',0,f('h5','All'))]);parts('h6',[('',0,0),('you',1,f('h6','You set')),('the',2 if len([1 for q,_ in at['h6']['w'] if q.lower()=='the'])>2 else 1,f('h6','The card')),('and',0,f('h6','And your'))])
b=lambda i,g=.2:round(at[i]['at']-g,3)
H=[('sofa',0,0),('name',b('h1',.22),1),('ask',b('t1',.3),1),('goa',b('h2',.25),1),('gallery',b('h3',.25),1),('ways',b('h4',.22),1),('evening',b('h5',.2),1),('boss',b('h6',.2),1),('limits',wd('h6','you',1)-.1,0),('finger',wd('h6','you',2)-.1,0),('gate',at['h6']['parts'][2][0]-.1,0),('secret',at['h6']['parts'][3][0]-.1,0),('job',b('h7',.2),1),('end',b('h8',.22),1),('dishes',b('a1',.2),1),('card',at['h9']['at']+at['h9']['dur']+.3,1)]
end=round(H[-1][1]+1.9,2);json.dump(dict(lines=L,shots=[dict(name=n,at=round(a,3),wipe=w) for n,a,w in H],len=end),open('time.json','w'));print('LENGTH',end,[(n,round(a,1)) for n,a,_ in H])
