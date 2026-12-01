synthetic-hevc-pq-vui.mkv is a generated, three-second HEVC Main 10
color test pattern with BT.2020 primaries, PQ transfer and a BT.2020
non-constant luminance matrix in the bitstream. Its frames are for
checking playback and output signaling, not picture calibration.

reference-grid.mkv is an original ten-second, losslessly encoded BT.2020/PQ
HEVC Main 10 pattern with one default SRT. Its eight static rectangles include
neutral patches at 0.1, 10, 100 and 1000 cd/m² and four chromatic patches.
The HEVC bitstream signals limited range, BT.2020 non-constant luminance,
mastering luminance 0.005 to 1000 cd/m², MaxCLL 1000 and MaxFALL 250.
SHA-256: 559b6b1535831677691082e14e1a7a898891b85b1d748d8de0a71edb636b92cf

From the repository root, use Python 3 and FFmpeg with libx265:
python experiments/mpv-hdr/generate-reference-grid.py android/app/src/androidTest/assets/hdrqa/reference-grid.mkv

HdrReferenceGridTest compares the default selected SRT's two Android engine
paths on the same HDR10 display. It reads each patch from the video surface
and the composed screen, using the active ExoPlayer output on that run as its
reference. These samples measure Android output. Measuring panel luminance
requires a photometer.
Run it on the isolated io.mirr.shyniflex.renewed.hdrqa package with an awake
SHIELD TV and a 16:9 HDR10 screen. All media and captions come from test assets.
