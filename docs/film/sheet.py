import json,sys,subprocess,bisect
t=json.load(open('take.json'));ts=[x[0] for x in t['fr']]
want=sys.argv[2:];fs=[]
for c,(id,s,d,_) in enumerate(t['cues']):
    if want and not any(id.startswith(w) for w in want):continue
    e=t['cues'][c+1][1] if c+1<len(t['cues']) else t['end']
    for at in ([e-.5] if len(sys.argv)<3 or not want else [s+(e-s)*.5,e-.4]): fs.append('frames/'+t['fr'][max(0,bisect.bisect(ts,at)-1)][1])
n=len(fs);cols=5;inp=sum((['-i',f] for f in fs),[])
w=lambda i:f'{(i%cols)*480}_{(i//cols)*270}'
subprocess.run(['ffmpeg','-v','error','-y',*inp,'-filter_complex',''.join(f'[{i}]scale=480:270[a{i}];' for i in range(n))+''.join(f'[a{i}]' for i in range(n))+f'xstack=inputs={n}:layout='+'|'.join(map(w,range(n)))+':fill=black',sys.argv[1]],check=True)
