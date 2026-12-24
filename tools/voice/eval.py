"""Tries a free on-device Hebrew voice (BlueTTS V3, MIT) on narration-like text: speed, how much of it a
speech recogniser understands, and an MP3 of every voice to listen to. Runs in .github/workflows/voice.yml."""
import glob, os, re, sys, time
import numpy as np, soundfile as sf
from scipy.signal import resample_poly
from huggingface_hub import snapshot_download

TEXT = [
    "בוקר אחד, הרבה לפני הזריחה, יצאנו לדרך. הכביש היה ריק, והאוויר היה קר וצלול.",
    "\"אתה בטוח שזה הכיוון?\" שאלה אמא שלי. לא עניתי מיד, כי גם אני לא הייתי בטוח.",
    "בשנת 1967 עברה המשפחה לדירה קטנה בחיפה, עם שלושה חדרים ומרפסת שהשקיפה אל הנמל.",
    "הוא למד שהניצחון הגדול ביותר הוא לא על אחרים, אלא על הפחד שמתחבא בתוכך.",
    "בסוף היום ישבנו מסביב למדורה, שתינו תה מתוק, ודיברנו על כל מה שעוד מחכה לנו.",
]
d = snapshot_download("notmax123/BlueV3-onnx", allow_patterns=["onnx/*", "voices/*"], local_dir="bundle")
total = 0
for f in sorted(glob.glob("bundle/**/*", recursive=True)):
    if os.path.isfile(f) and not f.startswith("bundle/.cache"): total += os.path.getsize(f); print(f"FILE {os.path.getsize(f)/1e6:8.1f} MB {f}")
print(f"TOTAL {total/1e6:.0f} MB, cpus {os.cpu_count()}")

from blue_onnx import BlueTTS  # the Hebrew pronunciation model is fetched separately (smaller than the bundled one)
asr = None
if os.environ.get("LISTEN"):
    from faster_whisper import WhisperModel
    asr = WhisperModel("ivrit-ai/whisper-large-v3-turbo-ct2", device="cpu", compute_type="int8")
norm = lambda s: re.sub(r"[^א-ת0-9 ]", "", s.replace("־", " ")).split()
def wer(a, b):
    a, b = norm(a), norm(b); p = list(range(len(b) + 1))
    for i, x in enumerate(a, 1):
        q = [i]
        for j, y in enumerate(b, 1): q.append(min(p[j] + 1, q[-1] + 1, p[j - 1] + (x != y)))
        p = q
    return p[-1], len(a)
os.makedirs("out", exist_ok=True)
for v in sorted(glob.glob("bundle/voices/*.json")):
    name = os.path.splitext(os.path.basename(v))[0]
    t0 = time.time(); tts = BlueTTS(onnx_dir="bundle/onnx", style_json=v); load = time.time() - t0
    tts.synthesize(TEXT[0], lang="he")
    parts, err, words, spent = [], 0, 0, 0
    for t in TEXT:
        t0 = time.time(); a, sr = tts.synthesize(t, lang="he"); spent += time.time() - t0
        a = np.asarray(a, dtype=np.float32).reshape(-1); parts += [a, np.zeros(int(sr * .35), np.float32)]
        if not asr: continue
        heard = " ".join(s.text for s in asr.transcribe(resample_poly(a, 160, sr // 100).astype(np.float32), language="he")[0])
        e, n = wer(t, heard); err += e; words += n
        if e: print(f"HEARD {name}: {heard.strip()}")
    audio = np.concatenate(parts); sf.write(f"out/{name}.mp3", audio, sr)
    print(f"VOICE {name}: load {load:.1f}s, {len(audio)/sr/spent:.1f}x realtime, word errors {f'{err}/{words}' if asr else 'not checked'}, {sum(map(len, TEXT))/(len(audio)/sr):.1f} chars/s", flush=True)
for f in glob.glob(os.path.expanduser("~/.cache/**/*.onnx"), recursive=True): print(f"G2P {os.path.getsize(f)/1e6:.0f} MB {f}")
