#!/bin/sh
# 不用 gradle，用 aapt2 + javac + d8 + zipalign + apksigner 手工组出上游 0.2.3 的 APK。
# 产物：out/Mewgenics-0.2.3-clean.apk（干净的上游版，用来验证闪退是否真的修好了）
set -e
OUT=$(cd "$(dirname "$0")" && pwd)
SRC="$OUT/src"
# 本地工具链路径与签名信息放 local.env（不入库），也可用环境变量覆盖
if [ -f "$OUT/local.env" ]; then . "$OUT/local.env"; fi
JDK="${JDK:-/e/game/mewgenics/dev/mewgenics-touch-mod/tools/jdk/jdk-17.0.2/bin}"
AJ="${AJ:-/e/game/mewgenics/dev/mewgenics-touch-mod/tools/plat/android-35/android.jar}"
BT="${BT:-/e/game/mewgenics/dev/mewgenics-touch-mod/tools/bt/android-14}"
: "${KS_FILE:?请在 local.env 或环境变量里设置 KS_FILE（签名 keystore 路径）}"
: "${KS_PASS:?请在 local.env 或环境变量里设置 KS_PASS（keystore 密码）}"
KS_ALIAS="${KS_ALIAS:-mew}"
AAPT2="$BT/aapt2.exe"
WORK="$OUT/work_apk"
APP="$SRC/android/app/src/main"
VERCODE=${VERCODE:-9}
VERNAME=${VERNAME:-0.2.3}

mkdir -p "$WORK/res" "$WORK/classes" "$WORK/dex" "$WORK/gen" "$OUT/out"
rm -f "$WORK/app.apk" "$WORK/unsigned.apk" "$WORK/aligned.apk" "$WORK/res.zip"
# 清空上一轮编译出的 class 与 dex：删掉的类/方法若不清会残留进本次 dex
# 只清内容不删目录本身：某些安全删除包装（沙箱回收站）对整目录 rm -rf 会失败退出，
# 触发 set -e 导致构建半路中止，而残留的旧 .class 又会混进本次 dex。
find "$WORK/classes" "$WORK/dex" -mindepth 1 -delete 2>/dev/null || true
mkdir -p "$WORK/classes" "$WORK/dex"

echo "[1/6] aapt2 compile"
# 日志用带 PID 的文件名：固定名会被杀软/索引短暂占用，追加报 Permission denied
ALOG="$WORK/aapt.$$.log"
"$AAPT2" compile --dir "$APP/res" -o "$WORK/res.zip" > "$ALOG" 2>&1 || { cat "$ALOG"; exit 1; }

echo "[2/6] aapt2 link"
# gradle 会把 namespace 注入 manifest，aapt2 需要显式 package 属性
sed 's|<manifest xmlns:android="http://schemas.android.com/apk/res/android">|<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="ch.plum.mewgenics">|' \
  "$APP/AndroidManifest.xml" > "$WORK/AndroidManifest.xml"
grep -q 'package="ch.plum.mewgenics"' "$WORK/AndroidManifest.xml" || { echo "manifest 改写失败"; exit 1; }
"$AAPT2" link -o "$WORK/app.apk" -I "$AJ" --manifest "$WORK/AndroidManifest.xml" \
  -R "$WORK/res.zip" --java "$WORK/gen" -A "$APP/assets" \
  --min-sdk-version 29 --target-sdk-version 35 --version-code "$VERCODE" --version-name "$VERNAME" \
  >> "$ALOG" 2>&1 || { tail -20 "$ALOG"; exit 1; }

echo "[3/6] javac"
# 不能用 -bootclasspath（java 17 javac 在 -source 8 下没有 LambdaMetafactory），
# 改成把 android.jar 放 classpath：android.* 从这里来，java.* 用 JDK 自带的。
# 我们只用到 File/String/List 这类基础 API，min-api 29 都有。
"$JDK/javac" -J-Dfile.encoding=UTF-8 -source 8 -target 8 -classpath "$AJ" \
  -encoding UTF-8 -d "$WORK/classes" $(find "$APP/java" "$WORK/gen" -name "*.java") > "$WORK/javac.log" 2>&1 \
  || { grep -v "^注:" "$WORK/javac.log" | head -25; echo "!! javac 失败"; exit 1; }

echo "[4/6] d8"
"$JDK/java" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --min-api 29 --lib "$AJ" \
  --output "$WORK/dex" $(find "$WORK/classes" -name "*.class")

echo "[5/6] 组装"
python "$OUT/assemble_apk.py" "$WORK/app.apk" "$WORK/dex/classes.dex" "$APP/jniLibs/arm64-v8a" "$WORK/unsigned.apk"

echo "[6/6] zipalign + sign"
"$BT/zipalign.exe" -p -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"
"$JDK/java" -jar "$BT/lib/apksigner.jar" sign \
  --ks "$KS_FILE" \
  --ks-pass pass:"$KS_PASS" --key-pass pass:"$KS_PASS" --ks-key-alias "$KS_ALIAS" --min-sdk-version 29 \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$OUT/out/Mewgenics-0.2.3-clean.apk" "$WORK/aligned.apk"
ls -la "$OUT/out/Mewgenics-0.2.3-clean.apk"
