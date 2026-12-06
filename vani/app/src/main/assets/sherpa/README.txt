Optional: bundle the Local live mode model inside the APK instead of importing it in Settings.
Put these 3 files here (names may keep the original downloaded names), then rebuild:

  silero_vad.onnx                    (630 KB)
  model.int8.onnx                    (126 MB)
  tokens.txt                         (5 KB)

From: https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models (silero_vad.onnx + sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8.tar.bz2)
Files imported in Settings > Local live mode take priority over these.
