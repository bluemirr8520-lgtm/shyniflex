#!/usr/bin/env bash
# Use Android NDK 30.0.16248370 llvm-strip on the eight rebuilt shared libraries.
# The JNI bridge and libc++ runtime come directly from the original signed APK.
set -euo pipefail
strip=${1:?path to NDK llvm-strip}
source_dir=${2:?directory of eight unstripped libraries}
dest_dir=${3:?destination directory}
mkdir -p "$dest_dir"
for lib in avcodec avdevice avfilter avformat avutil mpv swresample swscale; do
  name="lib$lib.so"
  "$strip" --strip-unneeded -o "$dest_dir/$name" "$source_dir/$name"
done
