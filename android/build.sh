#!/bin/bash
# Muse Island (Android) 手工构建,无 Gradle:
#   kotlinc -> d8 -> aapt2 -> zipalign -> apksigner
#
# 为什么不用 Gradle:上游就是纯 Kotlin 加系统 API,没有 AndroidX 依赖,
# 一条脚本能编完,少一套要维护的构建系统。想要 Gradle 的人欢迎提 PR,
# 源码布局(app/src、app/res、app/assets)是标准的那套。
#
# 工具链默认在 ~/workspace/android-tools/,长这样(BUILDING.md 有下载说明):
#   jre/bin/java, jre/bin/keytool   Temurin 17
#   android-34/android.jar          平台 34
#   android-14/                     build-tools(aapt2、zipalign、lib/d8.jar、lib/apksigner.jar)
#   kotlinc/                        Kotlin 编译器
# 别的位置用 ANDROID_TOOLS=/path ./build.sh 指过去。
#
# 配置:android/config.json 存在才打进 assets(它在 .gitignore 里)。
# 不填也照常编,录音上传和自定义 TTS 只是不启用。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
TOOLS="${ANDROID_TOOLS:-$HOME/workspace/android-tools}"
JAVA="${JAVA:-$TOOLS/jre/bin/java}"
KEYTOOL="${KEYTOOL:-$TOOLS/jre/bin/keytool}"
ANDROID_JAR="${ANDROID_JAR:-$TOOLS/android-34/android.jar}"
BT="${BUILD_TOOLS:-$TOOLS/android-14}"
KOTLINC="${KOTLINC:-$TOOLS/kotlinc/bin/kotlinc}"
STDLIB="${KOTLIN_STDLIB:-$TOOLS/kotlinc/lib/kotlin-stdlib.jar}"
OUT="$ROOT/out"

for f in "$JAVA" "$ANDROID_JAR" "$BT/aapt2" "$BT/zipalign" "$KOTLINC" "$STDLIB"; do
  [ -e "$f" ] || { echo "缺工具:$f(见 BUILDING.md,或用 ANDROID_TOOLS 指到你的工具链)"; exit 1; }
done
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/assets"

echo "== assets"
rm -rf "$OUT/assets"; mkdir -p "$OUT/assets"
if [ -f "$ROOT/config.json" ]; then
  cp "$ROOT/config.json" "$OUT/assets/config.json"
  echo "config.json 打进去了(内容不打印)"
else
  echo "没有 config.json,按全默认编(不上传、系统 TTS、官方页面)"
fi

echo "== compile kotlin"
rm -rf "$OUT/classes"; mkdir -p "$OUT/classes"
find "$ROOT/app/src" -name '*.kt' | sort > "$OUT/kt-sources.txt"
echo "kt=$(wc -l < "$OUT/kt-sources.txt")"
JAVA_HOME="$(dirname "$(dirname "$JAVA")")" "$KOTLINC" -jvm-target 1.8 -no-stdlib \
  -classpath "$ANDROID_JAR:$STDLIB" \
  -d "$OUT/classes" @"$OUT/kt-sources.txt"

echo "== dex (d8)"
rm -rf "$OUT/dex"; mkdir -p "$OUT/dex"
"$JAVA" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
  --release --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class') "$STDLIB"

if [ ! -f "$OUT/debug.keystore" ]; then
  echo "== gen debug keystore(只供本地调试,发布请用你自己的签名)"
  "$KEYTOOL" -genkeypair -keystore "$OUT/debug.keystore" -storepass android \
    -keypass android -alias museisland -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Muse Island Debug, O=Muse Island, C=CN"
fi

echo "== package"
"$BT/aapt2" compile --dir "$ROOT/app/res" -o "$OUT/res.zip"
"$BT/aapt2" link --manifest "$ROOT/app/AndroidManifest.xml" -I "$ANDROID_JAR" \
  --min-sdk-version 26 --target-sdk-version 34 \
  -A "$OUT/assets" \
  -o "$OUT/unsigned.apk" "$OUT/res.zip"
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -p -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$JAVA" -jar "$BT/lib/apksigner.jar" sign --ks "$OUT/debug.keystore" \
  --ks-pass pass:android --key-pass pass:android --out "$OUT/muse-island.apk" \
  "$OUT/aligned.apk"
"$JAVA" -jar "$BT/lib/apksigner.jar" verify --verbose "$OUT/muse-island.apk" | head -5
ls -lh "$OUT/muse-island.apk"
echo "编好了:$OUT/muse-island.apk"
