# DSH 独立 Android 宿主 · 运行时 Payload 安装器设计

- 文档：`dsh-full/docs/runtime-host.md`
- 所属：DSH 独立宿主（不再依赖 DSH Go / Termux / 用户手动导入 rootfs）
- 版本：设计稿 v0.1（2026-12-05）
- 作者：DSH 项目组（产品署名：**DSH 1.0.0 · 爱偷懒的端**）
- 配套：`dsh-full/docs/runtime-manifest.example.json`（payload manifest 草案）
- 关联任务：task-10（本文档）、task-11（SDK stdio 协议闭环）、task-12（原生 UI 与模块边界）

> 本文只写设计与证据，不复制、不内置任何第三方未确认的可执行资源；所有"实测"数据均可在
> 本文附录 D 的命令下复现。凡标【待验证】的结论，必须在真机上验证后才可写进发布说明。

---

## 0. 结论摘要（给决策用）

1. **运行时不能塞进 APK。** 单份 Node + DSH 已实测 533 MB（解压后），压缩后仍约 300 MB 量级，
   APK 体积、Google Play 政策、商店审核都不支持；因此 APK 只做**宿主外壳**（目标 < 8 MB），
   首次启动下载运行时代码包（payload），装进 App 私有目录。
2. **必须先下载、再校验、再原子安装。** 下载分卷（建议 32 MiB/卷，2 路并发）+ SHA-256 逐卷校验 +
   manifest Ed25519 签名 + tar 安全白名单 + 解压到 staging 后 `fsync` + `rename` 原子切换；
   安装失败或任一步校验不过，一律丢弃 staging，保留上一版可运行版本。
3. **运行时形态 = proot + glibc rootfs + Node 24 + DSH 0.2.2-rc.1。** 证据：所有 6 个原生
   `.node` 扩展都是 `linux-arm64-gnu`（glibc）ABI，Alpine/musl 方案不成立；Node 24 官方 arm64
   二进制同样依赖 glibc 2.39 级工具链。
4. **执行权限是本设计最硬的 Android 约束。** Android 10+ 对 `targetSdkVersion >= 29` 的应用禁止
   在可写私有目录 `exec()`；现有 DSH Go APK（`com.dshmobile.probe`）实测 `targetSdkVersion='28'`，
   并把 `assets/proot`（247 KB）与 `assets/loader`（18 KB）随 APK 分发。本设计给出两条合规路线
   （§9.1）：**A. targetSdk 28 + 从 assets 解出可执行文件**；**B. targetSdk 34 + 可执行文件放
   `nativeLibraryDir`（`extractNativeLibs=true`，ELF 改名 `.so`）**。二者都**不能上 Google Play**
   （§13.4），只能官网 / 自有渠道侧载。
5. **16 KB 页大小是发布阻断项【待验证】。** 实测本机 6 个 `.node`、proot、loader 的 ELF `LOAD`
   段偏移并非全部 16 KB 对齐（例：`pty.node` 偏移 `0xcba8`，`proot` 偏移 `0x38b00`）。Android 15+
   的 16 KB 页设备上必须真机跑通；不通过则需重编 16 KB 对齐版本 payload，按 ABI + 页大小选择。
6. **体积预算（实测 + 估算）**：完整通道下载 ≈ 320 MB、安装后 ≈ 870 MB，安装峰值需 ≥ 2.2 GB 可用空间；
   精简通道（去掉 145 MB 的 LibreOffice WASM）下载 ≈ 265 MB、安装 ≈ 720 MB。运行数据（会话、插件、
   附件）会持续增长：本机一个装了不少插件的 profile 实测已 632 MB。
7. **进程模型**：`RuntimeService`（前台服务）持有 proot 子进程，`--kill-on-exit` 保证 App 进程死亡时
   子进程一起退出；就绪探测以 **token 化 URL 行**（`dsh web: <url>`，实测包含进程 token）或
   stdio JSON-RPC 握手为准，不靠盲等端口。
8. **更新策略**：整包替换（不做二进制 delta），保留 N-1 个版本做回滚；运行数据与运行时**分目录**，
   升级不动 `DSH_HOME`；但 Node/DSH 升级可能迁移会话格式，回滚前必须做数据快照（§8.3）。
9. **许可与来源**：Node MIT、dsh（及大多数子包）MIT、sharp/sherpa-onnx Apache-2.0、
   libreoffice-kit-wasm MPL-2.0（含 LibreOffice MPL）、proot GPL-2.0-or-later、talloc LGPL-3.0。
   分发 proot 必须随附源码获取方式；payload 必须内置 `LICENSES/` 与 `SOURCE-OFFER.txt`（§13）。
10. **首版只支持 `arm64-v8a`（arm64）**，`armeabi-v7a` 留待第二阶段（需 32 位 node/proot/rootfs 全套）。

---

## 1. 事实基线（本机实测，2026-12-05，arm64 / Android，proot Ubuntu 24.04）

### 1.1 运行时组成与体积

| 组件 | 实测值 | 说明 |
|---|---|---|
| Node | `v24.22.1` | `/opt/node` 共 137 MB；`bin/node` 单文件 123,377,224 B（117.6 MiB） |
| Node 压缩后 | `gzip -1` = 48,264,856 B（46.0 MiB） | 压缩比 ≈ 2.56 |
| DSH | `@deepseek-ai/dsh@0.2.2-rc.1` | `engines.node >= 24.9.0`，`bin: lib/bin.js`，ESM，90 个依赖 |
| DSH 依赖树 | 396 MB / 13,655 文件 / 3,681 目录 / 13 符号链接 | `/opt/dsh/node_modules` |
| 其中最大子项 | `@deepseek-ai` 253 MB（含 `libreoffice-kit-wasm` 145 MB、`dsh-experimental-inspector` 26 MB、`dsh-client-ui-sidebar-documentpreview` 15 MB、`dsh-web-frontend` 5.6 MB）、`sherpa-onnx-linux-arm64` 39 MB、`@img`（sharp）19 MB | |
| 压缩比抽样 | 3 个 JS 包：5.77 MB → 1.81 MB（3.19×）；WASM assets：151.9 MB → 53.0 MB（2.87×） | 用于估算整包体积 |
| 运行时合计（不含量 rootfs） | Node 137 + DSH 396 ≈ **533 MB** | 与 lead 给的"约 534 MB"一致 |
| 运行数据（可增长） | 本机 `/root/.dsh`：profiles 633 MB（其中 `profiles/web/node_modules` 632 MB，来自已装插件）、speech-to-text 231 MB、attachments 167 MB、sessions 36 MB | 干净 profile 仅 20 KB；增长几乎都来自插件与附件 |

### 1.2 原生模块与 ABI（决定"必须 glibc"，见 §2.2）

`find /opt/dsh/node_modules -name '*.node'` 共 6 个：

| 文件 | 大小 | 发行方/许可 | 目标 ABI |
|---|---|---|---|
| `@deepseek-ai/node-addon-system-linux-arm64/bin/glibc/system.node` | 7.7 KB | 内部包 | linux-arm64 **glibc** |
| `@img/sharp-linux-arm64/lib/sharp-linux-arm64-0.35.5.node` | 270 KB | Apache-2.0 | linux-arm64 glibc |
| `@koromix/koffi-linux-arm64/linux_arm64/koffi.node` | 1.2 MB | MIT | linux-arm64 glibc |
| `node-addon-require-builtin-linux-arm64-gnu/.../linux-arm64-gnu-napi-v9.node` | 130 KB | — | gnu（glibc） |
| `node-pty/prebuilds/linux-arm64/pty.node` | 53 KB | MIT | linux-arm64 glibc |
| `sherpa-onnx-linux-arm64/sherpa-onnx.node` | 800 KB | Apache-2.0 | linux-arm64 glibc |

`node_modules` 里还有大量 `@img/sharp-*`、`@opentelemetry/*` 等二次依赖，`package.json` 的
`os:["linux"], cpu:["arm64"]` 进一步确认：**payload 只能跑在 Linux 用户态（proot 里的 glibc 发行版）**。

### 1.3 现有 DSH Go 已经验证过的 Android 做法（可作为本设计的实证参考）

