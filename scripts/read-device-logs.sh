#!/usr/bin/env bash
# 读取 DSH 完整版的日志：优先公共目录（容器可直接读），其次 App 外部目录
set -uo pipefail
PKG=com.aifenduan.dshfull
CANDIDATES=(
  "/sdcard/Download/dsh-full/logs"
  "/sdcard/Android/data/$PKG/files/logs"
  "/data/data/$PKG/files/logs"
)
found=0
for dir in "${CANDIDATES[@]}"; do
  if [ -d "$dir" ]; then
    found=1
    echo "===== 日志目录：$dir ====="
    ls -lt "$dir" | head -10
    echo
    for f in "$dir"/crash-*.txt; do
      [ -e "$f" ] || continue
      echo "----- $(basename "$f") -----"
      tail -100 "$f"
      echo
    done
    echo "----- app.log 末 150 行 -----"
    tail -150 "$dir/app.log" 2>/dev/null || echo "（无 app.log）"
    echo
  fi
done
if [ "$found" -eq 0 ]; then
  echo "没找到任何日志目录："
  printf '  - %s\n' "${CANDIDATES[@]}"
  echo
  echo "可能原因：App 没安装成功 / 装的是旧版（0.13.1 及以前不写公共目录）/ 启动前就崩了。"
  exit 1
fi
