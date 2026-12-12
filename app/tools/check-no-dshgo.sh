#!/usr/bin/env bash
# 静态扫描：确认宿主骨架没有依赖 / 跳转 DSH Go。
# 任何一条命中都视为失败（exit 1）。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PATTERN='dshgo://|com\.dshmobile|openDshGo|isDshGoInstalled|com\.dsh\.go|com\.dshmobile\.probe'
hits="$(grep -rniE "$PATTERN" src res AndroidManifest.xml cmds 2>/dev/null || true)"

if [ -n "$hits" ]; then
  echo "✗ 发现 DSH Go 依赖/跳转痕迹：" >&2
  echo "$hits" >&2
  exit 1
fi

# 护栏：WebView 只允许出现在「完整工作台」这一个载体里（加载本机 127.0.0.1 的上游 Web UI），
# 其它功能页仍必须是原生实现；同时禁止任何指向 DSH Go 的跳转。
WEBVIEW_HITS=$(grep -rln 'android\.webkit\.WebView' src 2>/dev/null | grep -vE 'WebWorkbenchActivity.java|WebShellActivity.java' || true)
if [ -n "$WEBVIEW_HITS" ]; then
  echo "✗ 只有 WebShellActivity / WebWorkbenchActivity 可以使用 WebView，以下文件违规：$WEBVIEW_HITS" >&2
  exit 1
fi

echo "✓ 静态扫描通过：没有 dshgo:// / DSH Go 包名 / openDshGo / WebView 兜底"
