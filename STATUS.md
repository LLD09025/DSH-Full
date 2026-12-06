# DSH 独立宿主 · 当前真实状态（2026-12-05）

> 这不是发布说明。它是给用户和后续开发看的进度台账，只记录已验证的事实和明确的缺口。

## 一句话

**已经从「跳转壳」换成「自己的 App + 自己的 DSH 运行时」：独立 profile 里真实跑通了一轮模型对话，Android 宿主骨架、运行时安装器、proot 启动链、Host API 双通道都有代码和测试。**

**但它还不是可安装的完整版**：运行时 payload（rootfs + Node + DSH）尚未制作成可下载包，Android 端还没有把 Host API 接进 UI，也没有真机跑通过。

## 已验证（有命令/测试证据）

| 能力 | 证据 |
|---|---|
| 独立 DSH profile 真实对话 | `dsh-full/profile/smoke-chat.mjs`：全新临时 `DSH_HOME` + `--profile dsh-full`，`initialize` → `session/query` → 助手回复 `OK` → `turn/end completed` → `shutdown` 退出 0 |
| 同进程 Host API 第二通道 | `dsh-full/profile/smoke.mjs`：`host/1` 握手、`host/hello`、`lifecycle/status`、`fs/list` 全部真实成功，capabilities 9 |
| 不依赖 DSH Go | profile 由 `dsh-base + dsh-sdk-app + local-dsh-full-host` 组成；临时 home；无 `dshgo://`、无 `com.dshmobile` |
| SDK 协议客户端（Java） | 49 项 fixture 测试：initialize、assistant/message 取文本、turn/end、approval/request、user-question/ask、错误、断帧、shutdown、fail-closed |
| 宿主状态机 + 前台服务 | 六态 `not-installed→installing→stopped→starting→ready/error`；通知、start/stop 广播；JVM 测试 |
| 运行时安装器 | 133 项测试：manifest 校验、逐文件 size/sha256、treeDigest、路径/符号链接拒绝、current/previous 原子指针、激活失败与目标冲突均不改 current、回滚、崩溃清理；联网 manifest 无公钥一律拒绝 |
| proot 启动计划 | 24 项测试：读 current→rootfs+payload.json、manifest entrypoint 精确命令、`--link2symlink --kill-on-exit -0 -r`、/dev /proc /sys /tmp /root/.dsh /root/workspace 绑定、PROOT_LOADER/TMP_DIR/NO_SECCOMP、`--profile dsh-full` 强制 |
| Android 可执行的 proot | 从本机 DSH Go 安装包提取的 `assets/proot` 实测可运行：bionic（`/system/bin/linker64`）、**16 KB 页对齐**、版本 5.1.107.95；需 `libtalloc.so.2` |

## 缺口（按必须完成的顺序）

1. **Runtime payload**：精简 Ubuntu rootfs（ubuntu-base 级别，约 30–50 MB）+ Node 24（约 48 MB 压缩）+ DSH 子集（去掉 web-frontend / inspector / libreoffice）+ proot/loader/libtalloc。目标 < 150 MB 开发态，正式版约 265–320 MB。
2. **APK 内可执行文件**：proot/loader 必须走 `nativeLibraryDir`（targetSdk 34 唯一路线），已验证 proot 是 16 KB 对齐的 bionic 二进制。
3. **Android Host API 客户端**：读 `files/dsh-home/host-handshake.json`，连 127.0.0.1 TCP，token 认证（task-19）。
4. **原生 UI**：会话、模型与 Key、文件、终端、插件、技能、团队、自动化（task-20）。当前只有一个状态/聊天骨架页。
5. **凭据录入**：App 内填 API Key 并写入自己的 `DSH_HOME/.credentials.yaml`；现在 smoke 是复制已有凭据，生产必须由用户输入。
6. **真机验证**：装 APK → 安装 payload → 启动引擎 → 真实对话 → 工具审批 → 文件/终端 → 插件。
7. **签名与合规**：非 debug 签名；proot（GPL-2.0-or-later）、talloc（LGPL-3.0）、Node（MIT）、DSH（MIT）的 LICENSES + SOURCE-OFFER。

## 明确不做 / 不承诺

- 不再把「跳转 DSH Go」当功能交付。
- 不再用 debug APK 当完整版。
- 不在未跑通真机前发布「独立完整版」。
- 不从网络下载来源不明的可执行文件；proot 等第三方组件的来源与许可必须写进 NOTICE。

## 复现命令

```sh
# 双通道（无需凭据）
cd dsh-full/profile && node smoke.mjs

# 真实对话（需要本机已有 managed credential）
cd dsh-full/profile && DSH_CRED_SRC=/root/.dsh/.credentials.yaml node smoke-chat.mjs

# Android 宿主全部测试 + 构建
cd dsh-full/app && bash test.sh && bash build.sh
```
