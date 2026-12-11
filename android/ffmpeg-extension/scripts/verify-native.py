#!/usr/bin/env python3
"""Validate the vendored Android ELF files without executing them on the host."""
import hashlib
import json
from pathlib import Path
import re
import struct

root = Path(__file__).resolve().parent.parent
expected = set("aac aac_latm ac3 eac3 dca truehd mlp flac opus vorbis alac mp3 mp3float mp2 mp2float amrnb amrwb pcm_alaw pcm_mulaw".split())
machines = {"arm64-v8a": 183, "armeabi-v7a": 40, "x86_64": 62}
jni_exports = [
    "FfmpegLibrary_ffmpegGetVersion", "FfmpegLibrary_ffmpegHasDecoder",
    "FfmpegLibrary_ffmpegGetInputBufferPaddingSize",
    "FfmpegAudioDecoder_ffmpegInitialize", "FfmpegAudioDecoder_ffmpegDecode",
    "FfmpegAudioDecoder_ffmpegGetChannelCount", "FfmpegAudioDecoder_ffmpegGetSampleRate",
    "FfmpegAudioDecoder_ffmpegReset", "FfmpegAudioDecoder_ffmpegRelease",
]
allowed_dependencies = {"libandroid.so", "liblog.so", "libm.so", "libdl.so", "libc.so"}
report = {
    "media3Version": "1.10.1",
    "media3Commit": "5fb306449733dd71595700c1227ad6087578c559",
    "ffmpegVersion": "6.0", "androidApi": 26, "ndk": "r26b",
    "verification": "ELF, compiled decoder symbols/configuration, JNI exports and dependencies; runtime PCM decoding is verified separately by Android instrumentation",
    "abis": {},
}

for abi, machine in machines.items():
    path = root / "src/main/jniLibs" / abi / "libffmpegJNI.so"
    data = path.read_bytes()
    assert data[:4] == b"\x7fELF" and data[5] == 1, (abi, "not little-endian ELF")
    is_64 = data[4] == 2
    header = struct.unpack_from("<16sHHIQQQIHHHHHH" if is_64 else "<16sHHIIIIIHHHHHH", data)
    assert header[1] == 3 and header[2] == machine, (abi, "wrong ELF type/machine")
    alignments = []
    for index in range(header[10]):
        offset = header[5] + index * header[9]
        ph = struct.unpack_from("<IIQQQQQQ" if is_64 else "<IIIIIIII", data, offset)
        if ph[0] == 1:
            alignment = ph[7]
            assert alignment >= 16384 and alignment & (alignment - 1) == 0, (abi, "LOAD alignment", alignment)
            alignments.append(alignment)
    assert alignments, (abi, "no LOAD segments")
    for symbol in jni_exports:
        assert ("Java_androidx_media3_decoder_ffmpeg_" + symbol).encode() + b"\0" in data, (abi, symbol)
    components = (root / "provenance" / f"components-{abi}.h").read_text()
    enabled = {name.lower() for name in re.findall(r"#define CONFIG_(\w+)_DECODER 1\b", components)}
    assert expected <= enabled, (abi, "missing decoder flags", sorted(expected - enabled))
    for codec in expected:
        assert ("ff_" + codec + "_decoder").encode() + b"\0" in data, (abi, "missing compiled decoder symbol", codec)
    config = (root / "provenance" / f"config-{abi}.h").read_text()
    for name in ("GPL", "VERSION3", "NONFREE"):
        assert f"#define CONFIG_{name} 0" in config, (abi, name)
    dynamic = (root / "provenance" / f"dynamic-{abi}.txt").read_text()
    needed = set(re.findall(r"Shared library: \[([^\]]+)\]", dynamic))
    assert needed <= allowed_dependencies, (abi, "unexpected dynamic dependencies", sorted(needed - allowed_dependencies))
    report["abis"][abi] = {
        "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest(),
        "loadAlignments": alignments, "jniExports": len(jni_exports),
        "compiledDecoders": sorted(enabled), "dependencies": sorted(needed),
        "license": "LGPL-2.1-or-later; GPL, version3 and nonfree disabled",
    }

source = root / "third_party/ffmpeg-6.0.tar.xz"
report["ffmpegSourceSha256"] = hashlib.sha256(source.read_bytes()).hexdigest()
output = root / "provenance/NATIVE-VERIFICATION.json"
output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
print(json.dumps({"result": "PASS", "abis": {abi: {"bytes": item["bytes"], "loadAlignment": 16384, "compiledDecoders": len(item["compiledDecoders"])} for abi, item in report["abis"].items()}}, ensure_ascii=False))
