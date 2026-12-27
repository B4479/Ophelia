"""Run the bundled BGE on fixed Kotlin tokenizer input using ONNX Runtime CPU."""
import hashlib
import json
from pathlib import Path
import sys

def main(ids_path, output_path):
    import numpy as np
    import onnxruntime as ort

    model = Path(__file__).resolve().parents[1] / "app/src/main/assets/bge-small-zh-v1.5.onnx"
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    session = ort.InferenceSession(str(model), sess_options=options, providers=["CPUExecutionProvider"])
    ids = Path(ids_path).read_bytes()
    digest = hashlib.sha256(model.read_bytes()).hexdigest().encode()
    with Path(output_path).open("wb") as out:
        out.write(hashlib.sha256(digest + ids).hexdigest().encode())
        for sequence in json.loads(ids):
            tokens = np.array([sequence], dtype=np.int64)
            inputs = {"input_ids": tokens, "attention_mask": np.ones_like(tokens),
                      "token_type_ids": np.zeros_like(tokens)}
            raw = session.run(None, {x.name: inputs[x.name] for x in session.get_inputs()})[0]
            vector = raw.reshape(-1, raw.shape[-1])[0]
            vector = vector / np.float32(np.linalg.norm(vector.astype(np.float64)))
            out.write(vector.astype("<f4").tobytes())

if __name__ == "__main__":
    main(*sys.argv[1:])
