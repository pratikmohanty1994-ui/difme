# The narrator: an Indian English voice made for this film, no real person's. A Kokoro Hindi voice (Apache-2.0) speaks English
# from phonemes changed the Indian way; Chatterbox (MIT) then speaks every line in that voice, with the feeling set per line.
#   python tts.py ref            makes ref.wav (in the environment with kokoro_onnx)
#   python tts.py say [id ...]   speaks the lines that have no file yet, or the ones named (in the one with chatterbox)
import json, os, re, sys, numpy as np, soundfile as sf
DEEP = 1.11     # played this much slower: pitch and chest go down together
FEEL = {'intro': .62, 'approve': .6, 'areas': .65, 'partner': .72, 'travel': .7, 'earn': .65, 'end': .75, 'trust': .45, 'budget': .5, 'turn': .5}
MORE = {'intro-0': .5, 'intro-1': .5, 'intro-2': .7, 'intro-3': .72, 'intro-4': .75, 'trust-0': .6, 'partner-3': .8, 'watch-2': .7, 'travel-0': .75, 'control-3': .6}

def ref():
    from kokoro_onnx import Kokoro
    k = Kokoro('kokoro-v1.0.onnx', 'voices-v1.0.bin')
    p = k.tokenizer.phonemize("What if someone did all of that for you? Someone who never gets tired, and never goes over your budget? Now, this is the most important part. You stay in charge, always.", 'en-gb')
    # v and w fall together, th and dh are dental stops, t and d are retroflex, long vowels stay pure
    for a, b in [('ɹ', 'ɾ'), ('tʃ', 'ʧ'), ('dʒ', 'ʤ'), ('t', 'ʈ'), ('d', 'ɖ'), ('θ', 't'), ('ð', 'd'), ('w', 'ʋ'), ('v', 'ʋ'), ('əʊ', 'oː'), ('eɪ', 'eː'), ('ʌ', 'ə'), ('ɒ', 'ɔ'), ('ɜː', 'əɾ')]:
        p = p.replace(a, b)
    a, sr = k.create(p, voice='hm_omega', speed=0.96, lang='en-us', is_phonemes=True)
    sf.write('ref.wav', a, int(sr / 1.05))

def parts(t):
    out = ['']
    for s in re.split(r'(?<=[.?!])\s+', t):
        if out[-1] and len(out[-1]) + len(s) > 170: out.append('')
        out[-1] = (out[-1] + ' ' + s).strip()
    return out

def say(only):
    import librosa, torch
    from chatterbox.tts import ChatterboxTTS
    torch.set_num_threads(4)
    m = ChatterboxTTS.from_local(os.environ['CHATTERBOX'], 'cpu')
    m.prepare_conditionals('ref.wav', exaggeration=.6)
    seed = int(os.environ.get('SEED', '7'))
    for sid, _, _, lines in json.load(open('script.json')):
        for n, l in enumerate(lines):
            i, f = f'{sid}-{n}', f'voice/{sid}-{n}.wav'
            if (only and i not in only) or (not only and os.path.exists(f)): continue
            for a, b in [('OfferMate', 'Offer Mate'), ('masked ID', 'masked I.D.'), ('passkey', 'pass key'), ("that you're an adult", 'that you are an adult'), ('Pause it, and', 'Pause it. And'), ('UPI', 'U.P.I.'), ('KYC', 'K.Y.C.'), ('GPS', 'G.P.S.'), ('AI ', 'A.I. '), ('AI.', 'A.I.'), ('...', ',')]: l = l.replace(a, b)
            x = []
            for t in parts(l):
                torch.manual_seed(seed)
                a = m.generate(t, exaggeration=MORE.get(i, FEEL.get(sid, .55)), cfg_weight=.4, temperature=.72).squeeze().numpy()
                k = np.where(np.abs(librosa.effects.preemphasis(a)) > .004)[0]
                x += [a[max(0, k[0] - 500):k[-1] + 2600], np.zeros(int(.16 * m.sr))]
            a = np.concatenate(x[:-1]); a = librosa.resample(a, orig_sr=m.sr, target_sr=int(m.sr * DEEP))
            sf.write(f, a / np.abs(a).max() * .85, m.sr); print(i, round(len(a) / m.sr, 1), flush=True)

if __name__ == '__main__':
    ref() if sys.argv[1] == 'ref' else say(sys.argv[2:])
