# DSH 完整版（独立 Android 宿主）

一个**不依赖其它 App** 的 DSH 手机客户端：安装包内自带 Node + DSH 运行时，用 proot 在 App 私有目录里跑引擎，界面是原生 Android（无 WebView、无深链跳转）。

作者：爱偷懒的端 · 基于 DSH（MIT）开源运行时

## 这是什么

- **自带引擎**：安装包 79 MB，含精简 Ubuntu 基础层 + Node 24 + DSH 0.2.2-rc.1 + `dsh-full` profile
- **原生界面**：对话气泡、审批卡片、会话、模型、文件、终端、插件、技能、工具与命令、手机操控
- **中转站支持**：任意 OpenAI 兼容渠道（baseURL + 模型 + Key），可自动识别可用模型
- **权限两档**：完全权限（工具自动执行）/ 部分权限（逐次审批）
- **自启动**：进 App 自动启动引擎、开机自启、前台服务常驻

## 目录

| 路径 | 内容 |
|---|---|
| `app/` | Android 宿主（Java，无 Gradle，用 aapt2/javac/d8 手工构建） |
| `host-plugin/` | 在运行时内提供 `host/1` 本机 API 的 Cordis 插件 |
| `profile/` | 独立 `dsh-full` DSH profile 与双通道冒烟脚本 |
| `docs/` | 架构、运行时、Host API、教程、功能状态 |
| `scripts/` | 真机日志读取、payload 导入门禁 |

## 构建

需要 Android SDK build-tools（aapt2/d8/zipalign/apksigner）与 JDK。

```sh
cd app && bash test.sh && bash build.sh
```

注意：**运行时 payload（约 79 MB）不在此仓库**，需另行生成：

```sh
# 从本机已安装的 Node/DSH 生成精简 payload
cd runtime/out/dev && node build-dev-payload.mjs   # 需要 /opt/node 与 /opt/dsh
node finalize-dev-payload.mjs                      # 裁剪 + 校验清单 + 打包
cp dsh-runtime-dev-unsigned.tar.gz ../../../app/assets/payload/dsh-runtime.tar.gz
```

## 技术要点（踩过的坑，写在文档里）

- **targetSdk 必须是 28**：Android 10+ 禁止 targetSdk ≥ 29 的 App 执行私有目录里的二进制，而运行时 node 就在私有目录
- **proot 用 nativeLibraryDir**：`libdsh_proot.so` / `libdsh_loader.so`，依赖 `libtalloc`、`libandroid-shmem` 由 assets 释放
- **profile 要播种**：proot 把宿主 `dsh-home` 绑到 `/root/.dsh`，会盖住包内 profile，首次启动必须先把包内 `.dsh` 复制到宿主
- **软链接两阶段物化**：tar 里的链接不落盘，先物化文件链接再复制目录链接，否则 `/lib`、`/bin` 会缺文件
- **cwd 必须用 guest 路径**：`/root/workspace`，不能用手机宿主机路径

详见 `docs/`。

## 许可

MIT（本仓库代码）。打包进安装包的第三方组件见 `app/assets/licenses/COMPONENTS.md`：
Node.js（MIT）、DSH（MIT）、proot（GPL-2.0-or-later）、talloc（LGPL-3.0-or-later）、
libandroid-shmem（BSD-2-Clause）、Ubuntu base 各包。源码提供声明见 `app/assets/licenses/SOURCE-OFFER.md`。

图标素材：Wikimedia Commons `Cute girl`（CC0 1.0 公有领域）。