对 `/sdcard/Download/DSH-Go/Tdsh-0.4.9.36.apk`（`com.dshmobile.probe`，39.3 MB）只读检查：

- `aapt2 dump badging`：`sdkVersion:'24'`、**`targetSdkVersion:'28'`**、`versionName 0.4.9.36`。
- APK 内自带：`assets/proot`（247,408 B）、`assets/loader`（18,136 B）、`assets/loader32`、
  `assets/libs/libandroid-shmem.so`、`assets/libs/libtalloc.so.2`。
- dex 字符串可见：`--link2symlink`、`--kill-on-exit`、`rootfs/opt/node-v22.23.2-linux-arm64/bin/node`、
  `rootfs/root/.dsh/sessions/`、`127.0.0.1:3080`、`/run/dsh-vsd/token`、`/sdcard/Download/Tdsh`。
- 结论：DSH Go **今天仍要求用户手动把 rootfs 压缩包放到 `/sdcard/Download/Tdsh`**，引擎靠
  App 自带 proot + loader 起。**本任务要补的正是"首次自动下载/校验/解压 rootfs + node + dsh"这一层**。
- 注意：DSH Go 内置 Node 是 **v22.23.2**，而 `@deepseek-ai/dsh@0.2.2-rc.1` 声明
  `engines.node >= 24.9.0`。**不要照抄它的 Node 版本**；payload 必须自带满足 engines 的 Node ≥ 24.9。

另：现有网页版外壳 APK（`com.aifenduan.dsh` 1.3.0）实测 124,623 B、`targetSdkVersion 34`、`minSdk 24`，
只含 WebView assets，不含任何引擎——这正是"外壳 + 引擎分离"的现成先例。

### 1.4 本机可用于验证/构建的工具

`node v24.22.1`、`python3 3.12.15`、`readelf`/`llvm-readelf`、`sha256sum`、`tar`、`gzip`、`bzip2`、`zstd`、
`aapt2`、`jadx`、`gradle 8.14.3`、`unzip`。**本机没有 proot 可执行文件**（我们是 proot 里面的用户态），
所以 proot/loader 必须作为 payload 或 APK 资产单独获取/自建（见 §13 来源要求）。

---

## 2. 由事实推出的硬约束

### 2.1 不能塞进 APK（体积 + 政策）

- 533 MB 运行时代码 + 约 300 MB rootfs，即使极限压缩也 > 300 MB；APK/ZIP 上限、安装时长、
  每次更新重装、Play 200 MB 级限制都不成立。
- 运行时代码含可执行 ELF 与 JS 插件，属于"应用内下载可执行代码"，**Google Play 的
  Device and Network Abuse 政策禁止**（§13.4）。所以本宿主走官网侧载，与现有 DSH 1.x APK 的分发方式一致。

### 2.2 必须 glibc + proot（不能 musl / 不能纯 bionic）

- 6/6 原生扩展是 `linux-arm64-gnu`；Alpine(musl) 的 rootfs 无法 dlopen 这些 `.node`。
- 纯 Android bionic + Termux 式自编 Node 需要全部 `.node` 重新用 bionic 工具链编译；当前依赖树包含
  sharp、koffi、node-pty、sherpa-onnx、系统扩展，重编成本与维护风险远大于 proot 方案。
- 代价：proot 逐 syscall 追踪有性能损耗、启动慢。现有 DSH Go 用 `boot-cache.mjs`（预加载 fs 缓存）
  等办法缓解；本设计保留优化空间（§9.7）。

### 2.3 exec 限制（Android 10+）与两条合规路线

- 实测 DSH Go `targetSdkVersion=28`：在 Android 10+ 的老 target 应用上，系统仍允许从 App 私有目录
  `exec` 自己解出的 ELF（这是 Termux 系应用的通行做法）。
- 若坚持 `targetSdk 34`（商店要求 / 新 API），则**必须**把可执行文件放到 `nativeLibraryDir`
  （APK `lib/arm64-v8a/lib*.so`，`android:extractNativeLibs="true"`，运行时 `chmod 755` 后 exec）。
  该目录 SELinux 标签允许执行。
- 两条路线都要在 §9.1 明确取舍；**同一个 payload 设计要同时兼容**（可执行文件与 rootfs 分开安装）。

### 2.4 16 KB 页大小（Android 15+）【待验证，发布阻断项】

实测 ELF `LOAD` 段偏移（`readelf -lW`）：

| 文件 | 第 2 个 LOAD 偏移 | 16 KB 对齐 |
|---|---|---|
| `pty.node` | `0xcba8` | ✗ |
| `proot`（DSH Go 自带） | `0x38b00` | ✗ |
| `system.node` | `0xfdd8` | ✗ |
| `koffi.node` | `0x123820` | ✗ |
| `sharp.node` | `0x20000` | ✓ |
| `node` 本体（/opt/node） | `0x624c450`（`p_align=0x10000`） | ✓ |

含义：16 KB 页内核上，`mmap` 段偏移非页对齐可能失败（Android 原生链接器有硬性 16 KB 对齐检查；
glibc 动态加载路径也受内核页大小影响）。**如果这些文件在 16 KB 设备上加载失败，payload 需按
`elfPageSize` 提供两个变体**，宿主用 `getpagesize()`（`android.system.Os.sysconf(SC_PAGESIZE)`）
选择。manifest 已预留 `runtime.elfPageSize` 与 `compatibility.pageSizes` 字段（见示例 JSON）。

验证方法（每次构建跑）：

```bash
# 对 payload 里每个 ELF 检查所有 LOAD 段偏移是否 16K 对齐
for f in $(find rootfs -type f -perm -u+x -exec sh -c 'head -c4 "$1" | grep -q ELF' _ {} \; -print); do
  readelf -lW "$f" 2>/dev/null | awk -v f="$f" '/LOAD/ && $2 ~ /^0x/ {o=strtonum($2); if (o % 16384) print "MISALIGNED 16K", f, $2}'
done
```

### 2.5 存储预算（估算，方法见 §11.1）

| 项 | 完整通道 | 精简通道（去掉 LibreOffice WASM） |
|---|---|---|
| 下载体积 | ≈ 320 MB（±15%） | ≈ 265 MB |
| 安装后 payload | ≈ 870 MB | ≈ 720 MB |
| 安装峰值额外占用 | ≈ 1.3 GB（下载卷 + staging 解压） | ≈ 1.1 GB |
| 建议最低可用空间 | **2.5 GB** | 2.0 GB |
| 运行数据 | 起步 +20 MB，插件/附件按需增长（本机观测可到 600 MB+） | 同左 |

---

## 3. 目标架构

### 3.1 组件图

```
┌──────────────────────────── APK（宿主外壳，目标 < 8 MB） ────────────────────────────┐
│  UI 层：原生界面（task-12）或 WebView（复用 site/downloads/dsh.html）+ DSHNative 桥   │
│  ─────────────────────────────────────────────────────────────────────────────────   │
│  RuntimeManager（Kotlin）                                                          │
│    ├─ PayloadClient   下载/分卷/续传/manifest 签名校验                              │
│    ├─ Installer        校验→staging 解压→原子切换→回滚                              │
│    ├─ LaunchSpec       proot 命令行/env/端口/token 组装                             │
│    ├─ RuntimeService   前台服务：起 proot、健康检查、日志、生命周期                   │
│    └─ DataStore        版本指针、安装状态机、错误码、诊断日志（不含密钥）              │
│  ─────────────────────────────────────────────────────────────────────────────────   │
│  assets/proot, assets/loader, assets/loader32（随 APK，约 270 KB）                   │
└────────────────────────────────────────────────────────────────────────────────────┘
                                      │ 首次启动
                                      ▼
   files/runtime/versions/<version>/  ← payload（下载解压）
     rootfs/             Ubuntu 24.04 最小化 rootfs（glibc、bash、coreutils、ca-certificates…）
     rootfs/opt/node/    Node ≥ 24.9（官方 linux-arm64 tarball，校验后放入）
     rootfs/opt/dsh/     @deepseek-ai/dsh 及依赖（npm ci --omit=dev，package-lock 固定）
     rootfs/root/.dsh/   出厂 profile 模板（web / sdk 最小配置）
   files/dsh-home/      运行数据（= DSH_HOME，会话/配置/密钥/插件），升级不覆盖
   files/runtime/current → versions/<version>（文本指针，原子写）
```

