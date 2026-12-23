"""Makes app/src/main/cpp/voice_net.bin from the published FireRedVAD checkpoint.

huggingface.co/FireRedTeam/FireRedVAD, revision 7990aaccc6b7aec1e527743bd30201f2c4a03b8c,
VAD/model.pth.tar and VAD/cmvn.ark (Apache-2.0):
    python3 tools/voice_net.py model.pth.tar cmvn.ark app/src/main/cpp/voice_net.bin
The checkpoint is a pickle: only tensors are unpickled, nothing else in it can run.
"""
import argparse, collections, io, pickle, struct, sys, zipfile
import numpy as np

KINDS = {"FloatStorage": np.float32}


def checkpoint(path):
    z = zipfile.ZipFile(path)
    name = next(n for n in z.namelist() if n.endswith("data.pkl"))
    root = name[:-len("data.pkl")]

    def tensor(storage, offset, size, stride, *_):
        return np.lib.stride_tricks.as_strided(storage[offset:], size, [s * storage.itemsize for s in stride]).copy()

    class Safe(pickle.Unpickler):
        def find_class(self, module, name):
            allowed = {"_rebuild_tensor_v2": tensor, "OrderedDict": collections.OrderedDict, "Namespace": argparse.Namespace, **KINDS}
            if name not in allowed: raise pickle.UnpicklingError(f"{module}.{name} is not allowed")
            return allowed[name]

        def persistent_load(self, pid):
            return np.frombuffer(z.read(root + "data/" + pid[2]), pid[1])

    return Safe(io.BytesIO(z.read(name))).load()["model_state_dict"]


def cmvn(path):
    data = open(path, "rb").read()
    kind = np.float64 if data[2:3] == b"D" else np.float32
    rows, columns = struct.unpack("<i", data[6:10])[0], struct.unpack("<i", data[11:15])[0]
    stats = np.frombuffer(data[15:], kind, rows * columns).reshape(rows, columns)
    count = stats[0, -1]
    mean = stats[0, :-1] / count
    return mean, 1 / np.sqrt(np.maximum(stats[1, :-1] / count - mean * mean, 1e-20))


def main(model, stats, out):
    w = checkpoint(model)
    mean, scale = cmvn(stats)
    parts = [mean, scale]
    # Weights are stored input-major (the C++ loop runs over the outputs), filters order-major.
    dense = lambda n: parts.append(w[n].T)
    bias = lambda n: parts.append(w[n])
    order = lambda n: parts.append(w[n][:, 0, :].T)
    dense("dfsmn.fc1.0.weight"); bias("dfsmn.fc1.0.bias"); dense("dfsmn.fc2.0.weight"); bias("dfsmn.fc2.0.bias")
    order("dfsmn.fsmn1.lookback_filter.weight"); order("dfsmn.fsmn1.lookahead_filter.weight")
    for k in range(7):
        b = f"dfsmn.fsmns.{k}."
        dense(b + "fc1.0.weight"); bias(b + "fc1.0.bias"); dense(b + "fc2.weight")
        order(b + "fsmn.lookback_filter.weight"); order(b + "fsmn.lookahead_filter.weight")
    dense("dfsmn.dnns.0.weight"); bias("dfsmn.dnns.0.bias")
    parts.append(w["out.weight"][0]); parts.append(w["out.bias"][:1])
    with open(out, "wb") as f:
        f.write(b"VNET" + struct.pack("<i", 1))
        for p in parts: f.write(np.ascontiguousarray(p, dtype="<f4").tobytes())


if __name__ == "__main__":
    main(*sys.argv[1:4])
