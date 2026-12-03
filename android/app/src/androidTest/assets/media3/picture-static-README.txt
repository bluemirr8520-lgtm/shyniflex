Static picture regression fixture
=================================

picture-static-h264.mp4 is a generated, six-second SMPTE color-bar video.
Video: H.264, 160x90, 24 fps, 8-bit yuv420p, SDR, intra frames only.
Audio: the existing gesture-av.mp4 synthetic 660 Hz AAC sine wave, stream copied.
No downloaded media, recorded audio, account, or external server is used.

Only pausedExoColorUpdatesKeepRendererAndNeutralRestoresDirectOutput uses this
fixture. Other regressions keep the moving gesture-av.mp4 fixture to detect
frozen video. Static pixels make paused color restoration comparable after a
new decoder presents an adjacent frame during a seek. The original RGB
mean-difference threshold (<6) and brightness/contrast/chroma checks remain.

Generation with FFmpeg 7.0.1:
ffmpeg -f lavfi -i smptebars=size=160x90:rate=24 -i gesture-av.mp4 \
  -map 0:v:0 -map 1:a:0 -t 6 -c:v libx264 -preset veryfast -qp 18 \
  -pix_fmt yuv420p -g 1 -c:a copy -movflags +faststart picture-static-h264.mp4

Validation: all 144 decoded video frames have identical FFmpeg framemd5.
Decoded frame MD5: 03bc6d66f3656d315d0daa839fe9e4fb
File SHA-256: d1b145f1b50adb29e8653b079a70c2249e4ece32aba0100ad9d5194efc2bbb9d
