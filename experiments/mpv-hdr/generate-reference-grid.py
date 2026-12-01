"""Generate the synthetic HDR10/SRT comparison asset. Requires FFmpeg with libx265."""
import argparse
from array import array
from pathlib import Path
import re
import subprocess
import sys
import tempfile


WIDTH = 640
HEIGHT = 360
RGB_NITS = [
    (0.1, 0.1, 0.1), (10, 10, 10), (100, 100, 100), (1000, 1000, 1000),
    (150, 40, 20), (20, 150, 40), (20, 40, 150), (150, 100, 65),
]


def pq(nits):
    power = (nits / 10000) ** (2610 / 16384)
    return ((3424 / 4096 + 2413 / 128 * power) / (1 + 2392 / 128 * power)) ** (2523 / 32)


def limited_yuv(rgb):
    red, green, blue = map(pq, rgb)
    luma = 0.2627 * red + 0.6780 * green + 0.0593 * blue
    cb = (blue - luma) / (2 * (1 - 0.0593))
    cr = (red - luma) / (2 * (1 - 0.2627))
    return round(64 + 876 * luma), round(512 + 896 * cb), round(512 + 896 * cr)


def make_frame():
    patches = list(map(limited_yuv, RGB_NITS))
    frame = array("H")
    for plane, divisor in ((0, 1), (1, 2), (2, 2)):
        for row in range(2):
            scanline = array("H")
            for column in range(4):
                scanline.extend([patches[row * 4 + column][plane]] * (WIDTH // divisor // 4))
            frame.extend(scanline * (HEIGHT // divisor // 2))
    if sys.byteorder != "little":
        frame.byteswap()
    return frame.tobytes()


def generate(ffmpeg, output):
    with tempfile.TemporaryDirectory() as scratch:
        raw = Path(scratch, "grid.yuv")
        sub = Path(scratch, "grid.srt")
        raw.write_bytes(make_frame())
        sub.write_text("1\n00:00:00,050 --> 00:00:09,900\nHDR grid\n", encoding="utf-8")
        encoder = (
            "pools=1:frame-threads=1:log-level=error:lossless=1:repeat-headers=1:"
            "hdr10=1:keyint=12:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:"
            "range=limited:master-display=G(8500,39850)B(6550,2300)R(35400,14600)"
            "WP(15635,16450)L(10000000,50):max-cll=1000,250"
        )
        subprocess.run([
            ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-stream_loop", "-1",
            "-f", "rawvideo", "-pix_fmt", "yuv420p10le", "-s", f"{WIDTH}x{HEIGHT}",
            "-r", "12", "-i", str(raw), "-i", str(sub), "-map", "0:v:0", "-map", "1:s:0",
            "-c:s", "srt", "-disposition:s:0", "default", "-frames:v", "120",
            "-c:v", "libx265", "-threads", "1", "-preset", "ultrafast",
            "-color_range", "tv", "-colorspace", "bt2020nc", "-color_trc", "smpte2084",
            "-color_primaries", "bt2020", "-x265-params", encoder,
            "-bsf:v", "hevc_metadata=colour_primaries=9:transfer_characteristics=16:matrix_coefficients=9",
            str(output),
        ], check=True)
    trace = subprocess.run([
        ffmpeg, "-hide_banner", "-i", str(output), "-frames:v", "1", "-c:v", "copy",
        "-bsf:v", "trace_headers", "-f", "null", "-",
    ], check=True, capture_output=True, text=True).stderr
    for field, value in [("colour_primaries", 9), ("transfer_characteristics", 16),
                         ("matrix_coefficients", 9)]:
        values = re.findall(rf"\b{field}\s+[01]+ = (\d+)", trace)
        if not values or any(int(number) != value for number in values):
            raise RuntimeError(f"Unexpected HEVC SPS {field}: {values}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--ffmpeg", default="ffmpeg")
    args = parser.parse_args()
    generate(args.ffmpeg, args.output)
