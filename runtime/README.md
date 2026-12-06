# DSH runtime payload 探针

本目录是独立 Android 宿主的**制作/校验原型**，不是可发布运行时。默认命令不会压缩 `/opt/node` 与 `/opt/dsh`。

## 组成

- `scan-runtime.mjs`：扫描两个 runtime 根，生成 `runtime-manifest.json` 与 `checksums/files-*.json` 分片。
- `verify-runtime.mjs`：逐文件校验路径、类型、大小、模式、SHA-256、tree digest、必需文件和许可文件。
- `pack-runtime.sh`：默认 dry-run；显式 `--execute` 后才构建确定性 tar、压缩并分卷。
- `INSTALLER-PSEUDOCODE.md`：Android staging、原子激活、失败回滚和崩溃恢复契约。
- `fixtures/` + `test-runtime.mjs`：只有几 KB 的测试树，不压缩生产 payload。

## 生成生产目录清单（会读取约 533 MB，但不会压缩）

```sh
node scan-runtime.mjs \
  --node /opt/node \
  --dsh /opt/dsh \
  --output ./out/manifest

node verify-runtime.mjs \
  --root ./out/staged-root \
  --manifest ./out/manifest/runtime-manifest.json
```

`verify-runtime.mjs` 的 `--root` 是安装树，其内部必须有 `node/` 和 `dsh/`，对应扫描器产生的逻辑路径。

## 打包保护

```sh
# 只打印计划，不读/复制/压缩 payload：
bash pack-runtime.sh --out ./out

# 确认后才执行真实大包（本任务没有执行）：
bash pack-runtime.sh --out ./out --execute
```

默认 zstd level 19、32 MiB 分卷。测试使用：

```sh
node test-runtime.mjs
```

测试只压缩 `fixtures/source`，覆盖：合法 manifest/verify、hash 篡改、manifest 路径穿越、dry-run 防误触和小 fixture 分卷。

## 开发态可运行子集（task-21）

`out/dev/` 内是本机真机验证用的 **dev-unsigned** payload，未发布、不得作为生产更新源：

- `dsh-runtime-dev-unsigned.tar.gz`：Ubuntu base 24.04.3 arm64 + Node 24.22.1 + SDK/Host DSH 包闭包 + `dsh-full` profile；
- `dev-unsigned-manifest.json`：与包内 `rootfs/runtime-manifest.json` 同内容，兼容 App `RuntimeManifest`（`install.entry`、`requiredFiles`、`integrity.files[]`、treeDigest）；
- `packages.txt` / `excluded-packages.txt`：实际闭包与裁剪清单；
- `build-dev-payload.mjs` / `smoke-dev-payload.mjs`：可重复构建和真实 SDK+Host smoke；
- `install-dev-payload.sh`：必须显式 `--allow-unsigned-dev`，安装到 `<app files>/runtime/versions/<version>/` 并原子更新 current。

开发包明确排除 LibreOffice WASM、Web frontend 和 Inspector。Ubuntu 层已清除 apt/dpkg 状态、多架构冒号路径、setuid/setgid 和 hardlink；绝对系统链接改为 rootfs 内相对链接。宿主仍须从 APK `nativeLibraryDir` 提供 proot/loader/libtalloc/libandroid-shmem，并绑定 `/dev /proc /sys`。

安装示例：

```sh
# 在 App 私有 files 环境/调试 shell 内执行
bash install-dev-payload.sh \
  --root /data/user/0/com.aifenduan.dshfull/files/runtime \
  --allow-unsigned-dev

# debuggable APK 可先复制包到私有目录（提取最终仍建议由 App PayloadPackageInstaller 完成）
bash install-dev-payload.sh --adb-package com.aifenduan.dshfull --allow-unsigned-dev
```

## 当前原型边界

- 已检查文件清单路径穿越、反斜杠、控制字符、重复路径、特殊文件、模式上限、单文件/总量/条目数上限。
- 真实 `/opt` 里的 npm 内部 symlink 会在打包 staging 中物化为普通文件；扫描器仅允许目标仍在同一 runtime 根内且指向普通文件的链接，外部/目录链接拒绝，payload 本身不含链接。
- `verify-runtime.mjs` 校验的是**已 stage 的文件树**；Android tar header 预检仍须按 `docs/runtime-host.md §6.2` 在解压前实现。
- manifest 还未做 Ed25519 签名；生产发布器必须对 canonical manifest 签名，Android 固定公钥验证。
- fixture 的 LICENSE 是测试占位，生产构建必须复制完整上游许可和 `SOURCE-OFFER.txt`。
