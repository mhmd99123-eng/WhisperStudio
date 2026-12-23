#!/usr/bin/env python3
"""Makes the "overlapping voices" pack of the app (Overlap.kt, voices.h).

Usage: overlap_pack.py OUT.tar [--from FOLDER]

Two published ONNX models, both from one pinned revision of altunenes/parakeet-rs on Hugging Face:
the multitalker version of Parakeet Ultra (reads one chosen voice) and Nemotron-3 Diarization (who
talks when). MatMul weights go to 8 bits, and weights go to a file beside the graph, so ONNX Runtime
maps them instead of copying them into memory. The tar has fixed dates and order: the same input
gives the same SHA-256.
"""
import argparse, hashlib, io, os, shutil, sys, tarfile, tempfile

REPO, REVISION = "altunenes/parakeet-rs", "6dc29320cd91b7f89552bd27cf2042faebc65f70"
MT, DIAR = "multitalker-parakeet-ultra/", "nemotron-3-diarization/"
NOTICE = """The files of this pack

encoder.int8.onnx, encoder.int8.data, decoder_joint.onnx, vocab.txt
  Multitalker Parakeet Ultra, Creative Commons Attribution 4.0 (CC-BY-4.0),
  https://creativecommons.org/licenses/by/4.0/
  Based on Parakeet Ultra by Moondream and on NVIDIA's Parakeet TDT 0.6B v3 and multitalker
  Parakeet; ONNX version by Enes Altun (huggingface.co/altunenes/parakeet-rs).
  Changed here: MatMul weights stored in 8 bits, weights moved to a separate file.

voices.int8.onnx, voices.int8.data
  Nemotron-3 Diarization by NVIDIA, under the license below; ONNX version by Enes Altun
  (huggingface.co/altunenes/parakeet-rs). Changed here in the same way.

----------------------------------------------------------------------------

"""

def main():
    ap = argparse.ArgumentParser(); ap.add_argument("out"); ap.add_argument("--from", dest="source"); a = ap.parse_args()
    import onnx
    from onnxruntime.quantization import QuantType, quantize_dynamic
    if a.source: get = lambda f: os.path.join(a.source, f)
    else:
        from huggingface_hub import snapshot_download
        root = snapshot_download(REPO, revision=REVISION, allow_patterns=[MT + "*", DIAR + "*"], local_dir=tempfile.mkdtemp())
        get = lambda f: os.path.join(root, f)
    work = tempfile.mkdtemp(); pack = os.path.join(work, "pack"); os.makedirs(pack)
    def small(source, name):
        q = os.path.join(work, name + ".onnx")
        quantize_dynamic(source, q, weight_type=QuantType.QInt8, per_channel=True, op_types_to_quantize=["MatMul"])
        m = onnx.load(q)
        onnx.save_model(m, os.path.join(pack, name + ".onnx"), save_as_external_data=True, all_tensors_to_one_file=True, location=name + ".data", size_threshold=1024)
        os.remove(q)
    small(get(MT + "encoder-model.onnx"), "encoder.int8")
    small(get(DIAR + "nemotron3_diar_v3.onnx"), "voices.int8")
    shutil.copy(get(MT + "decoder_joint-model.onnx"), os.path.join(pack, "decoder_joint.onnx"))
    shutil.copy(get(MT + "vocab.txt"), os.path.join(pack, "vocab.txt"))
    open(os.path.join(pack, "LICENSES.txt"), "w").write(NOTICE + open(get(DIAR + "LICENSE"), encoding="utf-8").read())
    with tarfile.open(a.out, "w", format=tarfile.USTAR_FORMAT) as t:
        for n in ("LICENSES.txt", "vocab.txt", "voices.int8.onnx", "voices.int8.data", "encoder.int8.onnx", "encoder.int8.data", "decoder_joint.onnx"):
            p = os.path.join(pack, n); i = tarfile.TarInfo("overlap/" + n); i.size = os.path.getsize(p); i.mode = 0o644
            with open(p, "rb") as f: t.addfile(i, f)
            print(n, i.size, hashlib.sha256(open(p, "rb").read()).hexdigest())
    h = hashlib.sha256()
    with open(a.out, "rb") as f:
        while b := f.read(1 << 20): h.update(b)
    print("TAR", os.path.getsize(a.out), h.hexdigest())
    shutil.rmtree(work)

if __name__ == "__main__": main()
