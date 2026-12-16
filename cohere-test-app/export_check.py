#!/usr/bin/env python3
"""
One-shot feasibility check: can we get CohereLabs/cohere-transcribe-2.0-nano
into an ONNX form we could later point sherpa-onnx's existing Cohere
Transcribe runtime at? This does NOT touch WhisperStudio itself -- it is an
isolated experiment living in its own folder/branch.

This script is deliberately verbose: every step prints a clear OK/FAIL line
so the GitHub Actions log is readable without digging through stack traces.
"""
import subprocess
import sys
import traceback

MODEL_ID = "CohereLabs/cohere-transcribe-2.0-nano"
OUT_DIR = "onnx-out"


def step(title):
    print(f"\n=== {title} ===", flush=True)


def ok(msg=""):
    print(f"OK {msg}", flush=True)


def fail(msg, exc=None):
    print(f"FAIL {msg}", flush=True)
    if exc is not None:
        traceback.print_exception(type(exc), exc, exc.__traceback__)


def main():
    step("1) Can transformers (main branch) even see this model's config?")
    try:
        from transformers import AutoConfig
        cfg = AutoConfig.from_pretrained(MODEL_ID)
        ok(f"config loaded, model_type={getattr(cfg, 'model_type', '?')}")
    except Exception as e:
        fail("could not load config with AutoConfig", e)
        print("\nSTOPPING: if the config itself is not recognized, nothing "
              "further will work without waiting for a transformers release "
              "that adds this architecture.")
        return 1

    step("2) Can we load the actual model weights?")
    try:
        from transformers import AutoModel
        model = AutoModel.from_pretrained(MODEL_ID)
        ok(f"model loaded, class={type(model).__name__}")
    except Exception as e:
        fail("could not load model weights with AutoModel", e)
        model = None

    step("3) Does optimum recognize a task mapping for this model type, "
         "and can it export to ONNX?")
    try:
        import shutil
        cli = shutil.which("optimum-cli")
        if cli:
            cmd = [cli, "export", "onnx",
                   "--model", MODEL_ID,
                   "--task", "automatic-speech-recognition-with-past",
                   OUT_DIR]
        else:
            cmd = [sys.executable, "-m", "optimum.exporters.onnx",
                   "--model", MODEL_ID,
                   "--task", "automatic-speech-recognition-with-past",
                   OUT_DIR]
        print("running:", " ".join(cmd), flush=True)
        result = subprocess.run(cmd, capture_output=True, text=True, timeout=3600)
        print(result.stdout[-6000:], flush=True)
        print(result.stderr[-6000:], flush=True)
        if result.returncode == 0:
            ok("optimum-cli export onnx exited 0")
        else:
            fail(f"optimum-cli export onnx exited {result.returncode}")
    except Exception as e:
        fail("exception while running optimum export", e)

    step("4) What actually landed on disk?")
    try:
        import os
        if os.path.isdir(OUT_DIR):
            total = 0
            for root, _, files in os.walk(OUT_DIR):
                for f in files:
                    p = os.path.join(root, f)
                    sz = os.path.getsize(p)
                    total += sz
                    print(f"  {p}  ({sz/1e6:.1f} MB)")
            ok(f"total exported size: {total/1e6:.1f} MB")
        else:
            fail(f"{OUT_DIR} does not exist -- export produced nothing")
    except Exception as e:
        fail("could not inspect output dir", e)

    return 0


if __name__ == "__main__":
    sys.exit(main())
