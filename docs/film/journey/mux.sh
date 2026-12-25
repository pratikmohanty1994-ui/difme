# score, voices and frames into one film; frames come from render.cjs, times from cues.py
set -e
V=${PYTHON:-python3}
PYTHONPATH=${SOUND:-../opening} $V score.py
bash mix.sh
ffmpeg -v error -y -framerate 30 -i fr/%05d.jpg -i mix.wav -c:v libx264 -preset slow -crf 17 -pix_fmt yuv420p -vf "scale=in_range=full:out_range=tv" -color_range tv -c:a aac -b:a 192k -shortest -movflags +faststart offermate-superagent.mp4
