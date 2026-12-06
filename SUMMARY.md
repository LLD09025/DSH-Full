# DSH 完整版 · 当前交付说明

## 交付物

| 文件 | 说明 |
|---|---|
| `dsh-full/app/DSH-Full-0.11.0-debug.apk` | 79 MB，内置运行时（Node + DSH + profile），装上即用 |
| 手机同一份 | `/sdcard/Download/dsh-full/DSH-Full-0.11.0-debug.apk` |
| 网站 | https://lld09025.github.io/apps/dsh.html → Release `apk-dsh-0.11.0` |
| 教程 | `docs/TUTORIAL.md` / 手机同目录 `DSH-完整版教程.md` |
| 功能状态 | `docs/FEATURE-STATUS.md` / 手机同目录 `DSH-功能状态.md` |

## 产品事实

- 包名 `com.aifenduan.dshfull`，原生 Android，无 WebView，无 `dshgo://`，不依赖 DSH Go
- 自带引擎：APK 里 79 MB 运行时（Ubuntu 基础层 + Node 24 + DSH 0.2.2-rc.1 + dsh-full profile）
- 首次打开自动后台解包（前台服务 + 通知进度，可退出 App），原子安装、失败不改当前版本、可回滚
- 作者署名：爱偷懒的端；上游 MIT 许可与 NOTICE 保留

## 已验证的能力（真机前）

- 独立 profile：SDK `initialize`、真实对话回 `OK`、`session/wait` 完成
- Host 双通道：`host/1` 握手、会话新建、文件读写改删、插件列表、技能、工具、斜杠命令、凭据状态
- 手机操控：无障碍服务 + 本机 TCP 通道（读屏/点击/输入/返回）
- Android 侧：359 项 JVM 测试全过（协议帧、安装器、状态机、Host 客户端、页面参数）

## 未验证 / 未完成

- **真机整链未走过**（装包 → 解包 → 填 Key → 对话），需要用户在手机上点一次安装
- 智能体团队、自动化定时：上游包存在，服务未注册，页面显示不可用
- 终端非 PTY；语音输入未接
- debug 签名；第三方许可清单（proot GPL 等）未打进 APK

## 下一步（按价值排序）

1. 真机验证并据日志修问题（需要用户安装一次）
2. 用 `dsh-experimental-agent-team-profile` bundle 正确挂载团队，重建 payload
3. 正式签名 + LICENSES/SOURCE-OFFER
