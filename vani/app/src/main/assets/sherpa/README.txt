Optional: bundle the Local live mode model inside the APK instead of importing it in Settings.
Put these 4 files here (names may keep the original downloaded names), then rebuild:

  encoder-epoch-99-avg-1.int8.onnx   (42.8 MB)
  decoder-epoch-99-avg-1.int8.onnx   (539 KB)
  joiner-epoch-99-avg-1.int8.onnx    (260 KB)
  tokens.txt                         (5 KB)

From: https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17/tree/main
Files imported in Settings > Local live mode take priority over these.