### 3.2 职责边界

| 层 | 负责 | 不负责 |
|---|---|---|
| APK 外壳 | 下载、校验、安装、回滚、启动、前台服务、端口/token、UI、Key 的 Android Keystore 存储 | 不包含任何 Node/DSH 代码 |
| payload | Node 运行时、DSH 及其依赖、rootfs 基础系统、出厂 profile 模板 | 不含用户 Key、不含会话数据 |
| 数据区 `files/dsh-home` | 用户会话、模型配置、插件安装、附件、日志 | 不随运行时更新被替换；卸载 App 时一并删除 |

### 3.3 三种启动面（同一 payload，宿主按需选择）

| 模式 | 命令（rootfs 内） | 用途 | 就绪判据 |
|---|---|---|---|
| A. Web GUI | `dsh web --no-open`（端口/打印行为以 `dsh web --help` 为准） | 复用现有网页界面，WebView 加载 loopback URL | stdout 出现 `dsh web: <token 化 URL>` |
| B. SDK stdio | `dsh --profile sdk`（stdio JSON-RPC，task-11 负责协议闭环） | 原生 UI 直接驱动，无 WebView、无端口 | `initialize` 应答 |
| C. 一次性任务 | `dsh headless "<task>"` | 自动化/诊断 | 进程退出码 + stdout |

默认：完整宿主走 B（体验最好、无 loopback 风险）；A 作为兼容/调试通道保留，C 用于安装后冒烟。

---

## 4. Payload 规范

### 4.1 payload 内容树（安装后）

```
versions/<runtimeVersion>/
├── payload.json               # manifest 的副本（含签名与 treeDigest），离线可查
├── rootfs/                    # Linux 用户态根，proot -r 指向它
│   ├── bin/ etc/ usr/ lib/ …  # Ubuntu 24.04 minbase（含 ca-certificates、tzdata）
│   ├── opt/node/              # Node ≥ 24.9 官方 linux-arm64（含 LICENSE）
│   ├── opt/dsh/               # node_modules/@deepseek-ai/dsh + 依赖（package-lock 固定）
│   ├── root/.dsh-profiles/    # 出厂 profile 模板（web / sdk），首启复制到 DSH_HOME
│   └── root/.dsh/             # 空，仅目录骨架（真实数据在外层 DSH_HOME）
├── LICENSES/                  # 逐组件许可原文 + 来源清单（§13.2）
├── SOURCE-OFFER.txt           # GPL/LGPL 组件的源码获取方式
└── STAMP.json                 # 构建信息：commit、构建脚本版本、生成时间、sha256 树摘要
```

### 4.2 manifest 字段契约

以 `runtime-manifest.example.json` 为准，字段分五组：

- `schemaVersion / product / manifestId / generatedAt`：版本与唯一性；
- `runtime`：`version`（payload 版本，独立于 App 版本）、`dshVersion`、`nodeVersion`、
  `rootfsId`、`abi`、`elfPageSize`、`entrypoints`；
- `channels[]`：`full` / `slim`，各自 `parts[]`（url、size、sha256、offset）、`totalCompressedBytes`、
  `uncompressedBytes`、`files`/`dirs`；
- `install`：`installDir`、`requiredFreeBytes`、`tarSafety`（白名单上限）、`steps`；
- `integrity`：`manifestSha256`、`signature{algo,keyId,sig}`、`treeDigest`、`licenses[]`、`source{}`；
- `compatibility`：`minAndroidSdk`、`pageSizes`、`abis`、`blockedDevices[]`、`smokeTest`。

**硬规则**

1. `runtime.version` 用语义化版本，且随**任何** payload 内容变化递增；宿主只在
   `manifestId` 或 `version` 变化时下载。
2. `abi` 与 `elfPageSize` 必须与设备匹配，否则不显示"安装"按钮，只显示原因。
3. `parts[].offset` 必须首尾相接、总和等于 `totalCompressedBytes`，任何缝隙/重叠都判 manifest 非法。
4. 宿主内置**固定的 manifest 公钥**（按 `keyId` 支持轮换，见 §5.1），不接受运行时更换的信任根。

### 4.3 通道策略

- `full`：带 LibreOffice WASM（文档转换工具可用），推荐默认。
- `slim`：去掉 `@deepseek-ai/libreoffice-kit-wasm`（145 MB）及其直接调用方；**必须实测**
  不装该包时 DSH 能启动、`dsh-office` 相关工具降级为"不支持"而不是崩溃。裁剪清单由构建脚本
  产出，不许手工删文件。
- 首版只出 `arm64-v8a`；`armeabi-v7a` 在第二阶段（需 32 位 node/proot/rootfs 与对应原生模块）。

### 4.4 构建流水线（离线可复现）

1. 固定基础镜像：Ubuntu 24.04 minbase（记录镜像 digest），`apt-get --download-only` 安装
   `ca-certificates tzdata bash coreutils libstdc++6 libgcc-s1` 等最小集合；
2. Node：官方 `node-v24.x.y-linux-arm64.tar.xz`，校验官方 `SHASUMS256.txt`；
3. DSH：`npm ci --omit=dev` + 固定 `package-lock.json`（与线上 `@deepseek-ai/dsh@0.2.2-rc.1` 一致），
   禁止 `latest`/无锁安装；构建机与目标 Node 同大版本；
4. 出厂 profile：从 `dsh --profile web` 的最小 `cordis.yml/cordis.patch.yml/package.json` 复制，
   不含任何用户凭据；
5. 生成 `LICENSES/`（逐包 `license` 原文 + SPDX 清单）、`SOURCE-OFFER.txt`、`STAMP.json`；
6. 生成 gzip 分卷 + SHA-256 + Ed25519 签名 + manifest（脚本与产物一起归档，便于审计）。

---

## 5. 分发与下载

### 5.1 信任链

```
APK 内置公钥（Ed25519, keyId=dsh-runtime-2026）
   └─ 校验 manifest.sig（对 canonical JSON 的签名，排除 signature 字段自身）
        └─ 校验每个 part 的 sha256 + size
             └─ 校验解压后 treeDigest（文件清单+哈希，可选全量/抽样）
```

- 公钥**硬编码**在 APK，支持 `keyId` 列表轮换（新旧并存，按 manifest.keyId 选）。
- manifest 从**固定白名单域名**取：`https://<官方域名>/dsh/runtime/<channel>/manifest.json`，
  只允许 HTTPS，禁止 3xx 跳到白名单外域名，禁止 `http://`；镜像域名列表也硬编码。
- manifest 本身另带 `manifestSha256`（由签名私钥签发时一并给出）；宿主先算哈希再验签，避免解析器差异攻击。

### 5.2 分卷与续传

- 卷大小 32 MiB（首卷可 16 MiB 以便快速校验失败）；`parts[].url` 可为同一文件的 Range 请求或
  独立分卷文件；**优先独立分卷文件**（CDN 对 Range 支持不一致时更稳）。
- 2 路并发；每卷落盘后立即算 SHA-256，不匹配则只重下该卷（指数退避，最多 3 次），
  连续失败切镜像。
- 续传元数据存 `files/runtime/download-<version>.json`（已完成的卷、临时文件名、manifestId），
  进程被杀后从该文件恢复；`ETag`/`Last-Modified` 变化则整包重下。
- 下载期间持有 `WAKE_LOCK`（仅短时）与前台服务通知（进度、可暂停/取消）。
- 只在 Wi-Fi 下自动开始；移动网络弹一次确认（默认"仅 Wi-Fi"）；省电模式下暂停。

### 5.3 镜像与降级

- 主站 + 至少 1 个只读镜像（不同 CDN/域名），按 manifest 顺序串行尝试；镜像不可用时退回主站。
- 全部失败：保留断点，给出"稍后重试 / 换网络 / 离线导入"三个出口。

### 5.4 离线导入（旁路，必须同一套校验）

- 界面提供"从本地文件安装"：用户选择 `runtime-<version>-<abi>.dshpkg`（= 多卷 zip 或 tar 容器）。
- **不降低安全标准**：导入包必须含 `manifest.json` + `manifest.sig`，走与在线完全相同的验签/哈希/
  解包检查；仅跳过下载。适用于无稳定网络/他人代下的场景。
