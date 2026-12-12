#!/usr/bin/env bash
# DSH 完整版 · 宿主骨架单元测试（不依赖 Gradle / JUnit）
# 纯 Java：json + sdk + runtime 三个包 + test/ 下的 main 式测试。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="$ROOT/build/test-classes"

rm -rf "$OUT"
mkdir -p "$OUT"

SOURCES=()
while IFS= read -r f; do SOURCES+=("$f"); done < <(find \
  "$ROOT/src/com/aifenduan/dshfull/json" \
  "$ROOT/src/com/aifenduan/dshfull/sdk" \
  "$ROOT/src/com/aifenduan/dshfull/runtime" \
  "$ROOT/src/com/aifenduan/dshfull/host/ProotLaunchPlan.java" \
  "$ROOT/src/com/aifenduan/dshfull/host/CredentialsFile.java" \
  "$ROOT/src/com/aifenduan/dshfull/host/ProviderPatch.java" \
  "$ROOT/src/com/aifenduan/dshfull/host/ModelDiscovery.java" \
  "$ROOT/src/com/aifenduan/dshfull/host/UpdateChecker.java" \
  "$ROOT/src/com/aifenduan/dshfull/host/PatchMerge.java" \
  "$ROOT/src/com/aifenduan/dshfull/host/PayloadPackageInstaller.java" \
  "$ROOT/src/com/aifenduan/dshfull/host/HostApi.java" \
  "$ROOT/src/com/aifenduan/dshfull/host/HostApiException.java" \
  "$ROOT/src/com/aifenduan/dshfull/host/HostApiProvider.java" \
  "$ROOT/src/com/aifenduan/dshfull/host/HostData.java" \
  "$ROOT/src/com/aifenduan/dshfull/hostapi" \
  "$ROOT/test" -name '*.java' | sort)

echo "[test] javac ${#SOURCES[@]} 个文件"
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options \
  -d "$OUT" "${SOURCES[@]}"

echo "[test] run"
cd "$ROOT"
java -cp "$OUT" com.aifenduan.dshfull.TestMain
