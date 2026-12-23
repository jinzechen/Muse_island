#!/bin/bash
# 手工构建（无 Gradle）：kotlinc/ecj 编译 -> d8 转 dex -> aapt2 打包 -> zipalign -> apksigner 签名
# 公开版构建脚本：不注入任何个人配置。上传端点/令牌自备，见 README「自备配置」。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
TOOLS="${ANDROID_TOOLS:-$HOME/workspace/android-tools}"
JAVA="$TOOLS/jre/bin/java"
KEYTOOL="$TOOLS/jre/bin/keytool"
ANDROID_JAR="$TOOLS/android-34/android.jar"
BT="$TOOLS/android-14"
OUT="$ROOT/out"
mkdir -p "$OUT/classes" "$OUT/dex"

echo "== version =="
grep -o 'android:versionCode="[0-9]*"' "$ROOT/app/AndroidManifest-app.xml"
grep -o 'android:versionName="[^"]*"' "$ROOT/app/AndroidManifest-app.xml"

echo "== upload config =="
# 默认用占位配置 app/assets/upload.json（YOUR_SERVER / YOUR_TOKEN），录音上传不会连任何真实服务器。
# 要接自己的服务器：构建前设置环境变量，脚本会把配置写进 assets（该文件已在 .gitignore 思路下自理，勿提交真值）：
#   NAILONG_UPLOAD_URL=https://你的服务器:端口/nailong-upload NAILONG_UPLOAD_TOKEN=你的令牌 ./build.sh
if [ -n "${NAILONG_UPLOAD_URL:-}" ] && [ -n "${NAILONG_UPLOAD_TOKEN:-}" ]; then
  python3 -c "import json,os; json.dump({'url':os.environ['NAILONG_UPLOAD_URL'],'token':os.environ['NAILONG_UPLOAD_TOKEN']}, open('$ROOT/app/assets/upload.json','w'))"
  echo "upload.json 已按环境变量写入（值不打印）"
else
  echo "未设置 NAILONG_UPLOAD_URL/TOKEN，使用占位配置"
fi

echo "== compile xposed stub (compile-only) =="
mkdir -p "$OUT/stub-classes"
find "$ROOT/stub" -name '*.java' > "$OUT/stub-sources.txt"
"$JAVA" -jar "$TOOLS/dl/ecj.jar" -encoding UTF-8 -1.8 -classpath "$ANDROID_JAR" \
  -d "$OUT/stub-classes" @"$OUT/stub-sources.txt"

echo "== gen R.java =="
"$BT/aapt2" compile --dir "$ROOT/app/res" -o "$OUT/res.zip"
mkdir -p "$OUT/gen"
"$BT/aapt2" link --manifest "$ROOT/app/AndroidManifest-app.xml" -I "$ANDROID_JAR" \
  --min-sdk-version 26 --target-sdk-version 34 -A "$ROOT/app/assets" \
  --java "$OUT/gen" -o "$OUT/gen-tmp.apk" "$OUT/res.zip"

echo "== compile (kotlinc + ecj, 纯Kotlin原生) =="
rm -rf "$OUT/classes"; mkdir -p "$OUT/classes"
find "$ROOT/app/src" -name '*.kt' > "$OUT/kt-sources.txt"
find "$ROOT/app/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
echo "kt=$(wc -l < "$OUT/kt-sources.txt") java=$(wc -l < "$OUT/sources.txt")"
if [ -s "$OUT/kt-sources.txt" ]; then
  JAVA_HOME="$TOOLS/jre" "$TOOLS/kotlinc/bin/kotlinc" -jvm-target 1.8 -no-stdlib \
    -classpath "$ANDROID_JAR:$OUT/stub-classes:$TOOLS/kotlinc/lib/kotlin-stdlib.jar" \
    -d "$OUT/classes" @"$OUT/kt-sources.txt" @"$OUT/sources.txt"
fi
if [ -s "$OUT/sources.txt" ]; then
  "$JAVA" -jar "$TOOLS/dl/ecj.jar" -encoding UTF-8 -1.8 \
    -classpath "$ANDROID_JAR:$OUT/stub-classes:$OUT/classes:$TOOLS/kotlinc/lib/kotlin-stdlib.jar" \
    -d "$OUT/classes" @"$OUT/sources.txt"
fi

echo "== dex (d8) =="
"$JAVA" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
  --release --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class') "$TOOLS/kotlinc/lib/kotlin-stdlib.jar"

if [ ! -f "$OUT/debug.keystore" ]; then
  echo "== gen debug keystore =="
  "$KEYTOOL" -genkeypair -keystore "$OUT/debug.keystore" -storepass android \
    -keypass android -alias nailong -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Nailong Shell, O=Nailong, C=CN"
fi

build_variant() {
  local variant="$1" manifest="$2" apk="$OUT/nailong-shell-$1.apk"
  echo "== package $variant =="
  "$BT/aapt2" link --manifest "$manifest" -I "$ANDROID_JAR" \
    --min-sdk-version 26 --target-sdk-version 34 \
    -A "$ROOT/app/assets" \
    -o "$OUT/unsigned-$variant.apk" "$OUT/res.zip"
  (cd "$OUT/dex" && zip -q "$OUT/unsigned-$variant.apk" classes.dex)
  rm -rf "$OUT/lib"
  if ls "$ROOT"/app/jniLibs/arm64-v8a/*.so >/dev/null 2>&1; then
    mkdir -p "$OUT/lib/arm64-v8a" && cp "$ROOT"/app/jniLibs/arm64-v8a/*.so "$OUT/lib/arm64-v8a/" && (cd "$OUT" && zip -q -0 "$OUT/unsigned-$variant.apk" lib/arm64-v8a/*.so)
  fi
  "$BT/zipalign" -p -f 4 "$OUT/unsigned-$variant.apk" "$OUT/aligned-$variant.apk"
  "$JAVA" -jar "$BT/lib/apksigner.jar" sign --ks "$OUT/debug.keystore" \
    --ks-pass pass:android --key-pass pass:android --out "$apk" \
    "$OUT/aligned-$variant.apk"
  "$JAVA" -jar "$BT/lib/apksigner.jar" verify --verbose "$apk" | head -5
  ls -lh "$apk"
}

build_variant app "$ROOT/app/AndroidManifest-app.xml"
build_variant module "$ROOT/app/AndroidManifest-module.xml"

echo "== assemble FINASU module zip =="
mkdir -p "$ROOT/module/system/priv-app/NailongShell"
cp "$OUT/nailong-shell-module.apk" \
  "$ROOT/module/system/priv-app/NailongShell/NailongShell.apk"
rm -f "$OUT/nailong-module.zip"
(cd "$ROOT/module" && zip -qr "$OUT/nailong-module.zip" . -x '.*')
ls -lh "$OUT/nailong-module.zip"
