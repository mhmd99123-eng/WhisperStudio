#!/usr/bin/env python3
"""Parakeet Ultra -> a NeMo archive that whisper.cpp's Parakeet converter reads.

Parakeet Ultra (Moondream, CC-BY-4.0) is a post-train of NVIDIA's parakeet-tdt-0.6b-v3: same
architecture, tokenizer and size, published as transformers ParakeetForTDT safetensors. The v3
.nemo archive supplies the config, tokenizer and preprocessing; each of its weights is replaced
by Ultra's tensor of the same name in transformers' NeMo->HF mapping (convert_nemo_to_hf.py).
Every replaced tensor must have the same shape; the report lists what was not replaced.

Usage: ultra_convert.py <v3 .nemo> <directory with Ultra *.safetensors> <output .nemo>"""
import glob, io, os, re, sys, tarfile

import torch
from safetensors.torch import load_file

# transformers/models/parakeet/convert_nemo_to_hf.py (NEMO_TO_HF + NEMO_TDT, same order).
MAPPING = {
    r"encoder\.pre_encode\.conv\.": r"encoder.subsampling.layers.",
    r"encoder\.pre_encode\.out\.": r"encoder.subsampling.linear.",
    r"encoder\.pos_enc\.": r"encoder.encode_positions.",
    r"encoder\.layers\.(\d+)\.conv\.batch_norm\.": r"encoder.layers.\1.conv.norm.",
    r"decoder\.decoder_layers\.0\.(weight|bias)": r"ctc_head.\1",
    r"linear_([kv])": r"\1_proj",
    r"linear_out": r"o_proj",
    r"linear_q": r"q_proj",
    r"pos_bias_([uv])": r"bias_\1",
    r"linear_pos": r"relative_k_proj",
    r"decoder\.prediction\.embed\.": r"decoder.embedding.",
    r"decoder\.prediction\.dec_rnn\.lstm\.": r"decoder.lstm.",
    r"joint\.enc\.": r"encoder_projector.",
    r"joint\.pred\.": r"decoder.decoder_projector.",
    r"joint\.joint_net\.2\.": r"joint.head.",
}


def hf_name(key):
    for pattern, replacement in MAPPING.items():
        key = re.sub(pattern, replacement, key)
    return key


nemo_path, ultra_dir, out_path = sys.argv[1:4]
ultra = {}
for f in sorted(glob.glob(os.path.join(ultra_dir, "*.safetensors"))):
    ultra.update(load_file(f))
# A saved wrapper may prefix every name ("model."); strip a prefix shared by all names.
for prefix in ("model.", "parakeet."):
    if ultra and all(k.startswith(prefix) for k in ultra):
        ultra = {k[len(prefix):]: v for k, v in ultra.items()}
print(f"Ultra: {len(ultra)} tensors, e.g. {sorted(ultra)[:3]}")

with tarfile.open(nemo_path, "r") as tar:
    members = tar.getmembers()
    weights = next(m for m in members if m.name.endswith("model_weights.ckpt"))
    state = torch.load(io.BytesIO(tar.extractfile(weights).read()), map_location="cpu", weights_only=True)
    state = state.get("state_dict", state)
    print(f"v3: {len(state)} tensors")

    replaced, kept, similarity, used = [], [], [], set()
    for key, value in state.items():
        if not torch.is_tensor(value) or key.endswith("featurizer.window") or key.endswith("featurizer.fb"):
            kept.append(key); continue
        name = hf_name(key)
        new = ultra.get(name)
        if new is None:
            kept.append(key); continue
        if tuple(new.shape) != tuple(value.shape):
            sys.exit(f"shape mismatch: {key} {tuple(value.shape)} vs {name} {tuple(new.shape)}")
        if value.is_floating_point() and value.numel() > 1:
            a, b = value.double().flatten(), new.double().flatten()
            similarity.append((float(torch.nn.functional.cosine_similarity(a, b, dim=0)), key))
        state[key] = new.to(value.dtype)
        replaced.append(key); used.add(name)

    weights_total = sum(1 for k, v in state.items() if torch.is_tensor(v) and v.is_floating_point())
    similarity.sort()
    print(f"replaced {len(replaced)} of {len(state)} tensors ({weights_total} floating point)")
    print("kept from v3:", [k for k in kept if not k.endswith("num_batches_tracked")][:20],
          f"(+{sum(1 for k in kept if k.endswith('num_batches_tracked'))} num_batches_tracked)")
    print("Ultra tensors not used:", sorted(set(ultra) - used)[:20], f"({len(set(ultra) - used)} in all)")
    if similarity:
        values = [s for s, _ in similarity]
        print(f"cosine to v3: min {values[0]:.4f} ({similarity[0][1]}), median {values[len(values) // 2]:.5f}, "
              f"identical {sum(1 for s in values if s > 0.999999)} of {len(values)}")
    floating_kept = [k for k in kept if torch.is_tensor(state[k]) and state[k].is_floating_point()
                     and not k.endswith(("featurizer.window", "featurizer.fb"))]
    if floating_kept:
        sys.exit(f"{len(floating_kept)} model weights have no Ultra counterpart, e.g. {floating_kept[:5]}")
    if similarity and all(s > 0.999999 for s, _ in similarity):
        sys.exit("every tensor equals v3: these are not Ultra's weights")

    buffer = io.BytesIO()
    torch.save(state, buffer)
    data = buffer.getvalue()
    with tarfile.open(out_path, "w") as out:
        for m in members:
            if m is weights:
                info = tarfile.TarInfo(m.name); info.size = len(data); info.mode = m.mode
                out.addfile(info, io.BytesIO(data))
            elif m.isfile():
                out.addfile(m, tar.extractfile(m))
            else:
                out.addfile(m)
print(f"wrote {out_path}")
