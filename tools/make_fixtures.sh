#!/usr/bin/env bash
# Generate deterministic video fixtures for the host JVM tests (tools/host-test).
# Requires ffmpeg. Usage: tools/make_fixtures.sh [output-dir]
set -euo pipefail
OUT="${1:-tools/host-test/fixtures}"
mkdir -p "$OUT"

# 720p, 8 s, ~6 Mbps video + AAC -> about 6.1 MB (the "big download" shape)
ffmpeg -hide_banner -loglevel error -y \
  -f lavfi -i "testsrc2=size=1280x720:rate=30:duration=8" \
  -f lavfi -i "sine=frequency=330:duration=8" \
  -c:v libx264 -profile:v high -pix_fmt yuv420p -b:v 6000k -g 30 \
  -c:a aac -b:a 128k -movflags +faststart "$OUT/big.mp4"

# small clip well under any minimum-size threshold
ffmpeg -hide_banner -loglevel error -y \
  -f lavfi -i "testsrc2=size=320x240:rate=24:duration=3" \
  -f lavfi -i "sine=frequency=220:duration=3" \
  -c:v libx264 -pix_fmt yuv420p -b:v 400k \
  -c:a aac -b:a 64k "$OUT/small.mp4"

# rotated variant: same stream, display matrix rotated 90 degrees.
# ffmpeg 6.1 ignores `-metadata rotate` on stream copy (verified: identity
# matrix), so patch the first tkhd matrix directly - deterministic and
# byte-exact: 90deg CW stores a=0, b=1.0, c=-1.0, d=0 in 16.16 fixed point.
cp "$OUT/big.mp4" "$OUT/rotated.mp4"
python3 - "$OUT/rotated.mp4" <<'PY'
import struct, sys
path = sys.argv[1]
data = bytearray(open(path, "rb").read())
i = data.find(b"tkhd")
assert i > 0, "no tkhd found"
content = i + 4
ver = data[content]
off = content + (52 if ver == 1 else 40)
matrix_90cw = (0, 65536, 0, -65536, 0, 0, 0, 0, 1073741824)
data[off:off + 36] = struct.pack(">9i", *matrix_90cw)
open(path, "wb").write(data)
print("patched tkhd at", i, "version", ver, "matrix@+", off - content)
PY

ls -la "$OUT"
