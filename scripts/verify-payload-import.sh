#!/usr/bin/env bash
# 发布门禁：用 JVM 真跑一遍内置 payload 的导入（解包→校验→原子安装→检查关键文件）
set -euo pipefail
APP="$(cd "$(dirname "$0")/.." && pwd)/app"
PKG="${1:-$APP/assets/payload/dsh-runtime.tar.gz}"
WORK=$(mktemp -d /tmp/dsh-payload-verify.XXXXXX)
trap 'rm -rf "$WORK"' EXIT
echo "== 用真 payload 验证导入：$PKG =="
mkdir -p "$WORK/classes" "$WORK/runtime-test"
javac -encoding UTF-8 -d "$WORK/classes" \
  "$APP"/src/com/aifenduan/dshfull/json/*.java \
  "$APP"/src/com/aifenduan/dshfull/runtime/PayloadProvider.java \
  "$APP"/src/com/aifenduan/dshfull/runtime/LaunchedProcess.java \
  "$APP"/src/com/aifenduan/dshfull/runtime/ProcessLauncher.java \
  "$APP"/src/com/aifenduan/dshfull/runtime/RuntimeLayout.java \
  "$APP"/src/com/aifenduan/dshfull/runtime/RuntimeManifest.java \
  "$APP"/src/com/aifenduan/dshfull/runtime/RuntimeManifestException.java \
  "$APP"/src/com/aifenduan/dshfull/runtime/RuntimeInstaller.java \
  "$APP"/src/com/aifenduan/dshfull/host/PayloadPackageInstaller.java \
  "$APP"/../scripts/tools/RealPayloadMain.java
java -Xmx512m -cp "$WORK/classes" -Ddsh.verify.work="$WORK/runtime-test" RealPayloadMain "$PKG" | tee "$WORK/out.txt"
grep -q '^DONE$' "$WORK/out.txt" || { echo "FAIL: 导入未完成"; exit 1; }
grep -q 'node=true' "$WORK/out.txt" || { echo "FAIL: 缺 node"; exit 1; }
grep -q 'dshBin=true' "$WORK/out.txt" || { echo "FAIL: 缺 dsh 入口"; exit 1; }
grep -q 'profile=true' "$WORK/out.txt" || { echo "FAIL: 缺 profile"; exit 1; }
ROOT=$(sed -n 's/^versionDir=//p' "$WORK/out.txt" | head -1)/rootfs
"$ROOT/opt/node/bin/node" --version >/dev/null
HOME="$ROOT/root" DSH_HOME="$ROOT/root/.dsh" "$ROOT/opt/node/bin/node" \
  "$ROOT/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js" --profile dsh-full --help >/dev/null
echo "PASS · payload 可导入且 node/dsh 可运行"
