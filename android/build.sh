#!/usr/bin/env bash
# 「小满专线」安卓端一键打包：aapt2 + javac + d8 + zipalign + apksigner（无 Gradle 依赖）
# 只打 arm64-v8a（libbox.so 取自 ../third-party/libbox-1.14.10.aar）
# 输出：~/workspace/your_files/xiaoman-proxy.apk（debug 签名，可直接安装/覆盖升级）
set -euo pipefail
cd "$(dirname "$0")"

export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/javacheck/jdk-21.0.13.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="${ANDROID_HOME:-$HOME/workspace/android-sdk}"
BT="$SDK/build-tools/35.0.0"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
LIBBOX_AAR="../third-party/libbox-1.14.10.aar"
LIBBOX_JAR="../third-party/libbox-aar/classes.jar"
OUT="build-manual"
APK_OUT="$HOME/workspace/your_files/xiaoman-proxy.apk"

[ -f "$LIBBOX_AAR" ] || { echo "找不到 $LIBBOX_AAR" >&2; exit 1; }
[ -f "$LIBBOX_JAR" ] || { echo "找不到 $LIBBOX_JAR" >&2; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/lib/arm64-v8a"

echo "[1/7] aapt2 compile"
"$BT/aapt2" compile --dir res -o "$OUT/compiled/res.zip"

echo "[2/7] aapt2 link"
"$BT/aapt2" link \
  -o "$OUT/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  --java "$OUT/gen" \
  --min-sdk-version 26 --target-sdk-version 35 \
  "$OUT/compiled/res.zip"

echo "[3/7] javac"
javac -encoding UTF-8 -source 11 -target 11 \
  -cp "$ANDROID_JAR:$LIBBOX_JAR" \
  -d "$OUT/classes" \
  $(find src "$OUT/gen" -name '*.java')

echo "[4/7] d8 (app classes + libbox classes.jar)"
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class') "$LIBBOX_JAR"

echo "[5/7] extract libbox.so (arm64-v8a only)"
unzip -p "$LIBBOX_AAR" jni/arm64-v8a/libbox.so > "$OUT/lib/arm64-v8a/libbox.so"
ls -lh "$OUT/lib/arm64-v8a/libbox.so"

echo "[6/7] add dex + native lib, zipalign"
(cd "$OUT/dex" && zip -q ../unsigned.apk classes*.dex)
# extractNativeLibs=true，.so 压缩存放减小 APK，安装时解压
(cd "$OUT" && zip -q -9 unsigned.apk lib/arm64-v8a/libbox.so)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[7/7] sign (debug keystore)"
# keystore 放在工程目录持久保存，保证每次打包签名一致、可覆盖安装升级
KS="$PWD/debug.keystore"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -v -keystore "$KS" -storepass android \
    -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=XiaomanProxy,O=Xiaoman,C=CN" >/dev/null 2>&1
fi
mkdir -p "$HOME/workspace/your_files"
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out "$APK_OUT" "$OUT/aligned.apk"

"$BT/apksigner" verify --verbose "$APK_OUT" | head -5
"$BT/aapt2" dump badging "$APK_OUT" | head -8
ls -lh "$APK_OUT"
echo "APK_OK $APK_OUT"
