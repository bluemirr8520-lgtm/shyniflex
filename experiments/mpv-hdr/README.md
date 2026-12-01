# Experimental MPV HDR native build

This is a native-library prototype only. It is not an APK, is not signed, and
must not be used as a production release. The normal release workflows and
signing configuration are untouched.

The build restores the verified 1.0.123 corresponding-source bundle, applies
Plezy's public Android EGL PQ patch, and builds only arm64 with the pinned NDK
r30 toolchain. Fontconfig 2.18.3 requires Meson 1.11 or later, so Meson 1.11.0
is pinned and its published wheel hash is verified. The patch source is:
https://github.com/edde746/mpv-build/blob/43324582df6c1413c8ea2094563f5e3517317eef/patches/mpv/pool/0134-egl-android-bt2020-pq-surface.patch

The patch alone does not enable HDR. A future isolated test application must
check the content transfer, HDR display and EGL PQ/10-bit or float support,
then configure the matching EGL output and BT.2020 PQ target before the window
surface is created. Unsupported configurations must use the existing SDR path.
The resulting renderer, color space, subtitles and playback require device tests.

The source bundle supplies the exact native dependency sources and licenses.
If the patched library is ever redistributed, the modified source and all
corresponding license notices must accompany it.

The bundle's restoration script rejects all wrapper symlinks, including the
pinned upstream `app/src/main/jniLibs -> libs/` link. This experiment includes
the same script with that one exact in-tree link allowed; all other wrapper
symlinks remain rejected. This does not modify the existing release bundle.
