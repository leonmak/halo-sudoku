# rec_digits.onnx

PaddleOCR **PP-OCRv5_mobile_rec** (Apache License 2.0, © PaddlePaddle Authors), from
https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_rec_onnx
(`inference.onnx`, sha256 da72dc72ca4dc220df0dfde68c1dedc31c58d3e76a25871122e5056227d50092).

Modified: the output layer is cut down to the CTC blank and the digits 1-9
(`tools/slim_ppocr.py`), so the model outputs [N, T, 10]. Everything else is unchanged.
