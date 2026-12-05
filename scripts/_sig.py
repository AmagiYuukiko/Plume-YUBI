import inspect
import sherpa_onnx

print("from_transducer:", inspect.signature(sherpa_onnx.OfflineRecognizer.from_transducer))
print()
print("from_qwen3_asr:", inspect.signature(sherpa_onnx.OfflineRecognizer.from_qwen3_asr))
print()
print("doc_string:", sherpa_onnx.OfflineRecognizer.from_qwen3_asr.__doc__)
