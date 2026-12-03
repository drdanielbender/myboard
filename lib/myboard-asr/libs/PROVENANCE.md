# `sherpa-onnx` Android AAR Provenance

- **Upstream project**: [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) (Apache-2.0)
- **Release**: `v2.0.3`
- **Source archive**: `https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar`
  - Original multi-ABI SHA-256: `4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50`
- **Vendored artifacts** (unpacked directly from `sherpa-onnx-2.0.3.aar` for AGP 9 library packaging):
  - `libs/sherpa-onnx-2.0.3-classes.jar` (Kotlin/Java bindings)
  - `src/main/jniLibs/arm64-v8a/{libonnxruntime,libsherpa-onnx-c-api,libsherpa-onnx-cxx-api,libsherpa-onnx-jni}.so`
  - Verified `com.microsoft.MatMulNBits` symbol present in `libonnxruntime.so` for `parakeet-ultra-int4`.
