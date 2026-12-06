# DSH 独立宿主 · 上下文快照（供续接，2026-12-05）

## 用户目标（最终）

让「DSH」成为一个**自己的 App**，所有功能在它自己身上实现：不跳转 DSH Go，不靠 WebView，不用 `dshgo://`。作者署名：爱偷懒的端。此前交付的跳转壳版本（dsh-apk 1.0–1.3）已被用户明确否决。

## 目录

| 路径 | 内容 |
|---|---|
| `dsh-full/app/` | Android 原生宿主（com.aifenduan.dshfull，0.1.0） |
| `dsh-full/profile/` | 独立 `dsh-full` DSH profile + 双通道 smoke |
| `dsh-full/host-plugin/` | `local-dsh-full-host` 插件（host/1 TCP JSON-RPC，token 认证） |
| `dsh-full/runtime/` | payload 扫描/校验/打包工具 + `out/dev` 开发态 payload |
| `dsh-full/docs/` | 架构、运行时安装器、Host API 通道文档 |
| `dsh-full/STATUS.md` | 真实状态台账（对外口径以此为准） |
| `dsh-full-probe/` | SDK 协议探针（真实帧、PROTOCOL.md） |
| `dsh-apk/`、`site/` | 旧跳转壳与已上线 1.3.0（**不要再用它冒充完整版**） |

## 已验证事实（有命令证据）

- **独立 profile 双通道**：`cd dsh-full/profile && node smoke.mjs` → SDK initialize + host/1 hello/status/fs/list + shutdown exit 0。
- **独立 profile 真实对话**：`DSH_CRED_SRC=/root/.dsh/.credentials.yaml node smoke-chat.mjs` → 助手回复 `OK`、`turn/end completed`。
- **协议细节**：助手文本取 `session.event` 的 `assistant/message → data.message.content[].text`；完成看 `turn/end` + `session/wait`；`session.query.completed` 只给 slash 命令；`initialize` 必填 provider/model/cwd；approval 只接受 `allowed-once|rejected|cancelled`；user-question 每个 id 恰好一次。
- **Android 宿主**：`cd dsh-full/app && bash test.sh && bash build.sh` → 251 项通过，97 KB debug APK，原生 Activity，无 WebView / 无 DSH Go 引用。
- **运行时安装器**：manifest 校验、逐文件 sha256、treeDigest、路径/符号链接拒绝、current/previous 原子指针、激活失败不改 current、回滚、崩溃清理；联网 manifest 无公钥一律拒绝。
- **proot 启动链**：`ProotLaunchPlan` 读 current→rootfs+payload.json，强制 manifest entrypoint 且含 `--profile dsh-full`；proot/loader 走 `nativeLibraryDir`（targetSdk 34 唯一路线）。
- **Android 可用 proot**：从 `Tdsh-0.4.9.36.apk` 提取 `assets/proot`(247408B)、`assets/loader`(18136B)、`assets/libs/libtalloc.so.2`；bionic（`/system/bin/linker64`）、16 KB 页对齐、实测 `--version` = 5.1.107.95。GPL-2.0-or-later / LGPL-3.0，分发需 LICENSES + SOURCE-OFFER。
- **Host API**：`host/hello`、lifecycle/status、fs list/read/write（根白名单+只读策略+符号链接防护）、session list/search、models list、diagnostics（脱敏）；缺服务返回 structured UNAVAILABLE。

## 缺口（按顺序，未完成前不得发布）

1. **payload 缺 glibc rootfs**：`runtime/out/dev/stage/rootfs` 只有 `opt/root/tmp/checksums`，缺 `/lib /usr /bin /etc`；`ldd /opt/node/bin/node` 需要 `ld-linux-aarch64.so.1 + libc/libm/libpthread/libdl/librt/libgcc_s/libstdc++`。需补最小 Ubuntu 基础层或用 ldd 提取子集，并在 proot 内验证 `node --version`。
2. **首次运行向导**（task-22，local-kit）：App 内选包安装（走 RuntimeInstaller）+ 填 provider/model/API Key 写 `files/dsh-home/.credentials.yaml`（0600）+ 测试连接 + 首次引导。
3. **真机验证**：装 APK → 导入 payload → 启动引擎 → SDK 真实对话 → 工具审批 → 文件读写；卸载 DSH Go 后仍可用。
4. **正式签名 + 许可清单**（Node MIT / DSH MIT / proot GPL-2.0 / talloc LGPL-3.0 / 其余见 runtime-host.md §13）。
5. **Host/1 能力扩容**：会话增删切换、模型选择/Key 写入、文件重命名删除、终端、插件、技能、团队、自动化——当前页面显示 unavailable，不伪造。

## 硬约束

- 不发布 debug APK，不把骨架叫「完整版」。
- 不跳转 DSH Go、不嵌 WebView、不读 DSH Go 数据/令牌。
- 不下载来源不明的可执行文件；第三方组件写清来源与许可。
- 所有测试串行跑（并行会因共享 build/test-classes 目录互相删除而假失败）。
- 对外口径只引用 `dsh-full/STATUS.md` 的已验证事实。

## 复现命令

```sh
cd dsh-full/profile && node smoke.mjs
cd dsh-full/profile && DSH_CRED_SRC=/root/.dsh/.credentials.yaml node smoke-chat.mjs
cd dsh-full/app && bash test.sh && bash build.sh
cd dsh-full/host-plugin && node --test test/host.test.mjs
cd dsh-full/runtime && node test-runtime.mjs
```

## 团队

- local-kit：Android 宿主 UI / 首次向导
- v11-web：payload / rootfs / profile
- apk-builder：Host API 客户端（已完成）
- 任务板：task-19/20/21 完成，task-22 进行中
