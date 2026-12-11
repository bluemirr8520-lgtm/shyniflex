#!/usr/bin/env bash
# Builds the official Media3 1.10.1 audio JNI source against LGPL FFmpeg 6.0.
set -euo pipefail
MODULE_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TASK_BUILD_ROOT="${TASK_BUILD_ROOT:-/var/tmp/shyniflix-ffmpeg-1.10.1}"
NDK_ROOT="${NDK_ROOT:-$TASK_BUILD_ROOT/android-ndk-r26b}"
FFMPEG_SOURCE="${FFMPEG_SOURCE:-$TASK_BUILD_ROOT/ffmpeg-6.0}"
TOOLCHAIN="$NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin"
JOBS="${JOBS:-4}"
API=26
DECODERS=(aac aac_latm ac3 eac3 dca truehd mlp flac opus vorbis alac mp3 mp3float mp2 mp2float amrnb amrwb pcm_alaw pcm_mulaw)
OPTIONS=(--target-os=android --enable-cross-compile --enable-static --disable-shared
  --enable-pic --disable-gpl --disable-nonfree --disable-version3 --disable-doc
  --disable-programs --disable-everything --disable-avdevice --disable-avformat
  --disable-swscale --disable-postproc --disable-avfilter --disable-symver
  --enable-swresample --disable-v4l2-m2m --disable-vulkan --disable-zlib
  --disable-bzlib --disable-iconv --disable-lzma)
for decoder in "${DECODERS[@]}"; do OPTIONS+=("--enable-decoder=$decoder"); done
mkdir -p "$MODULE_ROOT/src/main/jniLibs" "$MODULE_ROOT/provenance"
for abi in arm64-v8a armeabi-v7a x86_64; do
  case "$abi" in
    arm64-v8a) arch=aarch64; cpu=armv8-a; triple=aarch64-linux-android; extra=();;
    armeabi-v7a) arch=arm; cpu=armv7-a; triple=armv7a-linux-androideabi; extra=(--extra-cflags=-march=armv7-a\ -mfloat-abi=softfp);;
    x86_64) arch=x86_64; cpu=x86-64; triple=x86_64-linux-android; extra=(--disable-asm);;
  esac
  build="$TASK_BUILD_ROOT/build/$abi"
  prefix="$TASK_BUILD_ROOT/install/$abi"
  mkdir -p "$build" "$prefix" "$MODULE_ROOT/src/main/jniLibs/$abi"
  cd "$build"
  echo "=== CONFIGURE $abi ==="
  "$FFMPEG_SOURCE/configure" --prefix="$prefix" --arch="$arch" --cpu="$cpu" \
    --cc="$TOOLCHAIN/${triple}${API}-clang" --cxx="$TOOLCHAIN/${triple}${API}-clang++" \
    --nm="$TOOLCHAIN/llvm-nm" --ar="$TOOLCHAIN/llvm-ar" \
    --ranlib="$TOOLCHAIN/llvm-ranlib" --strip="$TOOLCHAIN/llvm-strip" \
    "${extra[@]}" "${OPTIONS[@]}"
  make -j"$JOBS"
  make install
  cp config.h "$MODULE_ROOT/provenance/config-$abi.h"
  cp config_components.h "$MODULE_ROOT/provenance/components-$abi.h"
  cp ffbuild/config.mak "$MODULE_ROOT/provenance/config-$abi.mak"
  echo "=== LINK JNI $abi ==="
  "$TOOLCHAIN/${triple}${API}-clang++" -shared -std=c++11 -fPIC -O2 -static-libstdc++ \
    -I"$prefix/include" "$MODULE_ROOT/src/main/jni/ffmpeg_jni.cc" \
    "$prefix/lib/libswresample.a" "$prefix/lib/libavcodec.a" "$prefix/lib/libavutil.a" \
    -llog -landroid -lm -Wl,--no-undefined -Wl,-Bsymbolic -Wl,--build-id=sha1 \
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
    -o "$MODULE_ROOT/src/main/jniLibs/$abi/libffmpegJNI.so"
  "$TOOLCHAIN/llvm-strip" --strip-unneeded "$MODULE_ROOT/src/main/jniLibs/$abi/libffmpegJNI.so"
  "$TOOLCHAIN/llvm-readelf" -lW "$MODULE_ROOT/src/main/jniLibs/$abi/libffmpegJNI.so" \
    > "$MODULE_ROOT/provenance/elf-$abi.txt"
  "$TOOLCHAIN/llvm-readelf" -dW "$MODULE_ROOT/src/main/jniLibs/$abi/libffmpegJNI.so" \
    > "$MODULE_ROOT/provenance/dynamic-$abi.txt"
  echo "=== COMPLETE $abi ==="
done
cp "$FFMPEG_SOURCE/COPYING.LGPLv2.1" "$MODULE_ROOT/LICENSE.ffmpeg"
mkdir -p "$MODULE_ROOT/src/main/resources/META-INF"
cp "$MODULE_ROOT/LICENSE.ffmpeg" "$MODULE_ROOT/src/main/resources/META-INF/FFmpeg-LGPL-2.1.txt"
cp "$MODULE_ROOT/LICENSE.androidx" "$MODULE_ROOT/src/main/resources/META-INF/AndroidX-FFmpeg-Apache-2.0.txt"
mkdir -p "$MODULE_ROOT/third_party"
cp "$TASK_BUILD_ROOT/ffmpeg-6.0.tar.xz" "$MODULE_ROOT/third_party/ffmpeg-6.0.tar.xz"
{
  (cd "$MODULE_ROOT" && sha256sum third_party/ffmpeg-6.0.tar.xz)
  (cd "$TASK_BUILD_ROOT" && sha256sum android-ndk-r26b-linux.zip)
  (cd "$MODULE_ROOT" && sha256sum src/main/jniLibs/*/libffmpegJNI.so)
} > "$MODULE_ROOT/provenance/SHA256SUMS"
