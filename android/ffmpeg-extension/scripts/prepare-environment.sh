#!/usr/bin/env bash
set -euo pipefail
TASK_BUILD_ROOT="${TASK_BUILD_ROOT:-/var/tmp/shyniflix-ffmpeg-1.10.1}"
mkdir -p "$TASK_BUILD_ROOT"
cd "$TASK_BUILD_ROOT"
if [[ ! -f android-ndk-r26b-linux.zip ]]; then
  curl --fail --location --retry 3 https://dl.google.com/android/repository/android-ndk-r26b-linux.zip -o android-ndk-r26b-linux.zip
fi
printf '%s  %s\n' fdf33d9f6c1b3f16e5459d53a82c7d2201edbcc4 android-ndk-r26b-linux.zip | sha1sum -c -
if [[ ! -d android-ndk-r26b ]]; then
  python3 - <<'PY'
import os, zipfile
with zipfile.ZipFile('android-ndk-r26b-linux.zip') as archive:
    archive.extractall('.')
    for entry in archive.infolist():
        mode = entry.external_attr >> 16
        if mode:
            os.chmod(entry.filename, mode)
PY
fi
python3 - <<'PY'
import os, pathlib, stat, zipfile
root = pathlib.Path('.').resolve()
with zipfile.ZipFile('android-ndk-r26b-linux.zip') as archive:
    for entry in archive.infolist():
        if stat.S_ISLNK(entry.external_attr >> 16):
            destination = root / entry.filename
            target = archive.read(entry).decode('utf-8')
            assert (destination.parent / target).resolve().is_relative_to(root)
            if destination.is_symlink():
                continue
            if destination.exists():
                destination.unlink()
            destination.symlink_to(target)
PY
if [[ ! -f ffmpeg-6.0.tar.xz ]]; then
  curl --fail --location --retry 3 https://ffmpeg.org/releases/ffmpeg-6.0.tar.xz -o ffmpeg-6.0.tar.xz
fi
if [[ ! -d ffmpeg-6.0 ]]; then tar -xf ffmpeg-6.0.tar.xz; fi
printf 'NATIVE_TOOLCHAIN_READY\n'