- 离线包的 manifest 版本可以低于线上最新，但必须 ≥ 宿主兼容的最低版本（§8.1）。

### 5.5 网络与权限

需要的 Manifest 权限：`INTERNET`、`ACCESS_NETWORK_STATE`、`FOREGROUND_SERVICE`、
`FOREGROUND_SERVICE_DATA_SYNC`（API 34+）、`POST_NOTIFICATIONS`（API 33+，可拒绝，拒绝时用应用内进度）、
`WAKE_LOCK`。**不需要**存储写权限（只用 App 私有目录），**不需要** `REQUEST_INSTALL_PACKAGES`
（不装 APK，只装数据）。

---

## 6. 校验与解包（安装器最需要防御的部分）

### 6.1 完整性

```
下载 → 逐卷 sha256 比对 → 按 offset 顺序拼接到 staging/.download.tar.gz → 整包 sha256 比对
    → 验 manifest 签名 → 读 tar 索引（先只读不写）→ 逐条安全检查 → 解压到 staging/root/
    → 校验文件数/总字节/权限位 → 生成 treeDigest → 与 manifest 比对 → fsync → 原子 rename
```

- SHA-256 边下边算（`MessageDigest` 流式），大包不额外读盘。
- 解压前先用 tar 索引做"预检"（只读 header），不通过直接拒绝，**不产生任何写盘副作用**。
- `treeDigest` 建议只对 `rootfs/opt/**`、`rootfs/bin/**`、`payload.json`、`STAMP.json` 关键路径做
  全量哈希（≈450 MB 读一次，安装时一次性成本），再对一个 `files.list` 做整体 sha256。

### 6.2 tar 安全白名单（必须实现，缺一不可）

拒绝规则（任一命中即整包失败）：

| 规则 | 原因 |
|---|---|
| 绝对路径、`..` 组件、`//`、NUL | 路径穿越 |
| 符号链接 / 硬链接（首版全部拒绝） | 防止指向 rootfs 外或覆盖宿主文件；proot 的 `--link2symlink` 不需要 payload 里带链接 |
| 设备节点、FIFO、socket、setuid/setgid/sticky 位 | 提权/越权 |
| 条目类型不是普通文件/目录 | 同上 |
| 单文件 > 512 MiB、总量 > 1.5 GiB、条目数 > 30,000 | zip-bomb / 磁盘打满 |
| 解压后可用空间 < `requiredFreeBytes` | 避免解压到一半磁盘满 |
| 权限位 > `0755`（目录/文件统一归一化） | 不保留意外权限 |
| 文件名非 UTF-8 / 含控制字符 | 展示与 fs 行为不一致 |

实现建议：Java 侧用自写 tar header parser（GNU/ustar 两种格式），或先 `gzip` 解出 tar 再顺序解析；
**不要**用 `TarArchiveInputStream` 直接解到目标目录（它默认不拦链接/路径穿越，必须先校验后落地）。

### 6.3 原子安装

```
target  = files/runtime/versions/<version>/
staging = files/runtime/.staging-<version>-<random>/

1. 清空历史 .staging-*（仅启动时，防止上次崩溃残留）
2. mkdir staging；解压 → staging/root；全部校验通过
3. 写 staging/root/payload.json（manifest + 实际文件树摘要）
4. syncfs / fsync 所有已写文件（Java: FileOutputStream.getFD().sync() 逐个大文件；
   或最后用一次 `Os.sync()` 通过 JNI 调用，见 §9.1 路线 A 的 native 调用）
5. rename(staging/root, target)（同一文件系统内原子）
6. 原子写 files/runtime/current.tmp → rename 为 current（内容：版本字符串）
7. 异步清理超出 N-1 的旧版本与下载分卷
```

- `current` 用**文本文件**而不是目录符号链接（Android 对 App 私有目录内 symlink 可用，但文件更直观、
  跨进程读取简单）；启动时读它决定版本。
- 目录布局与文件数限制见 §11.2。

### 6.4 失败处理与重试

| 阶段 | 失败动作 |
|---|---|
| 下载 | 保留已完成卷，重试 3 次后切镜像；用户取消则保留断点 |
| 校验 | 删除损坏卷/整包，重新下载该卷；manifest 验签失败**不重试**（可能被中间人/配置错误），直接报错并提示更新 App |
| 解包预检 | 删除 staging，报 `E_ARCHIVE_UNSAFE`，不重试 |
| 解压中 | 删除 staging，释放空间，报 `E_INSTALL_IO` |
| 切换 | 保留旧 current，报错；下次启动仍可用旧版本 |
| 冒烟（§9.6） | 自动回滚到 previous（若有）并提示"已回退上一版" |

---

## 7. 私有目录与安装状态机

### 7.1 目录布局（`Context.getFilesDir()` 之下）

```
files/
├── runtime/
│   ├── current                      # 文本：当前版本号
│   ├── previous                     # 文本：上一版（回滚用）
│   ├── download-<version>.json      # 断点元数据
│   ├── versions/<version>/           # 已安装 payload
│   ├── .staging-*/                  # 临时（启动时清理）
│   └── logs/install-*.log           # 安装日志（脱敏）
├── dsh-home/                        # DSH_HOME（数据）
│   ├── sessions/  profiles/  skills/  attachments/  storages/  logs/
└── no_backup/                       # 用户 Key 加密文件等（allowBackup=false 或排除）
```

### 7.2 安装状态机

```
NEW ──► CHECK_SPACE ──► DOWNLOADING ──► VERIFYING ──► EXTRACTING ──► SMOKE ──► READY
 │            │              │              │              │           │
 │            └──────────────┴──────────────┴──────────────┴───────────┴──► FAILED(errorCode, retryable)
 │                                                                          │
 └──────────────────────────── 用户重试 ◄────────────────────────────────────┘
READY ──(新版本)──► UPDATING（复用 DOWNLOADING…）──► READY(new)
READY ──(启动失败)──► ROLLED_BACK(previous) ──► READY(previous)
```

状态持久化：`files/runtime/state.json`（状态、版本、错误码、进度、时间戳），App 冷启动先恢复
状态再决定 UI（不信任内存状态）。**任何状态下都允许"重装/修复"**（删除 current → 走 NEW 流程，
数据区保留）。

### 7.3 首启流程（用户视角，≤ 3 步）

1. 欢迎页 → 点"准备引擎"：检查网络/空间 → 显示下载体积与渠道（完整/精简）。
2. 下载 + 校验 + 解压：一个进度页（百分比、当前阶段、可暂停/取消、可后台）。
3. 冒烟通过 → 进入聊天；失败 → 一屏人话说明（错误码 + 重试/换网络/离线导入/反馈）。

---

## 8. 更新与回滚

### 8.1 版本规则

- App 版本（`versionName`）与 payload 版本（`runtime.version`）独立；App 内置
  `minRuntimeVersion`（低于它必须升级 App 才能读新格式）。
- 宿主启动时（前台、Wi-Fi、电量 > 20%）静默拉 manifest，仅当 `runtime.version` 更新时提示；
  不在用户聊天中强制更新。
- 系统通知"引擎更新已就绪，下次启动生效"：新旧版本并存，切换只在 App 未运行时做（避免热替换
  正在使用的文件）。

### 8.2 升级流程

```
拉取 manifest → 校验签名 → 若 current == target 则结束
→ 后台下载/校验/解压到 staging → 冒烟（在 staging 上起一次 SDK initialize + 退出）
→ 原子切 current → 保留 previous → 清理 N-2
```

- 升级前数据快照：`dsh-home` 中的 `sessions/` 生成 zip 到 `files/backups/sessions-<ts>.zip`
  （仅当版本迁移声明 `dataMigration.mayWrite` 为 true 时；见 manifest `migration`）。
- 升级不迁移 `profiles/*/node_modules`（插件依赖）；插件在运行时由 DSH 自身安装，Node 大版本变化
  可能导致原生插件不兼容——manifest 需声明 `migration.nodeMajorChanged`，提示用户可能需要重装插件。

### 8.3 回滚

