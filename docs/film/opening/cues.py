import json,numpy as np,soundfile as sf
L=json.load(open('lines.json'));gap={'s0':1.7,'s1':.3,'s2':.25,'s3':.35,'s4':.3,'s5':.45,'s6':.35,'s7':1.0,'s8':.5,'s9':.9,'r0':1.5,'t0':.7,'t1':1.0,'t2':3.3,'t3':3.4,'t4':1.3,'t5':.45}
out={}
def env(a,sr):
    h=sr//30;r=np.array([np.sqrt(np.mean(a[i:i+h]**2)) for i in range(0,len(a),h)]);r=r/np.percentile(r,92);r=np.clip((r-.12)*1.05,0,1);r=np.convolve(np.pad(r,1,'edge'),[.2,.6,.2],'valid');return [round(float(x),2) for x in r]
for q,ls in L.items():
    t=0;o=[]
    cuts=None
    for i,w,_,txt in ls:
        a,sr=sf.read(f'voice/{i}.wav');d=len(a)/sr
        if q=='reveal':
            if i=='r1': k1=o[0]['at']+o[0]['dur']+.9;cuts=[k1,k1+1.45,k1+2.9,k1+4.35];t=cuts[3]+1.75
            elif i=='r2': t+=1.0
            elif i=='r3': t+=.9
            else: t+=gap[i]
        else: t+=gap[i]
        o.append(dict(id=i,who=w,text=txt.replace('... ',' ') if i=='r1' else txt,at=round(t,3),dur=round(d,3),env=env(a,sr)));t+=d
    out[q]=dict(lines=o,len=round(t+{'skit':1.7,'reveal':1.1,'talk':1.0}[q],3),**({'cuts':cuts} if cuts else {}))
    print(q,out[q]['len'],[(x['id'],x['at'],x['dur']) for x in o],cuts)
json.dump(out,open('time.json','w'))
