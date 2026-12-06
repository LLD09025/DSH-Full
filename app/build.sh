#!/usr/bin/env bash
# DSH 完整版 · Android 宿主骨架构建（aapt2 -> javac -> d8 -> apk -> zipalign -> apksigner）
# 不依赖 Gradle / AndroidX；只用当前机器已有的 Android SDK build-tools 与 platform。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/root/android-sdk}}"
BT="${ANDROID_BUILD_TOOLS:-$SDK/build-tools/35.0.0}"
PLAT="${ANDROID_PLATFORM_JAR:-$SDK/platforms/android-34/android.jar}"
KS="${ANDROID_DEBUG_KEYSTORE:-$HOME/.android/debug.keystore}"
APK_NAME="DSH-Full-0.33.0.apk"
OUT="$ROOT/build"

for tool in aapt2 d8 zipalign apksigner; do
  if [ ! -x "$BT/$tool" ]; then
    echo "缺少 build-tools 工具：$BT/$tool（可用 ANDROID_SDK_ROOT / ANDROID_BUILD_TOOLS 覆盖）" >&2
    exit 1
  fi
done
[ -f "$PLAT" ] || { echo "缺少 platform android.jar：$PLAT" >&2; exit 1; }

echo "[0/6] 静态扫描 + 单元测试"
bash "$ROOT/tools/check-no-dshgo.sh"
bash "$ROOT/test.sh"

# targetSdk 28（侧载方案）：Android 10+ 禁止 targetSdk>=29 的 App 执行自身私有目录里的二进制，
# 而运行时 rootfs 里的 node 就在私有目录，只能靠 targetSdk 28 绕过该限制。
# 与 DSH Go（targetSdk 28）同一路线；proot/loader 仍放 nativeLibraryDir。
# 若以后改回 34，必须同时解决私有目录 ELF 执行限制（SELinux exec），否则引擎无法启动。
TARGET_SDK=28
if [ "$TARGET_SDK" -ge 29 ]; then
  echo "targetSdk>=29 会禁止执行私有目录二进制，运行时无法启动；请勿随意上调" >&2
  exit 1
fi

echo "[1/6] 编译资源"
rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"
"$BT/aapt2" compile --dir "$ROOT/res" -o "$OUT/res.zip"

echo "[2/6] 链接资源"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$PLAT" \
  --manifest "$ROOT/AndroidManifest.xml" \
  -A "$ROOT/assets" \
  --java "$OUT/gen" \
  --min-sdk-version 24 --target-sdk-version "$TARGET_SDK" \
  "$OUT/res.zip"

echo "[3/6] 编译 Java"
javac -encoding UTF-8 -nowarn -Xlint:-options -source 8 -target 8 \
  -bootclasspath "$PLAT" -classpath "$PLAT" \
  -d "$OUT/classes" \
  $(find "$ROOT/src" "$OUT/gen" -name '*.java') > "$OUT/javac.log" 2>&1 || { cat "$OUT/javac.log"; exit 1; }
cat "$OUT/javac.log"
test -f "$OUT/classes/com/aifenduan/dshfull/host/MainActivity.class"

echo "[4/6] dex"
"$BT/d8" --lib "$PLAT" --min-api 24 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

echo "[5/6] 打包 + 对齐"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)
if [ -d "$ROOT/lib" ]; then (cd "$ROOT" && zip -q -r "$OUT/unsigned.apk" lib); fi
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[6/6] 签名 + 校验"
"$BT/apksigner" sign \
  --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out "$ROOT/$APK_NAME" "$OUT/aligned.apk"
"$BT/apksigner" verify "$ROOT/$APK_NAME"
"$BT/aapt2" dump badging "$ROOT/$APK_NAME" | head -n 3

echo
echo "✓ 构建通过：$ROOT/$APK_NAME"
sha256sum "$ROOT/$APK_NAME"