- 触发：启动冒烟失败、连续 N 次启动崩溃、用户手动"回退到上一版"。
- 动作：`current = previous` → 冒烟 → 成功则保留两个版本并提示；失败则保留诊断并建议重装。
- **数据降级风险**：新版本 DSH 可能已把会话格式升级（实测 DSH 带
  `dsh-session-format-v0..v4` 系列升级包）。回滚前用 §8.2 的快照恢复 `sessions/`；
  若快照不存在，回滚只保证引擎可用、不保证旧版能读新格式会话（提示"旧版可能读不到最近的会话"）。
  manifest 的 `migration.dataCompatibleWithPrevious` 明确声明是否允许自动回滚。

### 8.4 删除 / 释放空间

- "清除引擎"：删除 `versions/` 与 current，保留 `dsh-home`（用户可在设置里选择"同时清除数据"）。
- "清理旧版本"：删除 previous 之外的所有版本 + 下载分卷 + staging。
- 目标：安装后占用 ≤ 1.9 GB；卸载 App 时全部随私有目录删除（不写 /sdcard）。

---

## 9. proot loader 与启动契约

### 9.1 loader 放置（二选一，实现时用构建开关切换）

**路线 A：`targetSdkVersion 28` + assets → files（与 DSH Go 相同，已验证可行）**

```
assets/proot, assets/loader, assets/loader32
  └─(首启或升级时)→ files/bin/proot, files/bin/loader  （chmod 0755）
exec: files/bin/proot --link2symlink --kill-on-exit …
```

- 优点：改动最小、与现有 DSH Go 行为一致、payload 不需要放进 APK；
- 缺点：Play 商店不收（targetSdk 过期）、部分新系统对老 target 有兼容警告；
- 注意：`loader` 的默认路径是 Termux 的 `/data/data/com.termux/files/usr/libexec/proot/loader`，
  **必须用 `PROOT_LOADER` 环境变量指向 `files/bin/loader`**（我们实测 DSH Go 的 proot 内含该字符串，
  说明它也是靠环境变量/同目录查找解决）。

**路线 B：`targetSdk 34+` + 可执行文件放 `nativeLibraryDir`**

```
APK lib/arm64-v8a/libproot.so       ← 实为 proot ELF，命名 .so
APK lib/arm64-v8a/libproot_loader.so
android:extractNativeLibs="true"
exec: <nativeLibraryDir>/libproot.so …
```

- 优点：可满足新 targetSdk 与商店要求（若未来上架）；
- 缺点：ELF 需 16 KB 对齐（见 §2.4）、需重命名打包、`exec` 仍受 SELinux/厂商限制，需真机验证；
- 要求：APK 内 lib 目录名与 ABI 对应，`ApplicationInfo.nativeLibraryDir` 路径每次安装可能变化，
  启动时动态解析。

> 两条路线共用同一 payload（rootfs 里的东西不需要可执行权限，只有 proot/loader 需要）。
> **决策建议**：v1 用路线 A 快速发布侧载版；路线 B 作为"新 targetSdk 迁移"预研。

### 9.2 proot 命令行模板

```bash
export PROOT_TMP_DIR="$FILES/runtime/tmp"          # 可写、勿放 /tmp（Android 无全局 /tmp）
export PROOT_LOADER="$BIN/loader"
export PROOT_NO_SECCOMP=1                           # 兼容部分设备的 seccomp；失败再尝试去掉

exec "$BIN/proot" \
  --link2symlink \
  --kill-on-exit \
  -0 \
  -r "$ROOTFS" \
  -b /dev -b /proc -b /sys \
  -b "$ROOTFS/tmp:/tmp" \
  -b "$FILES/dsh-home:/root/.dsh" \
  -b "$SDCARD:/sdcard" \
  -w /root \
  /usr/bin/env -i \
    HOME=/root \
    PATH=/opt/node/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin \
    LANG=zh_CN.UTF-8 \
    LC_ALL=zh_CN.UTF-8 \
    TZ=Asia/Shanghai \
    TERM=dumb \
    DSH_HOME=/root/.dsh \
    TMPDIR=/tmp \
    NO_COLOR=1 \
  /opt/node/bin/node /opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js web --no-open
```

要点：

- `--link2symlink`：rootfs 内的硬链接（apt/dpkg 产生的）在 Android 私有目录可用；
- `--kill-on-exit`：宿主进程死亡时 proot 及其子进程退出，避免僵尸引擎（DSH Go 也这样做）；
- `-0`（`--root-id`）：容器内 uid=0，避免权限问题；**不是**真 root，Android 侧仍是 App uid；
- `-b /dev -b /proc -b /sys`：必须绑定，否则 Node 起不来（`/proc` 缺失尤其致命）；
- `-b "$FILES/dsh-home:/root/.dsh"`：把数据区从 payload 中分离，升级不丢数据；
- `-b "$SDCARD:/sdcard"`：可选（用户文件访问）；首版可只读或先不绑，降低权限面；
- `PROOT_NO_SECCOMP=1`：部分 ROM 的 seccomp 会杀 proot 的 ptrace，先开；若更慢/异常再关；
- `TERM=dumb`：避免 DSH 输出 ANSI 控制符污染就绪行解析。

### 9.3 启动参数与就绪探测（模式 A：Web GUI）

- 端口：优先固定 `3080`；被占用则用 `0`（系统分配）并以 URL 行为准。
- 就绪判据：读 stdout，匹配 `^dsh web: (https?://\S+)$`（实测该行包含 token；
  URL 中 token 位置以实际输出为准，宿主解析整个 URL，不拼接）。
- 超时：冷启动首次 ≤ 120 s（proot + 首次 profile 初始化），后续 ≤ 60 s；超时杀进程树并报
  `E_ENGINE_TIMEOUT`，附最后 200 行日志。
- 进程守护：每 15 s 请求一次 `HEAD <origin>/`（带 token），连续 3 次失败且进程存在 → 判定假死，
  杀掉重启（最多 1 次，再次失败报错）。
- WebView：`loadUrl(token 化 URL)`；只放行该 origin，`setAllowFileAccess(false)`、
  `setAllowContentAccess(false)`、`setAllowUniversalAccessFromFileURLs(false)`、
  `setDomStorageEnabled(true)`（DSH Web 需要 localStorage）；release 关闭调试。

### 9.4 启动参数（模式 B：SDK stdio）

- `dsh --profile sdk`，由宿主通过 `Process` 的 stdin/stdout 做 JSON-RPC（framing 见 task-11）。
- 优点：无端口/token/WebView 攻击面，原生 UI 直接渲染；缺点是必须实现协议层与事件投影。
- 首版宿主建议：**B 为主**，A 为兜底（"用浏览器打开"场景）。
- stdio 进程同样由 `RuntimeService` 持有；标准错误单独重定向到日志文件（含敏感信息需脱敏）。

### 9.5 环境与系统服务

- DNS：rootfs 内 `/etc/resolv.conf` 由 payload 固定为公共 DNS 或由宿主在启动前写入当前网络 DNS
  （DSH Go 已有 `dns.mjs`/`proot-dns.mjs` 处理，说明这是已知坑）；不依赖 Android 的 NSS。
- 时间：rootfs 不跑 NTP；直接用系统时间（proot 透传），TLS 校验依赖系统时间正确。
- CA：payload 内置 `ca-certificates`，避免依赖 Android 系统证书库路径差异。
- 输出编码：固定 `LANG=zh_CN.UTF-8` + `LC_ALL`，否则中文/文件名乱码。
- `/tmp`：绑定到 rootfs 内的 tmp 目录（App 私有），避免 Android 根目录只读。

### 9.6 冒烟测试（安装/升级后、切 current 前）

在 staging 上依次执行，全部通过才切换：

```bash
node --version                          # 期望 >= 24.9
node -e "console.log('ok')"             # 动态链接 + 基本执行
node /opt/dsh/.../bin.js --help >/dev/null   # JS 依赖树可加载（不启动服务，注意用不 boot 的入口）
# 可选：dsh --profile sdk 发 initialize，5s 内应答（task-11 提供最小客户端）
```

- 若 `dsh --version` / `--help` 存在启动副作用（实测本机未运行以避免起进程），改用
  `node -e "require?"` 级检查 + 实际首次启动观察；**冒烟命令必须是幂等、无网络、5–10 s 内结束的**。
