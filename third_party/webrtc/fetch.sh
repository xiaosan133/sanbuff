#!/bin/sh
# 拉取预编译 libwebrtc（webrtc-sdk）并抽出 javac/d8 用的 classes.jar 与 arm64 .so。
# 用法：sh third_party/webrtc/fetch.sh [版本]，默认 125.6422.07
set -e
VER="${1:-125.6422.07}"
DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
ROOT=$(CDPATH= cd -- "$DIR/../.." && pwd)
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

URL="https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/$VER/android-$VER.aar"
echo "下载 $URL"
curl -sSL -o "$TMP/webrtc.aar" "$URL"
unzip -q "$TMP/webrtc.aar" classes.jar 'jni/arm64-v8a/*' -d "$TMP"

cp "$TMP/classes.jar" "$DIR/classes.jar"
mkdir -p "$ROOT/jniLibs/arm64-v8a"
cp "$TMP/jni/arm64-v8a/libjingle_peerconnection_so.so" "$ROOT/jniLibs/arm64-v8a/"
echo "完成：$DIR/classes.jar + jniLibs/arm64-v8a/libjingle_peerconnection_so.so"
