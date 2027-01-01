#!/usr/bin/env bash
# 打包 device_proxy 插件 zip（供云端 OSS 下发）：plugin.json + main.lua + icon.png + ui/index.html
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/../.." && pwd)"
VER=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["version"])' "$DIR/plugin.json")
OUT="$ROOT/tmp/device_proxy-$VER.zip"
mkdir -p "$ROOT/tmp"
python3 - "$DIR" "$OUT" <<'PY'
import hashlib, os, sys, zipfile
d, out = sys.argv[1], sys.argv[2]
files = [
    (os.path.join(d, "plugin.json"), "plugin.json"),
    (os.path.join(d, "main.lua"), "main.lua"),
    (os.path.join(d, "icon.png"), "icon.png"),
    (os.path.join(d, "ui", "index.html"), "ui/index.html"),
]
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as z:
    for src, arc in files:
        data = open(src, "rb").read()
        zi = zipfile.ZipInfo(arc, date_time=(2026, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.external_attr = 0o644 << 16
        z.writestr(zi, data)
print("zip:", out)
print("size:", os.path.getsize(out))
print("sha256:", hashlib.sha256(open(out, "rb").read()).hexdigest())
PY
