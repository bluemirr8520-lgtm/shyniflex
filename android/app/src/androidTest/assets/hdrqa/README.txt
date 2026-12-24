reference-grid.mkv is the original synthetic ShyniFlix test pattern from
android/app/src/androidTest/assets/hdrqa/reference-grid.mkv in v1.0.160-renewed.
The generator is experiments/mpv-hdr/generate-reference-grid.py in the same tag.
SHA-256 559b6b1535831677691082e14e1a7a898891b85b1d748d8de0a71edb636b92cf

The lossless HEVC Main 10 video contains ten seconds of static BT.2020/PQ
patches. The top row has 0.1, 10, 100 and 1000 cd/m² neutral patches.
LivePicturePlaybackTest compares the paused 100 cd/m² patch within a single
GPU surface on SHIELD. Its values measure relative signal levels. They do
not measure panel luminance.
