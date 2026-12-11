"""Halves an ONNX model's size: stores its float32 weights as float16, cast back to float32 at load.

    uv run --no-project --with onnx --with numpy python tools/fp16_weights.py IN.onnx OUT.onnx

Only the stored weights lose precision (float16 keeps ~3 significant digits); every operation
still runs in float32, and ONNX Runtime folds the casts away when it loads the model, so speed is
unchanged. Models older than opset 11 are upgraded to opset 13 first.

Used on assets/cards/cards.onnx (13.6 -> 6.9 MB: 702/706 cards on the 167 held-out RF100 photos,
0 wrong, as before) and assets/ppocr/rec_digits.onnx (7.6 -> 3.9 MB: 140/140 digits in
PaddleReaderTest, as before). 8-bit quantization was tried too: it made the digit model unsure of
most digits and the card model ~40% slower, so it isn't used.
"""
import os, sys
import numpy as np, onnx
from onnx import helper, numpy_helper, version_converter, TensorProto

src, dst = sys.argv[1], sys.argv[2]
m = onnx.load(src)
if max(o.version for o in m.opset_import if o.domain in ("", "ai.onnx")) < 11:
    m = version_converter.convert_version(m, 13)
m.ir_version = max(m.ir_version, 7)  # weights need not be listed as graph inputs
g = m.graph


def fp16(name, a):
    inits.append(numpy_helper.from_array(a.astype(np.float16), name + "_fp16"))
    return helper.make_node("Cast", [name + "_fp16"], [name], to=TensorProto.FLOAT)


inits, nodes, n = [], [], 0
for t in g.initializer:
    a = numpy_helper.to_array(t)
    if a.dtype == np.float32 and a.size >= 256: nodes.append(fp16(t.name, a)); n += 1
    else: inits.append(t)
for node in g.node:
    if node.op_type == "Constant" and node.attribute and node.attribute[0].name == "value":
        a = numpy_helper.to_array(node.attribute[0].t)
        if a.dtype == np.float32 and a.size >= 256: nodes.append(fp16(node.output[0], a)); n += 1; continue
    nodes.append(node)
del g.initializer[:]; g.initializer.extend(inits)
del g.node[:]; g.node.extend(nodes)
onnx.checker.check_model(m)
onnx.save(m, dst)
print(f"{n} weights to float16: {os.path.getsize(src) / 1e6:.1f} -> {os.path.getsize(dst) / 1e6:.1f} MB")
