#!/usr/bin/env python3
"""Parakeet Ultra's encoder as LiteRT runs it, behind a pipe, for tools/engine_harness
(STUDIO_ENCODER="python3 encoder_pipe.py <30 s encoder .tflite> [threads]"): the measuring stand-in
for the phone's NPU, which runs the same model compiled for its chip."""
import os, struct, sys, time
import numpy as np
from ai_edge_litert.interpreter import Interpreter
out = os.fdopen(os.dup(1), "wb"); os.dup2(2, 1)  # the library's own messages must not reach the pipe
run = Interpreter(sys.argv[1], num_threads=int(sys.argv[2]) if len(sys.argv) > 2 else 4).get_signature_runner()
count = spent = 0
while head := sys.stdin.buffer.read(4):
    n, = struct.unpack("<i", head)
    x = np.frombuffer(sys.stdin.buffer.read(128 * 3000 * 4), np.float32).reshape(1, 128, 3000)
    t = time.time(); y = run(features=x, mel_mask=(np.arange(3000) < n).astype(np.float32)[None])["enc"]; spent += time.time() - t; count += 1
    out.write(y.astype(np.float32).tobytes()); out.flush()
print(f"encoder: {count} windows, {1000 * spent / max(count, 1):.0f} ms each", file=sys.stderr)
