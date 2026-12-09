"""Cuts PP-OCRv5_mobile_rec's output layer down to the CTC blank and the digits 1-9.

    python slim.py inference.onnx inference.yml rec_digits.onnx

The model's last layer scores all 18,385 classes (54% of its weights). A softmax over a
subset of classes equals the full softmax renormalised over that subset, so reading
digits gives the same answer with a model half the size. Output: [N, T, 10], class 0 =
blank, class k = digit k.
"""
import sys
import numpy as np, onnx, yaml
from onnx import numpy_helper
src, cfg, out = sys.argv[1:4]
chars = yaml.safe_load(open(cfg))["PostProcess"]["character_dict"]
keep = [0] + [chars.index(str(d)) + 1 for d in range(1, 10)]
m = onnx.load(src)
for n in m.graph.node:
    if n.op_type == "Constant" and n.output[0] in ("linear_8.w_0", "linear_8.b_0"):
        a = next(x for x in n.attribute if x.name == "value")
        arr = numpy_helper.to_array(a.t)
        arr = arr[:, keep] if arr.ndim == 2 else arr[keep]
        a.t.CopyFrom(numpy_helper.from_array(np.ascontiguousarray(arr), n.output[0]))
for o in m.graph.output:  # last dimension is now 10
    d = o.type.tensor_type.shape.dim
    if len(d) == 3: d[2].ClearField("dim_param"); d[2].dim_value = 10
onnx.checker.check_model(m)
onnx.save(m, out)
print("kept classes", keep)
