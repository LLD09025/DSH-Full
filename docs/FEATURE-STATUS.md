# DSH 完整版 · 功能状态（0.11.0）

## 真实可用（Host API 已在真运行时验证）

| 能力 | Host 方法 | 状态 |
|---|---|---|
| 引擎启动/停止 | 前台服务 + SDK initialize | ✅ |
| 对话 / 审批 / 提问 | SDK session/query + session.event | ✅ |
| 会话新建 / 列表 / 切换 | host/session/create、list、get | ✅ |
| 会话搜索 | host/session/search | ⚠️ 无全文后端时降级为本地过滤（页面标注） |
| 模型渠道 | host/models/list | ⚠️ 只列 provider，运行时未注册模型发现 |
| 凭据状态 | host/credentials/status | ✅ 只报 ref 名 |
| 文件 浏览/读/写/改/删 | host/fs/list、read、write、rename、delete | ✅ |
| 终端（一次性执行） | host/terminal/exec、capabilities | ✅ 非 PTY，stdout 上限 256 KB，超时上限 120 s |
| 插件列表 / 启停 | host/plugins/list、set-enabled | ✅ 113 个插件 |
| 插件市场 | host/plugins/bundles、install、remove | ✅ bundle 列表真实；渠道不可用会如实说明 |
| 技能 | host/skills/list、get | ✅（当前 0 个，空态如实） |
| 工具清单 | host/tools/list | ✅ 真实工具注册表 |
| 斜杠命令 | host/commands/list | ✅ 点击填入输入框 |
| 手机操控 | phone/*（本机 TCP + token） | ✅ 需开无障碍；不碰密码框/通知 |
| 诊断 | host/diagnostics/summary + 崩溃日志 | ✅ 已脱敏 |

## 明确不可用（页面如实显示，不造假）

| 能力 | 原因 |
|---|---|
| 智能体团队 | 已按上游方式在 `profile/cordis.patch.yml` 挂载 `dsh-experimental-agent-team` + `-tool-agent-team`，启动无报错，但 `ctx.agentTeams` 仍未注册（该包导出的是 Service 类，需要在 payload 组合里由 bundle 正式挂载）；页面按结构化 unavailable 显示 |
| 自动化定时 | `ctx.schedule` 存在但 `list()` 在当前组合下失败（依赖会话激活服务），已降级为结构化 unavailable |
| 语音输入 | 麦克风权限已要，识别链路未接 |
| 交互式 PTY | 未实现，终端为一次性执行 |

## 上游可直接复用的包（还没接）

- `@deepseek-ai/dsh-experimental-agent-team` + `-tool-agent-team`：已尝试在 profile 里挂载（patch 已提交），但服务未注册；正确做法应是挂 `dsh-experimental-agent-team-profile` 这个 bundle，且 payload 需重新打包带上依赖
- `@deepseek-ai/dsh-schedule` + `-tool-schedule`：定时任务，需要正确的注入服务（`sdkSessionActivation`）
- `@deepseek-ai/dsh-client-ui-*`：都是 Web 前端包，原生宿主用不上

接入方式：把这些包加入 payload（`runtime/out/dev/build-dev-payload.mjs` 的 seeds），在 `profile/cordis.patch.yml` 里挂载，再用 `profile/smoke.mjs` 验证服务真的出现，最后补 host 方法与页面。

## 已修 bug（有日志/复现证据）

| 版本 | 症状 | 根因 | 修法 |
|---|---|---|---|
| 0.14.0 | 进首启页 `SecurityException` | Android 13+ 注册非系统广播缺 `RECEIVER_NOT_EXPORTED` | 按 SDK 分支显式传 flag |
| 0.14.1 | 安装秒失败 `stack size 1035KB` | 匿名类 `report()` 调到自己，无限递归 `StackOverflowError` | 显式 `PayloadInstallService.this.report(...)` |
| 0.15.0 | 安装失败「无法展开的链接」 | 裁剪 locale 留下悬空符号链接 | 打包时删除悬空链接 |
| 0.15.0 | 安装失败「缺文件 etc/.pwd.lock」 | 校验器把清单路径写死成 `rootfs/opt/...`，新清单是 rootfs 相对路径 | 先按 rootfs 解析，回退 rootfs/opt |

## 发布门禁

```sh
bash scripts/verify-payload-import.sh   # 真 payload 走一遍解包→校验→安装→node/dsh 可运行
```

## 0.16.1 优化

- 安装提速：复用解包阶段的 SHA-256，省掉一遍 266 MB 重复哈希（本地实测 119.8s → 94.6s，约 21%）
- 解压缓冲 64KB → 256KB（gz）/ 128KB（写文件）
- 安装前清理中断残留：`cache/import-*`、`versions/.staging-*`，避免白占几百 MB
- 动效：页面切换滑入淡出、气泡上浮淡入、卡片按压回弹、工作台卡片依次淡入、导航选中回弹、加载呼吸

## 0.29.0 能力清单（可发布）

已完成并验证：
- 运行时：内置 79 MB payload，首启自动解包、原子安装、残留隔离、profile 播种
- 引擎：targetSdk 28（可执行私有目录二进制）、proot + bionic loader、90 秒启动看门狗、状态全量日志
- 模型：DeepSeek 官方 / 中转站（OpenAI 兼容）、自动识别模型列表、Key 存本地凭据（0600，界面不回显）
- Key 自检：路径/存在/大小/可读/refs 名/patch/渠道/权限模式/引擎状态
- 对话：文本 + 图片（png/jpeg/webp/gif ≤8 MB）+ 文本文件（≤256 KB）、审批卡片、提问卡片、工具调用卡片
- 会话：新建/切换/搜索（无全文后端时标注为本地过滤）
- 文件：浏览/读/写/重命名/删除
- 终端：一次性执行（非 PTY）
- 插件：列表 113 项 + 启停；插件市场 bundle 列表 + 安装/卸载
- 技能：列表 + 详情
- 工具与命令：真实注册表，命令可点填入输入框
- 手机操控：无障碍读屏/点击/输入/返回（本机 token 通道）
- 权限：完全权限（自动放行）/ 部分权限（逐次审批）
- 工作区：可切换/新建子目录
- 自启动：进 App 自动启动、开机自启、前台服务常驻（START_STICKY + stopWithTask=false）
- 发布：正式签名、许可清单与源码声明内置、日志落盘（App 内 + Download）
