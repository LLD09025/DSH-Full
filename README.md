# DSH 完整版 · 自带引擎的 Android AI 智能体

[![License: MIT](https://img.shields.io/badge/License-MIT-8b7cff.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Android-7.0%2B-4fd1c5.svg)](#安装)
[![Release](https://img.shields.io/github/v/release/LLD09025/DSH-Full?color=8b7cff)](https://github.com/LLD09025/DSH-Full-Android/releases)
[![Stars](https://img.shields.io/github/stars/LLD09025/DSH-Full?color=4fd1c5)](https://github.com/LLD09025/DSH-Full-Android/stargazers)

> 一个**不依赖其它 App** 的 DSH 手机客户端：安装包自带 Node + DSH 引擎，在手机上直接跑智能体。
> 原生 Android 界面，无 WebView、无跳转、不借用别人的壳。

作者：**爱偷懒的端** · 基于开源项目 [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness)（MIT）

> 本仓库只做 **Android 宿主层**（界面、进程、安装器、Host 插件）；引擎本身是上游开源包
> `@deepseek-ai/dsh`（当前打包 0.2.2-rc.1），版权归 DeepSeek 团队，遵循 MIT。

---

## 为什么做这个

市面上多数「AI 手机客户端」是网页套壳：能力受限于别人的服务器，插件、文件、终端都摸不到。
这个项目把**完整运行时**塞进安装包，在手机本地起一个真引擎，所以能：

- 读写工作区文件、执行终端命令
- 装插件、看技能、用斜杠命令
- 通过无障碍服务**操控手机**（读屏、点击、输入）
- 换任意 OpenAI 兼容中转站，自动识别可用模型

## 安装

从 [Releases](https://github.com/LLD09025/DSH-Full-Android/releases) 下载最新 APK（约 79 MB），直接安装。

首次打开会自动解包内置运行时（约 3 分钟，通知栏有进度），然后：

1. 设置 →「模型与 API Key」
2. 选「DeepSeek 官方」或「中转站」，粘一次 Key
3. 回工作台点「启动引擎」→ 到「对话」页发消息

> 没有 Key 时不会假装能用，会明确告诉你缺什么。

## 能做什么

| 能力 | 说明 |
|---|---|
| 对话 | 流式回复、图片（png/jpeg/webp/gif）、文本文件、审批卡片、提问卡片 |
| 会话 | 新建、切换、搜索 |
| 模型 | DeepSeek 官方 / 任意 OpenAI 兼容中转站，自动识别模型列表 |
| 文件 | 浏览、读、写、重命名、删除 |
| 终端 | 一次性命令执行（非交互式 PTY） |
| 插件 | 列表、启停、bundle 安装/卸载 |
| 技能 / 工具 / 命令 | 真实注册表，命令点一下填进输入框 |
| 手机操控 | 无障碍读屏、点击、输入、返回 |
| 权限 | 完全权限（自动执行）/ 部分权限（逐次审批） |
| 工作区 | 可切换、可新建子目录 |
| 自启动 | 进 App 自动启动引擎、开机自启、前台服务常驻 |
| 诊断 | 引擎状态、脱敏摘要、崩溃日志、Key 自检 |

## 架构

```
Android App (Java, 原生)
├── SDK 通道  ←stdio JSON-RPC→  dsh --profile dsh-full  (proot 内)
├── Host 通道 ←TCP 127.0.0.1→   local-dsh-full-host 插件
└── 手机操控  ←TCP 127.0.0.1→   无障碍服务
```

运行时在 App 私有目录，通过打包进 `nativeLibraryDir` 的 proot + bionic loader 启动，
rootfs 是精简 Ubuntu 基础层 + Node 24 + DSH。

## 目录

| 路径 | 内容 |
|---|---|
| `app/` | Android 宿主（无 Gradle，aapt2/javac/d8 手工构建） |
| `host-plugin/` | 运行时内的 `host/1` 本机 API 插件（Cordis） |
| `profile/` | 独立 `dsh-full` profile 与双通道冒烟脚本 |
| `docs/` | 架构、运行时安装器、Host API、教程、功能状态 |
| `runtime/` | payload 扫描/校验/打包工具 |
| `scripts/` | 真机日志读取、payload 导入门禁 |

## 构建

需要 Android SDK build-tools（aapt2/d8/zipalign/apksigner）与 JDK。

```sh
cd app && bash test.sh && bash build.sh
```

运行时 payload（约 79 MB）**不在仓库里**，需自行生成：

```sh
cd runtime/out/dev
node build-dev-payload.mjs     # 需要本机 /opt/node 与 /opt/dsh
node finalize-dev-payload.mjs  # 裁剪 + 逐文件校验清单 + 打包
cp dsh-runtime-dev-unsigned.tar.gz ../../../app/assets/payload/dsh-runtime.tar.gz
```

## 踩过的坑（都写在 docs 里）

- **targetSdk 必须是 28**：Android 10+ 禁止 targetSdk ≥ 29 的应用执行私有目录里的二进制
- **proot 走 nativeLibraryDir**：`libdsh_proot.so` / `libdsh_loader.so`，依赖库从 assets 释放
- **profile 要播种**：proot 把宿主 `dsh-home` 绑到 `/root/.dsh`，会盖住包内 profile
- **软链接两阶段物化**：先文件链接、再目录链接，否则 `/lib`、`/bin` 会缺文件
- **cwd 用 guest 路径**：`/root/workspace`，不是手机宿主机路径

## 路线图

- [x] 内置运行时 + 原生界面
- [x] 中转站与模型自动识别
- [x] 图片/文件发送、权限两档、工作区切换
- [ ] 交互式终端（PTY）
- [ ] 智能体团队、自动化定时
- [ ] 语音输入

## 贡献

欢迎提 [Issue](https://github.com/LLD09025/DSH-Full-Android/issues) 和 PR。
提 issue 前请看 [SECURITY.md](SECURITY.md)，**不要贴 API Key**。

如果这个项目对你有用，点个 ⭐ Star 就是最好的支持。

## 许可

本仓库代码 MIT。安装包内第三方组件见 [app/assets/COMPONENTS.md](app/assets/COMPONENTS.md)，
GPL/LGPL 组件的源码提供声明见 [app/assets/SOURCE-OFFER.md](app/assets/SOURCE-OFFER.md)。
图标素材：Wikimedia Commons `Cute girl`（CC0 1.0）。
