#!/usr/bin/env bash
set -euo pipefail

# Build Sherpa v2.0.1 for arm64 with the SEDA LODR fields wired through JNI.
# ONNX Runtime is statically linked so it does not collide with Duix's runtime.
SHERPA_DIR="${RUNNER_TEMP:-/tmp}/sherpa-onnx-lodr"
ANDROID_NDK="${ANDROID_HOME}/ndk/27.0.12077973"

test -d "$ANDROID_NDK"
rm -rf "$SHERPA_DIR"
git clone --depth 1 --branch v2.0.1 --recurse-submodules https://github.com/k2-fsa/sherpa-onnx.git "$SHERPA_DIR"

python3 - "$SHERPA_DIR" <<'PY'
from pathlib import Path
import sys

root = Path(sys.argv[1])

kotlin_file = root / "android/SherpaOnnxAar/sherpa_onnx/src/main/java/com/k2fsa/sherpa/onnx/OnlineRecognizer.kt"
kotlin = kotlin_file.read_text()
old_kotlin = """data class OnlineLMConfig(
    var model: String = "",
    var scale: Float = 0.5f,
)"""
new_kotlin = """data class OnlineLMConfig(
    var model: String = "",
    var scale: Float = 0.5f,
    var lodrFst: String = "",
    var lodrScale: Float = 0.01f,
)"""
if kotlin.count(old_kotlin) != 1:
    raise SystemExit("Unexpected OnlineLMConfig source in Sherpa v2.0.1")
kotlin_file.write_text(kotlin.replace(old_kotlin, new_kotlin))

jni_file = root / "sherpa-onnx/jni/online-recognizer.cc"
jni = jni_file.read_text()
old_jni = """  SHERPA_ONNX_JNI_READ_FLOAT(ans.lm_config.scale, scale, lm_model_config_cls,
                             lm_model_config);"""
new_jni = old_jni + """
  SHERPA_ONNX_JNI_READ_STRING(ans.lm_config.lodr_fst, lodrFst,
                              lm_model_config_cls, lm_model_config);
  SHERPA_ONNX_JNI_READ_FLOAT(ans.lm_config.lodr_scale, lodrScale,
                             lm_model_config_cls, lm_model_config);"""
if jni.count(old_jni) != 1:
    raise SystemExit("Unexpected JNI LM config source in Sherpa v2.0.1")
jni_file.write_text(jni.replace(old_jni, new_jni))
PY

cd "$SHERPA_DIR"
export ANDROID_NDK
BUILD_SHARED_LIBS=OFF \
SHERPA_ONNX_ENABLE_TTS=ON \
SHERPA_ONNX_ENABLE_JNI=ON \
SHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF \
SHERPA_ONNX_ENABLE_C_API=OFF \
SHERPA_ONNX_ENABLE_BINARY=OFF \
SHERPA_ONNX_ENABLE_PORTAUDIO=OFF \
./build-android-arm64-v8a.sh

JNI_SO="$SHERPA_DIR/build-android-arm64-v8a-static/install/lib/libsherpa-onnx-jni.so"
test -s "$JNI_SO"

AAR_DIR="$SHERPA_DIR/android/SherpaOnnxAar"
JNI_DEST="$AAR_DIR/sherpa_onnx/src/main/jniLibs/arm64-v8a"
mkdir -p "$JNI_DEST"
cp "$JNI_SO" "$JNI_DEST/"
chmod +x "$AAR_DIR/gradlew"
(
  cd "$AAR_DIR"
  ./gradlew --no-daemon :sherpa_onnx:assembleRelease
)

AAR="$AAR_DIR/sherpa_onnx/build/outputs/aar/sherpa_onnx-release.aar"
test -s "$AAR"
unzip -l "$AAR" | grep -q 'jni/arm64-v8a/libsherpa-onnx-jni.so'
unzip -l "$AAR" | grep -q 'classes.jar'
if unzip -l "$AAR" | grep -q 'libonnxruntime.so'; then
  echo "ERROR: static AAR unexpectedly contains a separate libonnxruntime.so"
  exit 1
fi

mkdir -p "$GITHUB_WORKSPACE/app/libs"
cp "$AAR" "$GITHUB_WORKSPACE/app/libs/sherpa-onnx-static-link-onnxruntime-2.0.1.aar"
echo "Sherpa AAR generated: arm64 JNI, TTS enabled, ONNX Runtime statically linked."
