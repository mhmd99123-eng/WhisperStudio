"""Silero VAD (the installed silero-vad package) to the ggml file whisper.cpp loads, using
whisper.cpp's own converter unchanged.

    python convert_silero.py <whisper.cpp>/models/convert-silero-vad-to-ggml.py out.bin

The converter reads the package version as major.minor.patch; a two-part version such as
"6.3" is written as 6.3.0. Needs torch and silero-vad."""
import importlib.util
import os
import sys

import silero_vad

script, output = sys.argv[1], os.path.abspath(sys.argv[2])
version = silero_vad.__version__
if version.count(".") == 1:
    silero_vad.__version__ = version + ".0"
spec = importlib.util.spec_from_file_location("convert_silero", script)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
base, ext = os.path.splitext(output)
module.convert_silero_vad(output, print_tensors=False)
written = f"{base}-v{silero_vad.__version__}-ggml{ext}"
os.replace(written, output)
print(f"silero-vad {version} -> {output}")