- 记录每步耗时到安装日志，供性能回归。

### 9.7 性能预期与优化

- proot 逐 syscall 开销：首启明显慢（本机 DSH Go 用 `boot-cache.mjs` 在启动期缓存 `fs.realpath/lstat/
  package.json` 读取，证明启动期 fs 探测是主要瓶颈）；预计冷启动 30–90 s（设备而异）【待验证】。
- 优化顺序：① 预置 profile（省掉首次 npm 安装）；② 启动期 fs 缓存（可复用 DSH Go 思路，重写为
  宿主无关的 `--import` 预加载模块）；③ 减少插件自动加载；④ 视情况开"direct 引擎"（DSH Go 已有
  非 proot 直跑模式，但依赖 rootfs 绑定到同一物理路径，风险高，二期再评估）。
- 内存：Node + DSH 常驻预计 250–500 MB【待验证】；低内存设备（< 4 GB）需在设置里提示，
  并在 `onTrimMemory` 时考虑停止引擎。

---

## 10. 前台服务与进程生命周期

### 10.1 Service 定义（API 34+ 必填类型）

```xml
<service
    android:name=".runtime.RuntimeService"
    android:exported="false"
    android:foregroundServiceType="dataSync" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.WAKE_LOCK" />
```

- `dataSync` 类型用于下载/安装（长任务）；**引擎常驻**是否用 `dataSync` 依 Play 政策（`dataSync` 有
  6 小时/24 小时累计限制，Android 15 起更严格）。侧载版不受 Play 限制，但仍建议：
  - 下载/安装：`dataSync`；
  - 引擎常驻：只在实际有会话/生成时启动，空闲 10 分钟自动停（降低耗电与 OEM 杀进程概率）；
  - 若需长连接，评估 `specialUse`（需声明 subtype 与用途，Play 审核更严）。
- 通知：低优先级渠道（`IMPORTANCE_LOW`），显示"DSH 引擎运行中 / 正在准备引擎 xx%"；可"停止"。
- `startForeground()` 必须在 5 s 内调用；服务 `onStartCommand` 返回 `START_NOT_STICKY`（由宿主 UI
  在前台时重新拉起，避免无 UI 时后台自启耗电）。

### 10.2 进程树与清理

```
App 进程 (uid=app)
└─ proot（--kill-on-exit）
   └─ node …/bin.js web|sdk
      └─ 子进程（bash、插件子进程…）
```

- 停止：向 proot 发 `SIGTERM` → 等 8 s → `SIGKILL` 整个进程组（`Process.destroyForcibly()` 对 proot；
  Android 侧无 setsid，proot 的 `--kill-on-exit` 负责连带清理）。
- App 进程被杀：`--kill-on-exit` 保证 proot 退出，不会留孤儿；下次启动检测 `port`/PID 文件残留并清理。
- 引擎崩溃：记录退出码与最后日志；自动重启 1 次（仅当用户正在等待回复时），否则报错让用户重试。
- 监听 `onTrimMemory`/`onLowMemory`：级别高时提示或停止引擎。
- 设备重启后不自启（无 `BOOT_COMPLETED`），符合"打开 App 才用"的产品定位。

### 10.3 后台与 OEM 差异

- 不主动请求"忽略电池优化"；首次启动引擎失败时引导用户在系统设置里允许后台运行（可跳转
  `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 但要解释后果）。
- OEM（MIUI/ColorOS/EMUI 等）会杀后台：策略是"前台对话时保持前台服务 + 通知"，并把长时间
  生成放前台；失败可恢复（DSH 会话是持久化的，重连后继续）。

---

## 11. 存储与数据管理

### 11.1 预算计算方法

```
下载体积 ≈ gzip(rootfs基础) + gzip(node) + gzip(dsh依赖)
         ≈ 0.09 GB + 0.046 GB + 0.17 GB ≈ 0.31 GB（完整通道）
