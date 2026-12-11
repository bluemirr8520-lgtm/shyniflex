#!/usr/bin/env bash
# Rebuild only the JNI wrapper when the recorded FFmpeg/NDK build is unchanged.
set -euo pipefail
MODULE_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TASK_BUILD_ROOT="${TASK_BUILD_ROOT:-/var/tmp/shyniflix-ffmpeg-1.10.1}"
TOOLCHAIN="$TASK_BUILD_ROOT/android-ndk-r26b/toolchains/llvm/prebuilt/linux-x86_64/bin"
for abi in arm64-v8a armeabi-v7a x86_64; do
  case "$abi" in
    arm64-v8a) triple=aarch64-linux-android;;
    armeabi-v7a) triple=armv7a-linux-androideabi;;
    x86_64) triple=x86_64-linux-android;;
  esac
  prefix="$TASK_BUILD_ROOT/install/$abi"
  [[ -f "$prefix/lib/libavcodec.a" ]] || { echo "Run rebuild.sh first"; exit 1; }
  "$TOOLCHAIN/${triple}26-clang++" -shared -std=c++11 -fPIC -O2 -static-libstdc++ \
    -I"$prefix/include" "$MODULE_ROOT/src/main/jni/ffmpeg_jni.cc" \
    "$prefix/lib/libswresample.a" "$prefix/lib/libavcodec.a" "$prefix/lib/libavutil.a" \
    -llog -landroid -lm -Wl,--no-undefined -Wl,-Bsymbolic -Wl,--build-id=sha1 \
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
    -o "$MODULE_ROOT/src/main/jniLibs/$abi/libffmpegJNI.so"
  "$TOOLCHAIN/llvm-strip" --strip-unneeded "$MODULE_ROOT/src/main/jniLibs/$abi/libffmpegJNI.so"
  "$TOOLCHAIN/llvm-readelf" -lW "$MODULE_ROOT/src/main/jniLibs/$abi/libffmpegJNI.so" > "$MODULE_ROOT/provenance/elf-$abi.txt"
  "$TOOLCHAIN/llvm-readelf" -dW "$MODULE_ROOT/src/main/jniLibs/$abi/libffmpegJNI.so" > "$MODULE_ROOT/provenance/dynamic-$abi.txt"
  echo "JNI_RELINKED $abi"
done
{
  (cd "$MODULE_ROOT" && sha256sum third_party/ffmpeg-6.0.tar.xz)
  (cd "$TASK_BUILD_ROOT" && sha256sum android-ndk-r26b-linux.zip)
  (cd "$MODULE_ROOT" && sha256sum src/main/jniLibs/*/libffmpegJNI.so)
} > "$MODULE_ROOT/provenance/SHA256SUMS"
python3 "$MODULE_ROOT/scripts/verify-native.py"
