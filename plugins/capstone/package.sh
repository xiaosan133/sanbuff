#!/usr/bin/env bash
# 打包 capstone 插件 zip（plugin.json + 插件 .so + libcapstone.so）
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/../.." && pwd)"
LIB="${CAPSTONE_LIB:-$ROOT/tmp/libcapstone.so}"
make -C "$DIR" >/dev/null
[ -f "$LIB" ] || { echo "missing $LIB (set CAPSTONE_LIB)" >&2; exit 1; }
VER=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["version"])' "$DIR/plugin.json")
OUT="$ROOT/tmp/capstone-$VER.zip"
mkdir -p "$ROOT/tmp"
python3 - "$DIR" "$LIB" "$OUT" <<'PY'
import hashlib, os, sys, zipfile
d, lib, out = sys.argv[1], sys.argv[2], sys.argv[3]
files = [
    (os.path.join(d, "plugin.json"), "plugin.json"),
    (os.path.join(d, "libcapstone_plugin.so"), "libcapstone_plugin.so"),
    (lib, "libcapstone.so"),
]
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as z:
    for src, arc in files:
        data = open(src, "rb").read()
        zi = zipfile.ZipInfo(arc, date_time=(2026, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.external_attr = (0o755 if arc.endswith(".so") else 0o644) << 16
        z.writestr(zi, data)
print("zip:", out)
print("size:", os.path.getsize(out))
print("sha256:", hashlib.sha256(open(out, "rb").read()).hexdigest())
PY