安装体积 = rootfs基础(约0.30 GB) + node(0.137) + dsh依赖(0.396) + 模板/许可 ≈ 0.85 GB
峰值额外 = 下载分卷(0.31) + staging 解压(0.85) ≈ 1.16 GB（安装完成前旧版本仍占用时更高）
```

- 参数来源：§1.1 实测；rootfs 基础体积按 Ubuntu 24.04 minbase 估算（压缩 90–110 MB、解压 280–320 MB），
  **实际以构建产物为准**；构建脚本必须输出真实数字回填 manifest，禁止手写。
- 安装前检查：`StatFs(filesDir).availableBytes >= max(requiredFreeBytes, 2.5 GB)`；不足时给出
  "需要约 x GB，当前 y GB"以及"清理缓存/精简通道"选项。

### 11.2 数据安全与导出

- 所有数据在 App 私有目录；`android:allowBackup="false"`（或排除 `no_backup/`），防止云备份带走
  Key 与会话。
- 用户 Key 不落 `dsh-home` 明文：走 Android Keystore（AES-GCM，密钥不可导出），宿主启动引擎时
  通过环境变量/一次性文件（rootfs 内 `0600`，读完即删）注入；网页版桥接契约里的 `dsh.key`
  仅在 WebView 模式使用（与 BRIEF.md 一致）。
- 导出：会话导出为 Markdown/JSON（复用 DSH 自带 `dsh-session-log-export`），写到
  `MediaStore.Downloads` 或 SAF；导出内容不含 Key。
- 清理：设置里"清除缓存/清除旧版本/清除全部数据"，每项都写清楚会删什么。

---

## 12. 兼容性矩阵与阻断条件

### 12.1 矩阵

| 项 | 支持 | 说明 |
|---|---|---|
| Android | 8.0 (API 26) – 16 (API 36)【待验证】 | DSH Go 实测 minSdk 24；本宿主建议 26，24–25 不承诺 |
| ABI | `arm64-v8a` | 首版唯一；32 位二期 |
| 页大小 | 4 KB（首版）；16 KB【待验证】 | §2.4；不通过则按页大小出变体 |
| 内存 | ≥ 4 GB 推荐 | 3 GB 可跑但插件受限 |
| 存储 | 安装时 ≥ 2.5 GB 可用 | 精简通道 2.0 GB |
| 网络 | HTTPS | 明文站点不支持（manifest 下载固定 HTTPS） |

### 12.2 启动自检（每次启动前，失败即阻断并说明原因）

1. ABI 匹配（`Build.SUPPORTED_ABIS` 包含 `arm64-v8a`）；
2. 页大小匹配（`Os.sysconf(OsConstants._SC_PAGESIZE)` 与 payload `elfPageSize` 一致）；
3. Android 版本 ≥ `minAndroidSdk`；
4. `versions/<current>` 存在且 `STAMP.json` 可读；
5. 可用空间 ≥ 200 MB（运行）与 ≥ 1 GB（更新）；
6. 设备不在 `blockedDevices`（manifest 可下发已知不兼容机型，例如特定 ROM 的 ptrace 限制）。

### 12.3 错误码（用户可见文案 + 可重试）

| code | 文案（人话） | 可重试 |
|---|---|---|
| `E_SPACE` | 空间不够，需要约 2.5 GB，先清理一下 | 是 |
| `E_NET` | 网络断了或太慢，换个网络再试 | 是 |
| `E_NET_TLS` | 安全连接失败，检查系统时间或换网络 | 是 |
| `E_MANIFEST_SIG` | 引擎包的签名校验没通过，为安全已停止安装；请更新 App 后重试 | 否 |
| `E_PART_HASH` | 下载的文件损坏，正在重新下载 | 自动 |
| `E_ARCHIVE_UNSAFE` | 引擎包结构异常，已拒绝安装 | 否 |
| `E_INSTALL_IO` | 写入失败，可能是空间或系统限制 | 是 |
| `E_SMOKE` | 引擎自检未通过，已回退上一版 | 视回滚结果 |
| `E_ENGINE_TIMEOUT` | 引擎启动超时，可重试或反馈日志 | 是 |
| `E_ABI` | 这台手机的架构暂不支持 | 否 |
| `E_PAGE` | 这台手机的页大小暂不支持，等 16 KB 版本 | 否 |
| `E_BLOCKED_DEVICE` | 这个机型已知有兼容问题，查看说明 | 否 |

---

## 13. 许可、来源与分发合规

### 13.1 组件许可（按实测 package.json 与许可目录）

| 组件 | 许可 | 分发义务摘要 |
|---|---|---|
| Node.js 24.x | MIT | 随附 LICENSE（payload 内 `/opt/node/LICENSE`，实测 157,609 B） |
| `@deepseek-ai/dsh` 0.2.2-rc.1 及多数 `dsh-*` 子包 | MIT | 保留版权与许可声明；不得用作者名义背书 |
| `sharp` / `@img/sharp-*` | Apache-2.0 | 随附 LICENSE + NOTICE |
| `sherpa-onnx-linux-arm64` | Apache-2.0 | 随附 LICENSE + NOTICE；模型文件另算 |
| `@koromix/koffi-linux-arm64` | MIT | 随附 LICENSE |
| `@deepseek-ai/libreoffice-kit-wasm` | MPL-2.0（内含 LibreOffice 相关资产，`licenses/` 308 KB） | MPL 要求：修改过的源文件需公开；未修改的二进制随附许可与来源；完整通道必须带 `licenses/` 原文 |
| proot（Termux 构建） | **GPL-2.0-or-later** | 分发二进制必须提供对应源码（或书面要约/下载地址）；不得只给二进制 |
| `loader`（proot 组件） | 同 proot | 同上 |
| `libtalloc.so.2`（若沿用） | LGPL-3.0 | 动态链接 + 源码/替换方式说明 |
| `libandroid-shmem`（若沿用） | MIT | 随附 LICENSE |
| Ubuntu 24.04 rootfs | 混合（GPL/LGPL/MIT/BSD/…） | 保留 `/usr/share/doc/*/copyright`，提供源镜像与版本信息；不含 non-free |
| 字体（Noto/思源） | OFL-1.1 | 随附 OFL 原文 |

### 13.2 payload 内必须携带

```
LICENSES/
├── INDEX.json            # 组件 → SPDX → 许可原文路径 → 来源 URL → sha256
├── Node-MIT.txt
├── dsh-MIT.txt
├── sharp-Apache-2.0.txt
├── libreoffice-kit-wasm-MPL-2.0.txt
└── …
SOURCE-OFFER.txt          # proot(GPLv2)/talloc(LGPLv3) 的源码获取方式（URL + 版本 + 校验和）
```

- 构建脚本自动生成 `INDEX.json`（从每个包的 `package.json.license` + `LICENSE*` 文件收集），
  缺许可文件的包**直接构建失败**，不许人工放行。
- 不内置任何第三方未确认来源的二进制（尤其不要从别人的 APK 里抽 proot/node/rootfs 直接用；
  要么用官方/发行版构建，要么自建并记录来源与许可）。

### 13.3 不要做的事

- 不内置任何 API Key、账号 cookie、用户数据；不内置第三方商标素材。
- 不把 DSH 改名为别名或二次打包收费（BRIEF.md 硬约束）；署名统一
  `DSH 1.0.0 · 爱偷懒的端`，页脚版权行 `© 2026 爱偷懒的端 · 免费使用，勿改名冒用、勿二次打包收费`。
- 不冒充官方（DeepSeek）发行版；README/关于页写明"第三方打包，非官方客户端"。

### 13.4 分发渠道

- **不上 Google Play**：下载可执行运行时违反 Device and Network Abuse；且路线 A 的 `targetSdk 28`
  已不符合 Play 目标要求。
- 走官网/自建下载页侧载，提供 SHA-256 与签名公钥；与现有 DSH 1.x APK 一致。
- 若未来必须上架：需改为"运行时代码随 APK/Play Asset Delivery 分发"（体积与审核都受约束），
  或做"云引擎 + 薄客户端"——均非本设计范围，需重新评审。

---

## 14. 安全设计

1. **下载**：只连白名单 HTTPS 域名；证书校验用系统信任库；manifest 签名（Ed25519）与公钥硬编码；
   不做"忽略证书错误/信任用户 CA"。
2. **解包**：§6.2 白名单；拒绝链接与设备节点；解压前做空间与条目数检查；解包目标为 staging。
3. **权限**：私有目录仅 App uid 可读写；`allowBackup=false`；Key 用 Keystore；不在日志打印
   Authorization/Key/token。
4. **本地服务**：只绑 `127.0.0.1`；URL 携带进程 token；WebView 只允许同一 origin，禁 file:// 与
   跨源访问；关闭 `addJavascriptInterface` 给不可信页面（只在自己的页面注入桥）。
5. **stdio 模式**：不用回环端口，攻击面最小；stdin/stdout 只由宿主进程读写。
6. **完整性**：安装后写 `STAMP.json`；每次启动校验 `current` 与 `payload.json` 一致；
   关键文件（proot、node、dsh bin）可选校验哈希（约 130 MB 读取，冷启动一次即可，后续缓存 mtime/size）。
7. **供应链**：构建固定 commit/tag、锁文件、下载校验上游 checksum；发布产物签名，build log 归档。
8. **隐私**：DSH 的遥测默认关闭（`settings` 里显式开关）；诊断包脱敏后才可导出。

---

## 15. 诊断与可观测性

- 安装日志：`files/runtime/logs/install-<ts>.log`，记录阶段、耗时、字节数、镜像、错误码；
  不记录 URL 中的 token、不记录 Key。
- 启动日志：proot stdout/stderr 重定向到 `logs/engine-<ts>.log`，保留最近 3 个、单文件 ≤ 2 MB。
- 诊断导出：`dsh-diagnostics-<ts>.zip`（设备信息、版本、安装状态、最近日志尾部、错误码），
  导出前做脱敏（路径中的用户名、token、Key 模式串）。
- 指标（本地，不上传）：安装成功率、首启耗时、启动成功率、崩溃次数、存储占用。

---

## 16. 实施计划与验收

### 16.1 里程碑

| 阶段 | 内容 | 验收 |
|---|---|---|
| P0 | manifest 定稿 + 下载器 + 校验 + 解包安全 + 原子安装（先手动导入 zip） | 注入损坏卷/恶意 tar 均被拒；安装可重复、可中断续传 |
| P1 | proot 启动 + RuntimeService + 就绪探测（模式 A） | 真机冷启动进入 Web GUI；杀 App 后无孤儿进程 |
| P2 | 模式 B（SDK stdio）+ 原生 UI 接线（与 task-12 对接） | 收发一条真实消息；审批/提问闭环（与 task-11 联调） |
| P3 | 更新/回滚/数据快照 + 精简通道 + 离线导入 | 升级失败自动回滚；回滚后旧版可启动 |
| P4 | 16 KB 页、Android 15/16、OEM 兼容、性能与耗电 | 兼容矩阵全绿或明确阻断提示 |

### 16.2 验收清单（逐条打勾）

- [ ] APK < 8 MB，`assets/` 只含 proot/loader（约 270 KB）与 UI，无 Node/DSH 代码；
- [ ] 首启下载 → 校验 → 解压 → 冒烟 → 进入界面，全程可暂停/续传/取消；
- [ ] 断网、慢网、空间不足、把手机杀掉重开，均有对应状态恢复与可读提示；
- [ ] 任意一卷 sha256 错误 → 只重下该卷；manifest 签名错误 → 停止且不重试；
- [ ] 恶意 tar（`../`、绝对路径、符号链接、设备节点、超大文件）全部拒绝；
- [ ] 安装过程中杀掉 App → 重启后清理 staging，current 仍指向可用版本；
- [ ] 引擎崩溃 → 前台服务能重启一次；App 进程被杀 → proot 不残留；
- [ ] 升级 → 数据不丢（会话、设置、插件目录）；升级失败 → 一键回滚且旧版可启动；
- [ ] 16 KB 页设备上：能启动则通过，不能则显示 `E_PAGE` 并说明；
- [ ] `LICENSES/` 与 `SOURCE-OFFER.txt` 完整，构建脚本可复现（同输入同哈希）；
- [ ] 诊断导出不含 Key/token；`allowBackup=false`；
- [ ] 页面/界面署名 `DSH 1.0.0 · 爱偷懒的端`，不冒充官方。

---

## 17. 未验证清单（真机/后续必须确认）

1. 16 KB 页设备上 `.node`/proot/loader 是否可加载（§2.4）——最高优先级阻断项。
2. Android 15/16 对 `targetSdk 28` 老应用的 exec 行为是否仍放行；路线 B 在真机上能否 exec
   `nativeLibraryDir` 里的重命名 ELF。
3. seccomp 差异：`PROOT_NO_SECCOMP=1` 是否在所有目标 ROM 都需要。
4. Node 24 在 proot(glibc 2.39 + Android 内核) 下对 `clone3`/`io_uring` 等 syscall 的兼容性。
5. 各 OEM 后台存活率与前台服务限制的实际表现。
6. 冷启动耗时与内存占用的真机分布（用于定 `E_ENGINE_TIMEOUT` 阈值）。
7. `dsh web` 的准确 flag 名（`--no-open`/端口/token 打印）需用 `dsh web --help` 核对后写死；
   本文按本机 `dsh-web-app` 源码中的 `printUrl`/`openBrowser`/`publicUrl` 行为推断。
8. 精简通道去掉 LibreOffice WASM 后，DSH 启动与办公工具降级是否优雅（需跑完整插件矩阵）。
9. SDK stdio 协议的完整方法集与 approval/question 帧（task-11 交付后回填本文 §9.4）。
10. 插件在 Node 大版本升级后的原生模块兼容策略（是否需要"重装插件"提示）。

---

## 附录 A：目录与进程速查

```
files/runtime/current                 # 文本：版本号
files/runtime/previous                # 文本：上一版
files/runtime/versions/<ver>/rootfs   # proot -r 的目标
files/runtime/versions/<ver>/payload.json
files/runtime/logs/install-<ts>.log
files/dsh-home/                       # 绑定到容器 /root/.dsh
files/bin/proot, files/bin/loader     # 路线 A；路线 B 在 nativeLibraryDir
```

```bash
# 路线 A 的完整启动（宿主拼接后 exec）
PROOT_TMP_DIR=$FILES/runtime/tmp PROOT_LOADER=$FILES/bin/loader PROOT_NO_SECCOMP=1 \
$FILES/bin/proot --link2symlink --kill-on-exit -0 \
  -r $FILES/runtime/versions/$V/rootfs \
  -b /dev -b /proc -b /sys -b $FILES/runtime/versions/$V/rootfs/tmp:/tmp \
  -b $FILES/dsh-home:/root/.dsh -w /root \
  /usr/bin/env -i HOME=/root PATH=/opt/node/bin:/usr/bin:/bin LANG=zh_CN.UTF-8 \
    DSH_HOME=/root/.dsh TMPDIR=/tmp TERM=dumb \
  /opt/node/bin/node /opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js web --no-open
```

## 附录 B：payload 校验参考脚本（python3，安装器可移植的判定逻辑）

```python
#!/usr/bin/env python3
"""离线校验 DSH runtime payload（feature 等价于宿主 Installer 的校验阶段）。"""
import hashlib, json, os, sys, tarfile

MAX_FILE = 512 * 1024 * 1024
MAX_TOTAL = 1536 * 1024 * 1024
MAX_ENTRIES = 30000
ALLOWED_PREFIX = ("rootfs/", "LICENSES/", "payload.json", "STAMP.json", "SOURCE-OFFER.txt")

def sha256_file(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

def safe_name(name):
    if not name or name.startswith("/") or "\x00" in name:
        return False
    parts = name.split("/")
    return all(p not in ("", ".", "..") for p in parts)

def check_tar(path):
    total = entries = 0
    with tarfile.open(path, "r:gz") as tf:
        for m in tf:
            entries += 1
            if entries > MAX_ENTRIES:
                raise SystemExit(f"E_ARCHIVE_UNSAFE: 条目数超限 {entries}")
            if not safe_name(m.name):
                raise SystemExit(f"E_ARCHIVE_UNSAFE: 非法路径 {m.name!r}")
            if m.issym() or m.islnk():
                raise SystemExit(f"E_ARCHIVE_UNSAFE: 拒绝链接 {m.name}")
            if not (m.isdir() or m.isreg()):
                raise SystemExit(f"E_ARCHIVE_UNSAFE: 拒绝特殊条目 {m.name}")
            if m.isreg():
                if m.size > MAX_FILE:
                    raise SystemExit(f"E_ARCHIVE_UNSAFE: 单文件过大 {m.name}")
                total += m.size
                if total > MAX_TOTAL:
                    raise SystemExit("E_ARCHIVE_UNSAFE: 总解压体积超限")
            if not m.name.startswith(ALLOWED_PREFIX):
                raise SystemExit(f"E_ARCHIVE_UNSAFE: 白名单外路径 {m.name}")
            if (m.mode & 0o7000) or (m.mode & 0o022):
                raise SystemExit(f"E_ARCHIVE_UNSAFE: 可疑权限 {oct(m.mode)} {m.name}")
    return entries, total

def main(manifest_path, parts_dir):
    m = json.load(open(manifest_path, encoding="utf-8"))
    ch = next(c for c in m["channels"] if c["id"] == m["defaultChannel"])
    assert sum(p["size"] for p in ch["parts"]) == ch["totalCompressedBytes"], "卷大小与总和一致"
    for p in ch["parts"]:
        f = os.path.join(parts_dir, os.path.basename(p["url"]))
        got = sha256_file(f)
        if got != p["sha256"]:
            raise SystemExit(f"E_PART_HASH: {f}")
    joined = os.path.join(parts_dir, ".joined.tar.gz")
    with open(joined, "wb") as out:
        for p in ch["parts"]:
            with open(os.path.join(parts_dir, os.path.basename(p["url"])), "rb") as f:
                for chunk in iter(lambda: f.read(1 << 20), b""):
                    out.write(chunk)
    print("joined sha256:", sha256_file(joined))
    print("tar entries/bytes:", check_tar(joined))
    print("OK: 所有校验通过")

if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
```

## 附录 C：本机实测命令（复现口径）

```bash
node -v; /opt/node/bin/node -v
du -sh /opt/dsh /opt/dsh/node_modules /opt/node
find /opt/dsh/node_modules -type f | wc -l
find /opt/dsh/node_modules -name '*.node'
du -sh /opt/dsh/node_modules/@deepseek-ai/* | sort -rh | head
gzip -1 -c /opt/node/bin/node | wc -c                    # 48,264,856
du -sh /opt/dsh/node_modules/@deepseek-ai/libreoffice-kit-wasm
tar -cf - -C /opt/dsh/node_modules @deepseek-ai/dsh @deepseek-ai/dsh-agent \
    @deepseek-ai/dsh-web-frontend | gzip -1 | wc -c      # 1,807,099 / raw 5,771,850
tar -cf - -C /opt/dsh/node_modules/@deepseek-ai/libreoffice-kit-wasm assets | gzip -1 | wc -c
readelf -lW /opt/dsh/node_modules/node-pty/prebuilds/linux-arm64/pty.node
aapt2 dump badging /sdcard/Download/DSH-Go/Tdsh-0.4.9.36.apk | head
unzip -l /sdcard/Download/DSH-Go/Tdsh-0.4.9.36.apk | grep -E 'assets/(proot|loader|loader32|libs)'
```

## 附录 D：与 task-11 / task-12 的接口约定

- 与 **task-11（SDK stdio）**：`RuntimeService` 暴露
  `RuntimeSession open(profile="sdk") → {stdin, stdout, stderr, pid}`；本设计只负责进程与监管，
  协议 framing/JSON-RPC 方法集由 task-11 定稿后回填 §9.4。
- 与 **task-12（原生 UI）**：宿主 UI 通过 `RuntimeManager` 的状态机拿
  `InstallState(phase, progress, errorCode)` 与 `EngineState(state, endpoint)`；UI 不直接碰文件系统。
- 与**现有 WebView 外壳**（`site/downloads/dsh.html` + `DSHNative` 桥，BRIEF.md）：本宿主若保留
  WebView 模式，桥接接口需按 BRIEF 契约实现 `version/loadKey/saveKey/copy/share/speak/stopSpeak/toast`，
  其中 Key 的存取改走 Keystore；引擎地址换成本地 loopback token URL。
```
