#!/usr/bin/env python3
"""Smoke test of the app's speech models with the same sherpa-onnx version and settings.

A synthetic two-voice conversation (espeak-ng) is diarized with the app's config, and a
noisy copy is cleaned with DPDFNet. Prints accuracy, SNR gain and real-time factors.
"""
import hashlib, os, subprocess, sys, tarfile, time, urllib.request
import numpy as np
import soundfile as sf
from scipy.signal import lfilter, resample_poly
import sherpa_onnx

R = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
WORK = "/tmp/speech-check"
os.makedirs(WORK, exist_ok=True)


def fetch(url, name, sha):
    path = os.path.join(WORK, name)
    if not os.path.exists(path):
        urllib.request.urlretrieve(url, path)
    digest = hashlib.sha256(open(path, "rb").read()).hexdigest()
    assert digest == sha, f"{name}: {digest}"
    return path


seg_tar = fetch(f"{R}/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2", "seg.tar.bz2",
                "24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488")
with tarfile.open(seg_tar) as t:
    t.extractall(WORK)
segmentation = os.path.join(WORK, "sherpa-onnx-pyannote-segmentation-3-0/model.onnx")
embedding = fetch(f"{R}/speaker-recongition-models/wespeaker_en_voxceleb_CAM%2B%2B.onnx", "embedding.onnx",
                  "7acd352a0372de23ce49379b02864833b7f3f501b4ea25248fc977389f08e5fc")
denoise16 = fetch(f"{R}/speech-enhancement-models/dpdfnet2.onnx", "dpdfnet2.onnx",
                  "ce35d6025fc71df0ef10d1540e1b7916837bbfe5f6896deb744508d2cad487a9")


def say(voice, text):
    out = os.path.join(WORK, "v.wav")
    subprocess.run(["espeak-ng", "-v", voice, "-s", "155", "-w", out, text], check=True)
    x, sr = sf.read(out, dtype="float32")
    return resample_poly(x, 16000, sr).astype(np.float32)


lines = [
    ("en-us+m3", "Good morning, did you finish the report about the new office?"),
    ("en-us+f4", "Almost. I still need the numbers from the finance team."),
    ("en-us+m3", "They promised to send them before lunch today."),
    ("en-us+f4", "Then I can send you the final version this afternoon."),
    ("en-us+m3", "Great. Please include the chart we discussed last week."),
    ("en-us+f4", "Sure, and I will add a short summary at the top."),
    ("en-us+m3", "Perfect, the manager wants to read it before the meeting."),
    ("en-us+f4", "When is the meeting exactly, on Thursday or on Friday?"),
    ("en-us+m3", "Thursday at ten, in the big room on the second floor."),
    ("en-us+f4", "Okay, I will be there early to set up the projector."),
]
speaker_of = {"en-us+m3": 0, "en-us+f4": 1}
parts, truth, at = [], [], 0
gap = np.zeros(int(0.45 * 16000), np.float32)
for voice, text in lines:
    x = say(voice, text) * 0.6
    truth.append((at / 16000, (at + len(x)) / 16000, speaker_of[voice]))
    parts += [x, gap]
    at += len(x) + len(gap)
clean = np.concatenate(parts)
seconds = len(clean) / 16000

# --- Diarization with the app's settings -------------------------------------------
config = sherpa_onnx.OfflineSpeakerDiarizationConfig(
    segmentation=sherpa_onnx.OfflineSpeakerSegmentationModelConfig(
        pyannote=sherpa_onnx.OfflineSpeakerSegmentationPyannoteModelConfig(model=segmentation, window_shift_ratio=0.25),
        num_threads=2),
    embedding=sherpa_onnx.SpeakerEmbeddingExtractorConfig(model=embedding, num_threads=2),
    clustering=sherpa_onnx.FastClusteringConfig(num_clusters=-1, threshold=0.5),
    min_duration_on=0.25, min_duration_off=0.4)
assert config.validate()
sd = sherpa_onnx.OfflineSpeakerDiarization(config)
started = time.time()
result = sd.process(clean).sort_by_start_time()
diar_time = time.time() - started
found = sorted({s.speaker for s in result})
frames = np.arange(0, seconds, 0.01)
ref = np.full(len(frames), -1)
hyp = np.full(len(frames), -1)
for a, b, s in truth:
    ref[(frames >= a) & (frames < b)] = s
for s in result:
    hyp[(frames >= s.start) & (frames < s.end)] = s.speaker
speech = ref >= 0
best = 0.0
for mapping in ({0: 0, 1: 1}, {0: 1, 1: 0}):
    mapped = np.array([mapping.get(h, -1) for h in hyp])
    best = max(best, float(np.mean(mapped[speech] == ref[speech])))
print(f"diarization: {len(found)} speakers, accuracy {best:.3f}, {seconds:.1f}s audio in {diar_time:.2f}s (RTF {diar_time / seconds:.3f})")
for s in result[:6]:
    print(f"  {s.start:6.2f}-{s.end:6.2f} speaker {s.speaker}")

# --- DPDFNet noise reduction (as before recognition: 24 dB cap) ---------------------
rng = np.random.default_rng(7)
pink = lfilter([0.049922, -0.095993, 0.050612, -0.004408], [1, -2.494956, 2.017265, -0.522189], rng.standard_normal(len(clean)))
noise = (pink / np.sqrt(np.mean(pink ** 2)) * np.sqrt(np.mean(clean ** 2))).astype(np.float32)  # 0 dB SNR
noisy = np.clip(clean + noise, -1, 1).astype(np.float32)
dn = sherpa_onnx.OfflineSpeechDenoiser(sherpa_onnx.OfflineSpeechDenoiserConfig(
    model=sherpa_onnx.OfflineSpeechDenoiserModelConfig(
        dpdfnet=sherpa_onnx.OfflineSpeechDenoiserDpdfNetModelConfig(model=denoise16, attenuation_limit_db=24.0), num_threads=1)))
started = time.time()
out = dn(noisy, 16000)
den_time = time.time() - started
y = np.array(out.samples, dtype=np.float32)[: len(clean)]
n = min(len(y), len(clean))


def snr(estimate, reference):
    g = float(np.dot(estimate, reference) / max(np.dot(estimate, estimate), 1e-9))
    return 10 * np.log10(np.sum(reference ** 2) / max(np.sum((g * estimate - reference) ** 2), 1e-9))


before, after = snr(noisy[:n], clean[:n]), snr(y[:n], clean[:n])
print(f"denoise: sample rate {out.sample_rate}, SNR {before:.1f} dB -> {after:.1f} dB, {seconds:.1f}s in {den_time:.2f}s on one thread (RTF {den_time / seconds:.3f})")

ok = len(found) == 2 and best >= 0.85 and after - before >= 5 and out.sample_rate == 16000
print("PASS" if ok else "FAIL")
sys.exit(0 if ok else 1)
