#!/bin/sh
# 从 codeload（github.com 网页版不可达，codeload 可达）抓全部第三方源码
set -e
cd "$(dirname "$0")"
TP=src/third_party
mkdir -p "$TP/dl" "$TP/stb" "$TP/miniz"

fetch_tar() { # url outdir_name strip
  u="$1"; name="$2"
  f="$TP/dl/$name.tgz"
  [ -s "$f" ] || { echo ">> $name"; curl -fsSL --max-time 1800 --retry 3 -o "$f" "$u"; }
  [ -d "$TP/$name" ] || { mkdir -p "$TP/$name"; tar -xzf "$f" -C "$TP/$name" --strip-components=1; echo "   ok $(du -sh "$TP/$name" | cut -f1)"; }
}

fetch_tar https://codeload.github.com/sp00nznet/pcrecomp/tar.gz/35548b8d0fd8aa853da67edcf7cd6134f6b9cdc7 pcrecomp
fetch_tar https://codeload.github.com/libsdl-org/SDL/tar.gz/refs/tags/release-3.2.12 SDL3-3.2.12
fetch_tar https://codeload.github.com/KhronosGroup/glslang/tar.gz/refs/tags/14.3.0 glslang-14.3.0
fetch_tar https://codeload.github.com/KhronosGroup/SPIRV-Cross/tar.gz/refs/tags/vulkan-sdk-1.4.304.0 SPIRV-Cross-vulkan-sdk-1.4.304.0
fetch_tar https://codeload.github.com/richgel999/miniz/tar.gz/refs/tags/3.0.2 miniz-src

# pcrecomp 需要打上游补丁
if [ -d "$TP/pcrecomp" ] && [ ! -f "$TP/pcrecomp/.patched" ]; then
  (cd "$TP/pcrecomp" && patch -p1 --forward < ../../tools/patches/pcrecomp-mewgenics.patch && touch .patched) \
    || echo "!! pcrecomp 补丁失败，稍后手动处理"
fi

# miniz.c 在 miniz-src 子目录里，搬成 fetch_deps.sh 期望的布局
if [ -d "$TP/miniz-src" ] && [ ! -f "$TP/miniz/miniz.c" ]; then
  cp "$TP"/miniz-src/miniz*.c "$TP"/miniz-src/miniz*.h "$TP/miniz/" 2>/dev/null || true
  cp "$TP"/miniz-src/*.h "$TP/miniz/" 2>/dev/null || true
fi

get() { [ -s "$2" ] || { echo ">> $2"; curl -fsSL --max-time 600 --retry 3 -o "$2" "$1"; }; }
get https://raw.githubusercontent.com/nothings/stb/6b5799bae8a1fe3792691ef4b72ae26434c3e799/stb_dxt.h "$TP/stb/stb_dxt.h"
get https://raw.githubusercontent.com/iOrange/bcdec/80859ed3b7afb1c527a2a99d70c61457bea72d0c/bcdec.h "$TP/stb/bcdec.h"
get https://raw.githubusercontent.com/KhronosGroup/OpenGL-Registry/1cdd228e34966dd6b95bd203e9f84faba0f371a1/xml/gl.xml "$TP/dl/gl.xml"

echo "=== 依赖清单 ==="
for d in pcrecomp SDL3-3.2.12 glslang-14.3.0 SPIRV-Cross-vulkan-sdk-1.4.304.0 miniz; do
  printf "%-40s %s\n" "$d" "$(du -sh "$TP/$d" 2>/dev/null | cut -f1)"
done
ls -la "$TP/stb" "$TP/dl/gl.xml"
echo "DEPS_DONE"
