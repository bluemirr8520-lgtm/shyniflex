Original synthetic Exo picture performance fixture

picture-perf-1080-h264.mp4
SHA256: 980c9b5f950256d466d6cc269f817fa31ad90d87a0377921136c43614b710a53
Bytes: 5,421,431
Duration: 12 seconds; 1920x1080; 24 fps; H.264; yuv420p; BT.709 SDR.
No audio, third-party media, account data or network source.

Generated 2026-12-03 with locally installed FFmpeg 7.0.1:
ffmpeg -hide_banner -loglevel error -n -f lavfi
  -i testsrc2=duration=12:size=1920x1080:rate=24 -an
  -c:v libx264 -preset veryfast -crf 26 -pix_fmt yuv420p -threads 2
  -color_primaries bt709 -color_trc bt709 -colorspace bt709 -g 24
  -movflags +faststart picture-perf-1080-h264.mp4

ffprobe verified codec, dimensions, frame rate, pixel format and BT.709 tags.
The companion 4K case reuses synthetic-4k-hevc-main10.mp4 (4K-README.txt):
10-bit SDR, BT.709 matrix, without PQ/HLG transfer or HDR mastering metadata.
ExoPicturePerformanceTest also verifies decoded dimensions and that requested
color/spatial effects were not bypassed. A 10-bit pixel format alone is not HDR.

The runner measures six cases at 1x, nine seconds each, splitting initial 0-3s
from steady 3-9s. Instrumentation arguments:
  benchmarkLabel=baseline (or candidate)
  pictureCase=all (default), 1080-neutral, 1080-color, 1080-spatial,
              4k-neutral, 4k-color, 4k-spatial
Reports: target application's cache/exo-picture-performance/<label>-<case>.json
and <label>-summary.json. All identities and playback sources are synthetic.
Functional failures are asserted after case reports; performance counters have
no arbitrary pass threshold. Compare same case/device across baseline/current.

Frame intervals use Exo VideoFrameMetadataListener release timestamps, not
SurfaceFlinger presentation timestamps. Two small PixelCopy samples separately
confirm visible changing output. No repeated GPU readbacks during every frame.
BUFFERING timing uses Player state events. Counter values preserve signed video
processing offsets; unavailable counters are null. Overall maximum consecutive
drops are reported separately from additive counter differences.

Only an isolated io.mirr.shyniflex.renewed.spoilerqa target is accepted. Settings and
last-server selection are restored; synthetic sessions are removed. This asset
is included only in the test APK and does not enlarge release APKs.
