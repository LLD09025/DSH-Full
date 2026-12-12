# DSH 完整版 · 自带引擎的 Android AI 智能体

[![License: MIT](https://img.shields.io/badge/License-MIT-7FA8FF.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Android-7.0%2B-4FD1C5.svg)](#安装)
[![Release](https://img.shields.io/github/v/release/LLD09025/DSH-Full?color=7FA8FF)](https://github.com/LLD09025/DSH-Full/releases)

> 把 DeepSeek Harness 装进手机：**APK 自带 Node + DSH 引擎**，装完就能跑，不依赖其它 App、不跳转。
> 原生对话界面 + 内置完整工作台（上游 Web UI，离线本地）。

**作者：爱偷懒的端**

---

## 它是什么

- **自带引擎**：约 99 MB APK，内含精简 Ubuntu 基础层 + Node 24 + DSH 0.2.2 + 完整 Web 界面
- **原生界面**：对话、会话、设置都是 Android 原生；配色参考开源项目 dsh-Go（MIT，作者 CikeSeven）
- **完整工作台**：内置上游 DSH 的 Web UI，模型、渠道、API Key、插件市场、技能、定时任务、权限预设都在里面，**完全本地 127.0.0.1，不联网、不跳转**
- **后台保活**：前台服务 + 唤醒锁 + 忽略电池优化 + 开机自启
- **中转站支持**：任意 OpenAI 兼容渠道，自动识别可用模型

## 安装

到 [Releases](https://github.com/LLD09025/DSH-Full/releases) 下载 APK 安装。

首次打开会解包运行时（实测十几秒到一分钟，有进度条），然后：

1. 填一次 API Key（工作台 → 模型）
2. 回对话页发消息

## 界面

| 位置 | 内容 |
|---|---|
| 对话 | 原生气泡、附件、权限胶囊、长按复制/重发、回到底部 |
| 会话 | 会话列表、新建、搜索 |
| 工作台 | 上游完整 Web UI（全部设置都在这里），左上角 ← 返回 |
| 设置 | 引擎启停、运行时安装/修复、权限、工作区、日志、更新、关于 |

## 架构

```
Android App（Java 原生）
├── SDK 通道  ←stdio JSON-RPC→  dsh --profile dsh-full（proot 内）
├── Host 通道 ←TCP 127.0.0.1→   local-dsh-full-host 插件
├── 工作台    ←HTTP 127.0.0.1→  dsh web（上游 Web UI）
└── 手机操控  ←TCP 127.0.0.1→   无障碍服务
```

运行时在 App 私有目录，用打包进 `nativeLibraryDir` 的 proot + bionic loader 启动。

## 目录

| 路径 | 内容 |
|---|---|
| `app/` | Android 宿主（无 Gradle，aapt2/javac/d8 手工构建） |
| `host-plugin/` | 运行时内 `host/1` 本机 API 插件（Cordis） |
| `profile/` | `dsh-full` profile 与冒烟脚本 |
| `docs/` | 架构、运行时、Host API、教程、功能状态 |
| `runtime/` | payload 扫描/校验/打包工具 |
| `scripts/` | 真机日志读取、payload 导入门禁 |

## 构建

```sh
cd app && bash test.sh && bash build.sh   # 需要 Android build-tools + JDK
```

运行时 payload（约 98 MB）不在仓库内，生成方式见 `runtime/out/dev/`。

## 踩过的坑

- **targetSdk 必须是 28**：Android 10+ 禁止高 targetSdk 应用执行私有目录二进制
- **proot 走 nativeLibraryDir**，依赖库从 assets 释放
- **profile 要播种**：proot 把宿主 `dsh-home` 绑到 `/root/.dsh`，会盖住包内 profile
- **软链接两阶段物化**，否则 `/lib`、`/bin` 缺文件
- **guest 要有 `/etc/resolv.conf`**，否则 HTTPS 全部失败（表现为 llm/retry）
- **`dsh web` 不接受 `--patch`**，自定义渠道必须写进 profile 的 patch 层
- **patch 层里的 `[]` 必须先剥掉**再合并，否则上游拒绝启动
- **目录选择器**要用应用内浏览后端，Android 没有系统目录对话框

## 致谢与许可

- 引擎：[DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness)（MIT）
- 界面配色参考：[dsh-Go](https://github.com/ccch1mneyyy/dsh-Go)（MIT / AGPL，作者 CikeSeven），仅参考配色与布局，未复制其代码
- 本仓库代码：MIT，作者 **爱偷懒的端**
- 打包的第三方组件（Node、proot、talloc、Ubuntu base 等）见 `THIRD-PARTY.md`

如果这个项目对你有用，点个 ⭐ 就是最好的支持。
