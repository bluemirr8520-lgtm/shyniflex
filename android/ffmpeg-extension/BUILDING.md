# Media3 FFmpeg audio extension

This module contains the AndroidX Media3 1.10.1 FFmpeg decoder sources, pinned to commit
`5fb306449733dd71595700c1227ad6087578c559` in
<https://github.com/androidx/media>. The original upstream instructions are in
`README.md`. The production player uses the audio renderer; the upstream
experimental video renderer is not enabled.

The Java sources are unchanged. The JNI wrapper includes a narrow fix for
stereo/mono TrueHD initialization in FFmpeg 6.0: pass the container's sample
rate and channel-count hint to the codec context and preserve them when the
existing TrueHD reset path recreates that context. FFmpeg's TrueHD decoder
uses that hint to select its stereo/mono substream. This addresses the same
regression reported at <https://github.com/androidx/media/issues/1843>.
The original JNI source is retained in `provenance/upstream-ffmpeg_jni.cc`.
`provenance/MEDIA3-SOURCE-MANIFEST.json` records upstream hashes;
`provenance/JNI-LOCAL-PATCH.json` records the modified wrapper's hash.

The JNI libraries in `src/main/jniLibs` are built from the official FFmpeg 6.0
source archive at <https://ffmpeg.org/releases/ffmpeg-6.0.tar.xz>, retained in
`third_party/ffmpeg-6.0.tar.xz`. FFmpeg source is not patched. Android API 26 and
the official Linux Android NDK r26b are used. Google's repository metadata
identifies the NDK archive SHA-1 as
`fdf33d9f6c1b3f16e5459d53a82c7d2201edbcc4`.

Enabled decoders:

```
aac aac_latm ac3 eac3 dca truehd mlp flac opus vorbis alac
mp3 mp3float mp2 mp2float amrnb amrwb pcm_alaw pcm_mulaw
```

These cover AAC, AC-3, E-AC-3, DTS, TrueHD, MLP, FLAC, Opus, Vorbis, ALAC,
MPEG audio, AMR and G.711 input. FFmpeg decodes compressed audio to PCM; this
does not advertise Dolby Atmos/DTS:X metadata rendering or encoded passthrough.

## Rebuild

On Linux, or WSL Ubuntu from the Windows project directory:

```sh
bash ffmpeg-extension/scripts/rebuild.sh
```

From Windows PowerShell, with this project's directory as the working directory:

```powershell
wsl -d Ubuntu-24.04 -- bash ./ffmpeg-extension/scripts/rebuild.sh
```

Override `TASK_BUILD_ROOT`, `NDK_ROOT`, `FFMPEG_SOURCE`, or `JOBS` if necessary.
The task-specific Linux cache defaults to `/var/tmp/shyniflix-ffmpeg-1.10.1`.
The scripts build each ABI separately, statically link the FFmpeg libraries
into `libffmpegJNI.so`, and copy that self-contained shared library into the
module. C++ runtime code is statically linked. The link uses both
`-z max-page-size=16384` and `-z common-page-size=16384`.

`provenance/` contains the generated FFmpeg configuration, ELF program headers,
dynamic dependencies and SHA-256 hashes for all three ABIs. Verify every LOAD
segment alignment is `0x4000`, and verify APK placement independently with
Android SDK `zipalign -c -P 16 -v 4 <apk>`. APK ZIP alignment is supplied by the
app's Android Gradle Plugin and uncompressed native-library packaging.

## Licenses and source

The AndroidX decoder source is Apache-2.0 (`LICENSE.androidx`). FFmpeg is built
with GPL, version-3 and nonfree components disabled; the generated build reports
LGPL-2.1-or-later. See `LICENSE.ffmpeg`. All corresponding FFmpeg source is
retained in `third_party`, and the JNI source and build scripts are included so
the shared library can be rebuilt and replaced. The NDK is a build tool and is
not shipped inside the app or repository.

Availability and the advertised decoder list must be checked at runtime using
`FfmpegLibrary.isAvailable()` and `FfmpegLibrary.supportsFormat(...)`; native
compilation alone is not evidence of successful audible playback. Android
instrumentation must force `FfmpegAudioRenderer` and confirm decoded/rendered
PCM buffers for the codec fixtures.
