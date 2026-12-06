# DSH Full · 独立宿主原生 UI 与功能模块架构

> 产品：DSH Full（DSH 独立原生宿主，Android）
> 版本：设计稿 v1.0（2026-12-05）· 作者：爱偷懒的端 · https://lld09025.github.io/
> 事实基线：DSH 运行时 `0.2.2-rc.1`，SDK wire protocol `@deepseek-ai/dsh-sdk-protocol@0.2.2-rc.1`
> 关联文档：`runtime-host.md`（task-10：运行时 payload / 进程 / 存储）、`acceptance-matrix.md`（本文档的验收矩阵）
> 本文只写 `dsh-full/docs/`，不涉及运行时打包细节（见 runtime-host.md）。

---

## 0. 结论摘要（TL;DR）

1. **DSH 的 SDK 只覆盖"对话这一条线"**：初始化、发消息、等回合、恢复会话、工作目录、审批、用户提问、会话事件/状态/子代理通知。其余（会话列表与搜索、模型目录、文件浏览、终端、插件管理、技能目录、团队、自动化任务、诊断）**不在 SDK protocol 里**。
2. 因此独立宿主采用**双通道**：
   - **Channel A = SDK stdio JSON-RPC**（只用 `dsh-sdk-protocol` 文档里的方法，不自造方法名）；
   - **Channel B = Host API**（自建，跑在**同一个 Node 运行时的同一个 Cordis 插件树**里，由 `local-dsh-full-host` 桥接插件提供，直接调用 `ctx.sessionQuery` / `ctx.sessionController` / `ctx.terminals` / `ctx.pluginManager` / `ctx.skills` / `ctx.agentTeams` / `ctx.schedules` / `ctx.jobs` / `ctx.workspaceRegistry` 等真实 Host 服务）。
3. **"同进程"的准确含义**：桥接插件与 SDK server、Agent、工具、持久化在**同一个 Node 运行时进程**里；它不与 Kotlin UI 同进程。UI 通过本机回环 socket 和这个运行时说话。见 §3.1。
4. **不允许跳转 DSH Go**：宿主内每一屏都由自己实现，不启动 `dshgo://` 深链、不启动 DSH Go 包、不内嵌 Harness 网页版当界面。见 §8.3 与验收矩阵 H 组。
5. SDK 明确没有的能力（例：会话标题生成、文件上传引用、模型选择 UI、时间区）**不假装有**，按 §2.2 的"降级/自建"表处理，并在 UI 上如实呈现。

---

## 1. 范围与非目标

### 1.1 本文范围

- 独立宿主（`dsh-full`）的**信息架构**：底部导航、页面清单、页面与模块的归属。
- **模块边界**：聊天/会话/模型、文件/工作区/终端、审批/提问、插件/技能、团队/自动化、诊断、宿主壳。
- **数据面切分**：每个能力属于 `SDK`、`Host API（自建）` 还是 `本地 UI`，以及为什么。
- **同进程插件树/API 的具体形态**：profile 组成、桥接插件职责、方法命名、错误与取消模型。
- 验收矩阵的条目定义（详见 acceptance-matrix.md）。

### 1.2 非目标

- 不写运行时 payload 的下载/解压/校验细节（runtime-host.md / task-10 负责）。
- 不写 Node 运行时启动脚本与 proot 细节（同上）。
- 不做视觉稿；只给结构、布局约束、可点区域与状态。
- 不实现 Harness Web UI / Cordis 浏览器插件（那是另一条产品线）。
- 不复制任何第三方未确认资源（图标、字体、模型、插件包）。

---

## 2. 事实基线（可核对的包与行为）

以下结论均来自 `0.2.2-rc.1` 的包 README / schema，不是推测。核对路径：`/opt/dsh/node_modules/@deepseek-ai/<包>/README.md`。

### 2.1 SDK wire protocol：真实方法表

传输：**每行一条 JSON-RPC 2.0 消息**（`\n` 分隔），stdout 只放协议帧，诊断走 stderr。
客户端方向（host → runtime）：

| 方法 | 入参 → 结果 | 说明 |
|---|---|---|
| `initialize` | `InitializeParams` → `InitializeResult` | 唯一握手；返回 `serverInfo.name = deepseek-harness-sdk-runtime`；解析并校验 provider/model/reasoningEffort |
| `session/prompt` | `SessionPromptParams` → `SessionPromptResult` | 低层入队，不做斜杠命令路由；返回 `{ messageId }` |
| `session/query` | `SessionQueryParams` → `SessionQueryResult` | 高层入口：普通输入 + 受支持命令；返回 `{kind:"prompt",messageId}` 或 `{kind:"command",execution}` |
| `session/resume` | `SessionResumeParams` → `{}` | 恢复一个已持久化的 sessionId；要求同一持久化存储 |
| `session/wait` | `SessionWaitParams` → `{}` | 等根 Agent 空闲 + 在管子代理完成 |
| `session/working-directory/get` | `{sessionId}` → `{cwd}` | 读 |
| `session/working-directory/set` | `{sessionId, path}` → `{cwd}` | 写 |
| `shutdown` | 无 → `{}` | 排空后退出进程 |

服务端方向（runtime → host）：

| 方法/通知 | 载荷 | 说明 |
|---|---|---|
| `approval/request`（请求） | `ApprovalRequestParams{sessionId, toolName, callId?, reason?}` → `{outcome:"allowed-once"|"rejected"|"cancelled"}` | 需 `initialize.approvalRequests: true`；只有 `allowed-once` 放行一次 |
| `user-question/ask`（请求） | `{requestId, sessionId, questions}` → `{answers:[{id,selected,custom?}]}` 或 `{cancelled:true}` | 需 `initialize.capabilities.userQuestions: true`；SDK 不代答 |
| `user-question.cancelled`（通知） | 取消标识 | 宿主丢弃对应提问 |
| `session.event`（通知） | `SessionEventNotification` | **整个 runtime 的所有会话，未过滤** |
| `session.status`（通知） | `SessionStatusNotification` | 整 Agent 的 running/idle 迁移 |
| `session.query.completed`（通知） | `{sessionId, commandId, finalResponse, finishReason}` | 命令/高层 run 的完结 |
| `subagent.started` / `subagent.finished`（通知） | 子代理生命周期 | 只对 in-process 子代理；`finished` 带 `lastAssistantMessage` |

关键语义（实现时要照做，不要想当然）：

- `session/query` 里能被识别的命令**只有**：`/compact`、`/permission <preset>`、`/plan [off|message]`、`/goal [objective|clear|edit objective|pause|resume]`。裸 `/permission`（无 preset）、`/compact extra`、`/model` 都按**普通消息**处理。
- "prompt 回执 ≠ 模型结果"：`{messageId}` 只代表用户消息已入队；助手消息/回合结束要看 `session.event`，命令完成看 `session.query.completed`。
- `session/status` 是**整 Agent** 级，不是单会话级；单会话的忙碌指示要从 `session.event` + `session/projections` 派生。
- `session.event` 未过滤：宿主必须按 `sessionId` 自己分发，别把别的会话流进当前窗口。
- 审批**失败即关闭（fail-closed）**：非法应答、客户端错误、传输断开 → `unavailable`，动作失败；**取消后的迟到应答不能放行**；shutdown/传输丢失会让挂起决策全部失败。
- 用户提问的应答必须**每个 question id 恰好出现一次**；非法批次 `BAD_ANSWER`；宿主/传输失败 `PROVIDER_ERROR`。
- 不支持的能力不降级到构造函数默认值：模型/适配器/effort 不对时 `initialize` 之后 `session/prompt` 依然被拒。

### 2.2 SDK 明确不覆盖的（原文口径 + 本设计对策）

| 能力 | SDK 原文/事实 | 本设计对策 |
|---|---|---|
| 会话列表 / 搜索 / 重命名 | 不在 wire 方法表 | Host API（`ctx.sessionQuery` + `ctx.sessionController`） |
| 模型目录 / 切模型 | "Model selection is not an SDK slash command"；`/model` 是普通消息 | Host API（`ctx.sessionController` 的模型目录）；会话内切换走 Host 控制面 |
| 会话标题生成 | sdk-app 明确禁用 LLM 标题："the SDK exposes no title surface" | 用确定性回退标题；UI 标"标题来自首条输入" |
| 任意文件上传/附件引用 | wire 只接受 `SdkEncodedImageBlock`；"not general file uploads or client-supplied attachment references" | 文件**先落工作区**（Host API 写入 + 提示词给路径），图片走 encoded block；不做"跨端引用句柄" |
| 文件浏览/预览 | 无 | Host API（`dsh-api-workspace-files` 背后的只读服务：分页读文本、字节窗口、目录列表、跟随变更） |
| 终端 | 无 | Host API（`ctx.terminals` + terminal controller 的 `environment/shells/list/create/retain/attach/rename/close`） |
| 插件列表/启停/安装 | 只给模型 `plugin_manager` 工具 | Host API（`pluginInventory/list` 只读 + `ctx.pluginManager` 变更；变更后可能 `restart-required`） |
| 技能目录 | 无（技能由 composition 加载） | Host API（`ctx.skills`；session controller 的 `skills/list`） |
| 智能体团队 | SDK 只转发 `subagent.started/finished`；Team 对等性在 SDK 侧仍是 deferred | Host API（`ctx.agentTeams` + 持久化 roster/task board）；聊天侧用 subagent 通知补状态 |
| 自动化任务 CRUD | SDK 只有调度投递侧的激活；没有列表/编辑 | Host API（`ctx.schedules`：`create/list/catalog/view/history/run/edit` 等） |
| 后台任务查看/终止 | 无 | Host API（`ctx.jobController`：`job.list` / `job.follow` / `job.kill`） |
| 设置 / 凭据管理 | 无 | Host API（settings/credentials 控制面；**只返回脱敏元数据，绝不回显密钥**） |
| 诊断 | 无 | Host 本地 + Host API（宿主事实、日志、会话日志导出） |
| 时间区 | "The SDK protocol does not carry a user time zone" | 宿主把自己的时区通过 Host 初始化参数带上；模型侧仍按 composition 的 time-context |

### 2.3 Host 侧可用的真实服务（同进程桥接的底座）

| 服务/能力 | 来源包 | 用途 |
|---|---|---|
| `ctx.sessionQuery` | `dsh-session-query`（后端 `dsh-session-query-sqlite`） | 列/读/筛/搜会话历史、事件上下文、关系追踪 |
| `ctx.sessionController` | `dsh-api-session-controller` | 会话生命周期、历史分页/跟随、模型目录、技能发现、文件引用、工作区路径打开 |
| `ctx.workspaceRegistry` / `ctx.workspaceController` | `dsh-workspace` / `dsh-api-workspace-controller` | 工作区实体、会话分组、归档、排序、目录选择 |
| `ctx.terminals` | `dsh-terminal`（后端 `dsh-terminal-bash`） | 进程内持久终端会话（**不跨重启**） |
| `ctx.jobs` / `ctx.jobController` | `dsh-jobs` / `dsh-api-job-controller` | 后台任务 roster、输出跟随、人工 kill |
| `ctx.skills` | `dsh-skill`（`dsh-skill-filesystem` 提供文件源） | 技能目录合并、解析、按需加载 |
| `ctx.pluginManager` / `pluginInventory/list` | `dsh-plugin-manager` / `dsh-host-plugin-inventory` | 插件启停/安装/移除、只读清单 |
| `ctx.agentTeams` | `dsh-experimental-agent-team` | 团队 roster、直接消息、共享任务板（实验性） |
| `ctx.schedules` | `dsh-schedule` | 定时任务 CRUD、投递目标、运行历史 |
| `ctx.userApproval` / `ctx.userQuestions` | `dsh-user-approval` / `dsh-user-questions` | 审批 seam 与提问服务（SDK bridge 只是其中一种应答者） |
| `ctx.credentials` / `ctx.settings` | `dsh-credentials` / `dsh-settings` | 凭据引用与脱敏元数据、插件配置表单 |
| 会话日志导出 | `dsh-session-log-export` | Markdown / ZIP 导出（含子会话与附件） |

> 这些包在 0.2.2-rc.1 已随运行时发布（`/opt/dsh/node_modules/@deepseek-ai/` 可查），不是要另做的东西。桥接插件的价值在于**把它们按宿主 UI 需要暴露出来**，而不是重写。

---

## 3. 运行时与通道模型

### 3.1 进程模型（与 task-10 的分工）

```
┌─────────────────────────── Android App 进程 ───────────────────────────┐
│  Kotlin/Compose 原生 UI                                                  │
│   ├─ :runtime   前台服务，负责 Node 运行时子进程的拉起/存活/重启/退出      │
│   ├─ :sdk       Channel A 客户端（stdio JSON-RPC）                       │
│   ├─ :hostapi   Channel B 客户端（本机回环 socket JSON-RPC 2.0）          │
│   └─ :feature-* 各功能模块（只读这两个通道，不直接读文件/日志）             │
└───────────────┬─────────────────────────────────┬──────────────────────┘
                │ stdin/stdout（SDK 帧）            │ 127.0.0.1:<port> 或 app 私有 AF_UNIX
┌───────────────▼─────────────────────────────────▼──────────────────────┐
│  Node 运行时进程（proot Ubuntu 里的 dsh --profile dsh-full）              │
│   Cordis 插件树：                                                         │
│    ├─ dsh-base / 工具 / 模型适配器 / 持久化 / 凭据 / 技能 / 调度 / 团队     │
│    ├─ dsh-sdk-app 启动行                                                   │
│    ├─ dsh-sdk-jsonrpc-server  ← stdout 只属于它（Channel A）               │
│    └─ local-dsh-full-host     ← 自建桥接插件，开 socket，直接调 ctx.*      │
│         （Channel B；与 SDK server、Agent 同一个进程，即"同进程插件树"）     │
└──────────────────────────────────────────────────────────────────────────┘
```

要点：

- 本文说的"同进程"= **同一个 Node 运行时进程内的同一棵 Cordis 插件树**，不是说桥接代码在 Kotlin 进程里。跨进程边界只有两处：SDK stdio 与 Host API socket。
- **stdout 纯净性**：profile 里不能有往 stdout 写日志的插件；桥接插件、运行时启动脚本的诊断一律 stderr。这是 SDK server 的硬要求。
- 通道 B 优先用**本机回环 TCP + 每次启动随机端口 + token**（与 DSH Go 引擎 127.0.0.1 的模式一致，proot 下已验证可行）；能否改用 app 私有目录的 AF_UNIX 需在 task-11 探针里实测（proot 的 socket 透传可能受限），**实测前不写死**。
- 运行时退出/重启会**杀掉运行中的 Agent 与终端**（终端"process-local: do not survive a harness restart"），UI 必须能显示"引擎重启中"并自动重连。

### 3.2 Channel A：SDK stdio（只用文档方法）

用途：**对话主链路**。宿主的聊天模块只通过它发消息、收事件、应答审批与提问。

规则：

1. 发任何 `session/prompt|query` 之前必须等 `initialize` 成功；握手参数带 provider/model、可选 `reasoningEffort`、可选 `maxTokens`、`approvalRequests: true`、`capabilities.userQuestions: true`。
2. `session/query` 只用于 UI 的"发一句话"入口（普通消息），让受支持命令走官方路径；不作为命令面板的万能入口。
3. 不发明 wire 方法；缺的能力去 Channel B，不许在 Channel A 上加私有方法（stdout 是 SDK server 独占）。
4. `session.event` 按 `sessionId` 过滤后再进 UI；`session.status` 只驱动"全局忙碌/空闲"指示，不冒充单会话状态。
5. 审批/提问的应答必须在 UI 层有"取消"路径；取消 = `{outcome:"cancelled"}` / `{cancelled:true}`，且**绝不能**把取消包装成 allowed-once。
6. 断线重连：SDK 传输断开后挂起的审批/提问全部 fail-closed；UI 显示对应工具失败（不重放）。

### 3.3 Channel B：Host API（自建，同运行时插件树）

**形态**：`local-dsh-full-host` 是一个 Cordis 插件（Node 包，放在运行时 profile 里），在 `ctx.inject` 中拿到 SDK 之外的 Host 服务，起一个 **换行分隔的 JSON-RPC 2.0** 端点（复用 `dsh-sdk-protocol` 的 framing 规则，不自定义编码）。方法命名空间统一 `host/`，与 `session/*`（SDK）区分。

**为什么不用现成的 Web API Gateway**：`dsh-api-gateway` + `dsh-client-connection` 是给浏览器客户端用的生成式 Typert Remote，契约由生成的 InvocationDescriptor 决定、按浏览器场景设计，原生 Kotlin 客户端要复刻它的编码/重连/信任 fences，成本高于直接写一个薄桥接；而且我们不加载 Web 前端，不需要它的页面服务。桥接插件调用的是**同一批 Host 服务**，行为一致。

**方法草案**（M 编号对应 §6 模块；"状态"列：P=计划/需实现，V=需在 task-11 探针或实现期验证方法名）：

| 方法（`host/*`） | 入参 → 结果（概要） | 底座（真实服务） | 模块 | 状态 |
|---|---|---|---|---|
| `host/hello` | `{appVersion, tz, locale}` → `{runtimeVersion, dshVersion, profile, capabilities[], since}` | 宿主 + composition 事实 | M7 | P |
| `host/session/list` | `{limit, cursor?, workspaceId?, filter?}` → `{items[], next}` | `sessionController` / `sessionQuery` | M1 | P |
| `host/session/search` | `{q, scope?, limit?, cursor?}` → `{hits[], next}` | `sessionQuery`（FTS5，需 sqlite 后端） | M1 | P |
| `host/session/state` | `{sessionId}` → `{status, model, permission, plan, goal?, title, cwd}` | `sessionController` 投影 | M1 | P |
| `host/session/events` | `{sessionId, cursor?, limit}` → `{records[], hasMore}` | `sessionController` `session/events` | M1 | P |
| `host/session/follow` | `{sessionId, fromSeq?}` → 订阅帧 | `sessionController` follow | M1 | P |
| `host/session/rename` / `archive` | `{sessionId, title?/archive?}` → `{}` | `sessionController` | M1 | P |
| `host/session/delete` | `{sessionId}` → `{}`（二次确认，语义与 App 一致） | `sessionController`/持久化 | M1 | V |
| `host/model/catalog` | `{}` → `{providers:[{id,label,models:[{id,label,ctx,effort[]}]}]}` | `sessionController` 模型目录 | M1 | P |
| `host/model/select` | `{sessionId, provider, model, effort?}` → `{}` | `sessionController` 模型选择 API | M1 | V |
| `host/fs/list` | `{path}` → `{entries[{name,type,size,mtime}]}` | `api-workspace-files` 背后服务 | M2 | P |
| `host/fs/read` | `{path, offset?, limit?, bytes?}` → `{text?, base64?, meta}` | 同上（只读，不提供 mutation） | M2 | P |
| `host/fs/watch` | `{path, mode:file\|dir}` → 订阅帧 | 同上 | M2 | P |
| `host/attachment/stage` | `{name, bytes, kind}` → `{path, size, sha256}`（写进会话工作区） | 宿主写入 + `ctx.attachments` 准入（图片）/ 文件原样落盘 | M2 | P |
| `host/terminal/environment` | `{sessionId}` → `{cwd, limits}` | `terminal controller` | M2 | P |
| `host/terminal/shells` | `{sessionId}` → `{shells[], default}` | 同上 | M2 | P |
| `host/terminal/list` | `{sessionId}` → `{terminals[]}` | 同上 | M2 | P |
| `host/terminal/create` | `{sessionId, shellPath?, cols, rows}` → `{id}` | 同上 | M2 | P |
| `host/terminal/attach` | `{sessionId, id}` → 双工帧（output/write/resize/ack） | 同上 | M2 | P |
| `host/terminal/retain` / `close` / `rename` | 见 controller 方法名 | 同上 | M2 | P |
| `host/approval/policy/get`、`set` | `{sessionId?}` → `{preset, options[]}` | `dsh-permission-presets` + session 事实 | M3 | V |
| `host/question/answer` | 仅当 UI 不用 SDK 侧的 `user-question/ask` 时使用 → `{requestId, answers}` | `ctx.userQuestions` | M3 | P（默认走 SDK，见下） |
| `host/plugin/inventory` | `{}` → `{entries[{id, spec, enabled, phase, title}]}` | `dsh-host-plugin-inventory` | M4 | P |
| `host/plugin/set-enabled` | `{id, enabled}` → `{restartRequired}` | `ctx.pluginManager` | M4 | P |
| `host/plugin/install` / `remove` | `{spec}` / `{id}` → `{restartRequired}` | `ctx.pluginManager`（离线优先，网络需显式同意） | M4 | P |
| `host/skill/list` | `{sessionId?}` → `{skills[{name, description, source, managed}]}` | `ctx.skills` / `skills/list` | M4 | P |
| `host/team/roster` | `{sessionId}` → `{lead, teammates[]}` | `ctx.agentTeams` | M5 | V |
| `host/team/tasks` | `{sessionId}` → `{tasks[]}`（共享任务板） | 同上 | M5 | V |
| `host/team/send` | `{sessionId, target, text}` → `{}` | 同上 | M5 | V |
| `host/schedule/list` / `catalog` / `view` / `history` / `run` / `create` / `edit` / `pause` / `resume` / `delete` | 同名语义 | `ctx.schedules` | M5 | P |
| `host/job/list` / `follow` / `kill` | `{sessionId}` 等 | `ctx.jobController` | M5 | P |
| `host/settings/read` / `write` | `{}` / `{entryId, values}` → 脱敏结果 | settings controller（`ctx.settings`） | M6 | P |
| `host/credentials/status` / `set` / `remove` | 只回 `{set, source, writable}`，写入即存 | `ctx.credentials` | M6 | P |
| `host/diagnostics/snapshot` | `{}` → `{versions, paths, uptime, memory, engine, errors[]}`（脱敏） | 宿主 + 运行时事实 | M6 | P |
| `host/diagnostics/export` | `{sessionId?}` → `{zipPath}` 或分块字节 | `dsh-session-log-export` 语义 + 会话附件 | M6 | V |
| `host/lifecycle/restart` | `{reason}` → `{}`（先排空/停止再退出，由宿主壳重启） | 运行时 shell | M7 | P |

**通用契约**：

- 成功：`{"jsonrpc":"2.0","id":N,"result":{...}}`；失败：标准 error 对象，`code` 用固定枚举（`BAD_REQUEST`、`NOT_FOUND`、`UNAVAILABLE`、`CONFLICT`、`POLICY_DENIED`、`RESTART_REQUIRED`、`INTERNAL`），`message` 短句，`data` 只放可展示字段。
- 订阅：`host/*/follow` 发 `{subscriptionId}` 结果后逐帧推 `host/<name>.frame`，帧带 `seq`；取消用 `host/subscription/cancel`。断线不重放未确认的写操作。
- 所有写操作**幂等键**可选（`requestId`），重试返回第一次结果。
- 桥接插件**只能**调用已在 composition 里的服务；服务缺失时返回 `UNAVAILABLE` 并在诊断里写明缺哪个包，不做静默降级到"拷文件/读日志"。
- 凭据、token、API Key 永不进入 `host/*` 的返回体；`settings/read` 一律脱敏。

### 3.4 通道选择规则（写进代码评审清单）

1. 能力在 §2.1 表里 → 必须走 Channel A，**禁止**绕到 Host API 重做一遍（避免两套状态）。
2. 能力不在 §2.1 但 §2.3 有服务 → 走 Channel B。
3. 两者都没有 → 宿主本地实现（例：主题、剪贴板、分享、通知），且不得伪造数据。
4. UI 永远不直接读运行时文件/日志/JSONL 来"凑"功能；诊断导出除外（只读、脱敏、用户主动触发）。

### 3.5 启动与握手顺序

```
App 启动
 → 前台服务拉起运行时（runtime 状态机见 runtime-host.md）
 → 读运行时写出的握手文件（端口 + token + 版本），校验版本兼容
 → Channel B: host/hello（超时 5s，失败 → 诊断页显示"引擎未就绪"）
 → Channel A: initialize（provider/model 来自上次选择或默认；超时 10s）
 → 并行拉：host/session/list 首页、host/model/catalog、host/plugin/inventory（只读快照）
 → UI 可交互；事件流开始
```

任一步失败：UI 进入只读降级（能看到历史与设置，不能发消息），并提供"重试/看诊断/重启引擎"。**不允许**跳到别的 App 兜底。

### 3.6 错误、取消、超时

| 场景 | 行为 |
|---|---|
| `initialize` 失败（模型/渠道不可用） | 不发消息；设置页引导去配 Key；显示服务端拒绝原因（不发敏感值） |
| 审批/提问挂起时连接断开 | fail-closed；工具结果按失败展示；不重放 |
| 用户取消审批 | `cancelled`；UI 标记"已取消"，工具显示失败 |
| 命令失败（`/compact` 等） | 显示原错误；不自动重试（"Timeout is not rollback"） |
| 运行时重启 | 会话与终端状态失效；重连后重新拉列表；终端标"已断开" |
| 长操作（插件安装、会话导出） | 前台服务通知 + 可取消；`restart-required` 明确提示 |

---

## 4. 插件树构成（`dsh-full` profile）

在 `dsh-base` 之上，`dsh-full` 至少包含：

| 行 | 作用 | 是否必须 |
|---|---|---|
| `dsh-sdk-app` 启动行（profile 名 `dsh-full`） | SDK 启动 provider | 是 |
| `dsh-sdk-jsonrpc-server` | Channel A | 是 |
| `local-dsh-full-host`（自建） | Channel B 桥接 | 是 |
| `dsh-api-session-controller` | `ctx.sessionController`（会话/模型目录/技能/文件引用） | 是 |
| `dsh-api-workspace-controller` + `dsh-workspace` | 工作区导航 | 是 |
| `dsh-api-terminal-controller` + `dsh-terminal` + `dsh-terminal-bash` | 终端 | 是 |
| `dsh-api-job-controller` + `dsh-jobs-local` | 后台任务 | 是 |
| `dsh-session-query` + `dsh-session-query-sqlite` | 历史搜索 | 是 |
| `dsh-skill` + `dsh-skill-filesystem` | 技能目录 | 是 |
| `dsh-plugin-manager` + `dsh-host-plugin-inventory` | 插件管理 | 是 |
| `dsh-schedule` + `dsh-tool-schedule` | 自动化 | 是 |
| `dsh-experimental-agent-team` + `dsh-experimental-tool-agent-team` | 团队 | 是（实验性，UI 标 Beta） |
| `dsh-user-approval` + `dsh-user-questions` | 审批/提问 seam | 是 |
| `dsh-credentials` + `dsh-settings` + `dsh-config-editor` | 设置/凭据 | 是 |
| `dsh-session-log-export` | 诊断导出 | 是 |
| `dsh-api-gateway` / Web 前端 | 浏览器用 | **不装**（省内存、少攻击面） |

约束：

- 不装 `dsh-client-*`、`dsh-web*`、`dsh-host-webserver` 这一类 Web 相关行；不装 `dsh-inspector`（生产），调试版单独 profile。
- 不启用 HMR（与 sdk-app 一致）：插件/配置变更后 `restart-required`，由 UI 提示重启引擎。
- profile 变更会影响同一 `DSH_HOME` 的所有启动；独立宿主用自己的 `DSH_HOME`。

---

## 5. 信息架构与屏幕清单

### 5.1 导航

底部 4 个一级入口 + 会话抽屉：

```
[ 对话 ]      [ 会话 ]      [ 工作台 ]      [ 设置 ]
  │              │              │               │
 当前会话       历史列表        文件/终端        模型与渠道
 输入框         搜索           任务/自动化      审批预设
 审批/提问      工作区分组      团队            插件
 子代理状态     归档/置顶      诊断            技能
                                               关于/诊断
```

- **对话**：默认页。空状态 = 新对话（3 张建议卡 + 胶囊），有会话时 = 时间线 + 输入框 + 状态条。
- **会话**：搜索框 + 工作区分组列表 + 置顶 + 归档；长按菜单（重命名/归档/删除/导出）。
- **工作台**：4 个 tab（文件、终端、任务、团队）；自动化入口放在"任务"页顶部的"定时任务"分栏。
- **设置**：模型与渠道、权限与审批、插件、技能、外观、诊断、关于。

### 5.2 页面清单（S 编号，验收矩阵引用）

| 编号 | 页面 | 模块 | 主要数据面 |
|---|---|---|---|
| S-01 | 新对话/空状态 | M1 | 本地 + `host/model/catalog` |
| S-02 | 当前对话时间线 | M1 | Channel A（`session.event`）+ `host/session/events`（历史页） |
| S-03 | 输入区（文本/图片/文件/语音入口） | M1/M2 | Channel A + `host/attachment/stage` |
| S-04 | 会话列表/搜索 | M1 | `host/session/list|search` |
| S-05 | 会话详情/操作菜单 | M1 | `host/session/*` |
| S-06 | 模型选择与渠道 | M1/M6 | `host/model/catalog`、`host/settings/read|write`、`host/credentials/*` |
| S-07 | 审批卡片 | M3 | Channel A `approval/request` |
| S-08 | 用户提问卡片 | M3 | Channel A `user-question/ask` |
| S-09 | 权限/审批偏好 | M3 | `host/approval/policy/*` |
| S-10 | 文件浏览/预览 | M2 | `host/fs/*` |
| S-11 | 终端 | M2 | `host/terminal/*` |
| S-12 | 后台任务 | M5 | `host/job/*` |
| S-13 | 定时任务列表/编辑/历史 | M5 | `host/schedule/*` |
| S-14 | 团队（roster/inbox/任务板） | M5 | `host/team/*` + Channel A subagent 通知 |
| S-15 | 插件清单/详情 | M4 | `host/plugin/*` |
| S-16 | 技能目录 | M4 | `host/skill/list` |
| S-17 | 设置总览 | M6 | 本地 + `host/settings/read` |
| S-18 | 诊断/日志/导出 | M6 | `host/diagnostics/*` |
| S-19 | 关于（版本/署名/许可） | M7 | 本地 |
| S-20 | 运行时启动/重启/故障页 | M7 | 本地 + `host/hello` |

### 5.3 状态模型（UI 必须区分）

- **会话态**：`cold`（只有持久化）→ `resuming` → `idle` → `running` → `waiting-approval` / `waiting-answer` → `failed`。
- **运行时态**：`stopped` → `starting` → `ready` → `restarting` → `degraded`（Channel B 可用但 A 不可用）。
- **发送态**：`draft` → `queued`（拿到 messageId）→ `streaming` → `settled`（收到 turn/end 类事件）→ `error`。
- UI 文案必须按状态给（"正在准备引擎""已排队，等模型回复""等待你批准"），不能一个 loading 糊到底。

---

## 6. 模块边界

每个模块给：职责 / 屏幕 / 数据面 / 本地状态 / 失败态 / 明确不做。

### M1 聊天 · 会话 · 模型

- **职责**：新对话、发消息（文本/图片/文件引用）、流式时间线、停止/重试、历史会话、搜索、重命名/归档/删除、模型与渠道切换。
- **数据面**：对话主链路 = Channel A（`session/query` 发送、`session.event` 收流、`session/resume` 恢复、`session/wait` 等空闲、`session/working-directory/*`）；列表/搜索/标题/模型目录 = Channel B。
- **本地状态**：草稿文本、草稿附件（未发送前只在本机）、滚动位置、当前会话选择、上次模型选择。
- **失败态**：模型初始化失败、发送被拒（空输入/只有空白）、断线、恢复失败（"missing/unreadable/incompatible/occupied" 四类原样翻译成人话）。
- **不做**：不在 SDK 上发明"标题生成""网友上下文同步"；不把 `session/status` 当单会话状态；不做"后台继续生成"的假象（运行时被杀就没有）。

### M2 文件 · 工作区 · 终端

- **职责**：工作区切换与管理、文件浏览与只读预览、把文件放进会话（落工作区）、终端（新建/切换/输入/关闭）、会话工作目录。
- **数据面**：`host/fs/*`（只读）、`host/attachment/stage`（写入工作区 + 附件准入）、`host/terminal/*`、`host/session/working-directory` 更新走 Channel A 的 `session/working-directory/set`。
- **本地状态**：打开的终端 tab（进程内有效，重启失效）、文件预览的滚动位置、最近目录。
- **失败态**：路径越界/不可映射 → 明确拒绝（"不在工作区里"）；终端进程已退出 → 只读回放 + "重新打开"；工作区目录消失 → 提示并允许重新挂。
- **不做**：不提供 UI 直接编辑/删除文件（文件变更交给 Agent 工具或系统文件管理器），文件预览**只读**；不把终端输出写进 Agent 对话记录。

### M3 审批 · 提问

- **职责**：工具审批卡片（允许一次/拒绝/取消）、提问卡片（单选/多选/自定义/跳过）、权限预设与"总是允许"的边界说明。
- **数据面**：审批与提问默认走 Channel A（SDK 原生请求/应答），保证 fail-closed 语义；`host/approval/policy/*` 只做预设展示与修改（修改对应 `/permission <preset>` 命令或 Host 控制面，按实测择一）。
- **本地状态**：待决队列（多会话可能同时有）、超时倒计时（若服务端给 deadline）。
- **失败态**：超时/断线 → 卡片变"已失效（未批准）"；不许自动改为允许。用户取消 → 明确"已取消"。
- **不做**：不代答、不批量自动批准、不把"用户跳过"当成"同意"（`selected: []` 是 skip）。

### M4 插件 · 技能

- **职责**：插件清单（启停/详情/安装/移除/重启提示）、技能目录（名称/描述/来源/是否托内）、插件带来的面板/状态条入口（如果加载）。
- **数据面**：`host/plugin/*`（`pluginInventory/list` 只读 + `ctx.pluginManager` 变更）、`host/skill/list`（`ctx.skills`）；安装需网络时必须显式同意并显示来源。
- **本地状态**：安装进度、`restart-required` 标记、已读技能。
- **失败态**：安装失败/来源不可达 → 保留原状态并显示原因；`restart-required` 时禁用"立即生效"话术。
- **不做**：不提供"任意 URL 插件直装"（必须走插件管理器策略）；不在 UI 显示插件作者未声明的远程内容；不自动启用需要凭据的插件。

### M5 团队 · 子代理 · 自动化

- **职责**：团队 roster（Lead/teammates）、直接消息、共享任务板、子代理运行态；定时任务列表/新建/编辑/暂停/删除/手动运行/历史；后台任务查看与终止。
- **数据面**：团队/任务板 = `host/team/*`（`ctx.agentTeams`，实验性）；子代理状态 = Channel A `subagent.started/finished` + `session.event`；自动化 = `host/schedule/*`（`ctx.schedules`）；后台任务 = `host/job/*`。
- **本地状态**：当前团队选择、任务板筛选、编辑草稿。
- **失败态**：团队实验性开关关闭 → 页面隐藏并说明"未启用"；定时任务因引擎未运行未投递 → 列表标注"上次未投递"；后台任务归属别的会话 → 不可见（`dsh-jobs` 的 owner 语义），UI 不越权。
- **不做**：不伪造团队消息（消息持久化跟随目标 Agent 策略）；不跨会话偷看后台任务；不承诺"关机也定时"（Host 必须运行；重启后只补发最近一次错过的周期任务）。

### M6 诊断 · 设置

- **职责**：模型与渠道配置、凭据状态（脱敏）、权限预设、插件配置表单、外观（主题/字号/语言）；诊断（版本、路径、运行时状态、内存、错误、日志、会话导出）。
- **数据面**：`host/settings/*`、`host/credentials/*`（只回 `set/source/writable`）、`host/diagnostics/*`；外观 = 本地。
- **本地状态**：表单脏值、已复制的诊断摘要（剪贴板）。
- **失败态**：设置写失败/stale → 提示重新读取（" refuses stale writes"）；Key 未设置 → 引导而非报错；导出失败 → 保留可重试。
- **不做**：诊断页不显示 token/Key/完整路径中的用户目录（脱敏）；不自动上传日志（用户主动分享才导出）。

### M7 宿主壳（运行时与生命周期）

- **职责**：前台服务、运行时拉起/健康检查/重启/停止、通知（生成中/待审批/任务完成）、权限申请（通知、存储、电池优化）、开机自启策略、崩溃恢复、版本与署名。
- **数据面**：本地 + `host/hello` / `host/lifecycle/restart`；与 task-10 的 runtime 状态机对接。
- **本地状态**：运行时状态机、重启次数/退避、最近错误。
- **失败态**：解压/启动失败 → 故障页（原因 + 重试 + 诊断导出）；OOM → 降级（少保留会话视图、关检查器）。
- **不做**：不跳转 DSH Go；不在没有用户操作时联网下载运行时之外的东西。

### 6.1 模块间不可逾越的规则

1. UI 模块只通过 `:sdk` / `:hostapi` 两个客户端访问数据，不能直接读 `$DSH_HOME` 下的 JSONL、配置、日志（诊断导出例外，且只读脱敏）。
2. M1 的对话状态以 Channel A 的通知为准；M5 的子代理状态不允许另建一套 source of truth。
3. 任何"写"操作都要有明确的失败态与幂等键；任何"长操作"都要可取消。
4. 团队/插件市场等 Beta 能力必须在 UI 上标 Beta，且可整体关闭（编译期/运行时 feature flag）。

---

## 7. 关键时序

### 7.1 发一条消息（带审批）

```
UI 输入 → session/query{contentBlocks:[text,(image)]}
        ← {kind:"prompt", messageId}          （已入队，不等于模型已回）
        ← session.event (user/message, assistant/attempt, tool/result…)
        ← approval/request{toolName, reason}   → UI 卡片
UI 点"允许一次" → approval/request 应答 {outcome:"allowed-once"}
        ← 更多 session.event → … → 回合结束事件
        ← session.status → idle
```

### 7.2 打开历史会话

```
host/session/list（只读，不激活 Agent）
点开 → Channel A session/resume{sessionId}
     ← {}（历史事件在持久化日志里，不会重放成新通知）
     → host/session/events{cursor} 拉历史页（UI 自己拼时间线）
     → host/session/follow 订阅新事件（或复用 session.event 按 sessionId 过滤）
```

### 7.3 终端

```
host/terminal/create → {id}
host/terminal/attach → 订阅帧（输出 + 输入/尺寸命令）
输入 → 帧内 write；关闭 → host/terminal/close
（运行时重启 → 终端进程消失，UI 显示"已断开，重新打开"）
```

### 7.4 装插件

```
host/plugin/install{spec}（先检查离线包/本地目录）
 → {restartRequired:true}
UI 提示"重启引擎后生效" → host/lifecycle/restart
 → 前台服务重启运行时 → 重新握手 → 重新拉 plugin inventory
```

---

## 8. 安全、隐私与"不跳转 DSH Go"

### 8.1 信任边界

- Channel B 只监听 127.0.0.1（或 app 私有 AF_UNIX），token 每次启动随机、仅存 app 私有目录、权限 0600；不在日志/通知/剪贴板里出现。
- 运行时以 app 用户身份运行；终端是"系统用户权限"的逃生门，UI 要明确提示（`dsh-api-terminal-controller` README 原文：user terminals run with the execution environment's system-user permissions, independently of the agent's sandbox mode and approval policy）。
- 审批必须 fail-closed；UI 不提供"默认全部允许"。权限预设只能通过官方 preset 修改。
- 凭据只写不读：UI 只能看到 `{set, source, writable}`。

### 8.2 隐私

- 诊断/导出默认脱敏：路径里的用户名、token、Key、URL query 中的 token 一律替换。
- 分享/导出由用户主动触发；不后台自动上传。
- 网络：除模型请求与用户明确同意的插件安装外不联网；插件安装显示来源与版本。

### 8.3 不跳转 DSH Go（硬约束）

- 二进制/资源里**不得**出现：`dshgo://`、`com.dshmobile.probe`、DSH Go 包名、`openDshGo` 一类桥接方法。
- 不 `startActivity` 到任何 DSH Go 页面；不使用 WebView 打开 Harness 网页版作为功能兜底。
- 所有功能页在本 App 内实现；需要"更多功能"时，入口指向**本 App 的设置/插件页**，而不是别的 App。
- 对外分享链接只用本产品的 URL Scheme（`dshfull://`）或普通分享；不伪造 DSH Go 深链。
- 验收见 acceptance-matrix.md 的 H 组（含静态扫描命令与运行时检测）。

### 8.4 失败时的"不坏状态"

- 运行时启动失败：App 仍可打开设置/诊断/关于；不写坏持久化文件；重试有退避。
- 频道断开：只读降级，不丢草稿（草稿只在本机内存/本地库）。
- 插件安装失败：保持旧 profile 有效；不半写配置。

---

## 9. 版本与兼容

| 项 | 值 |
|---|---|
| 宿主 App 版本 | 1.0.0（与 DSH 三条产品线同号，见品牌基线） |
| 运行时 | DSH 0.2.2-rc.1（payload 版本单独记，见 runtime-host.md） |
| SDK wire | protocol v1（`deepseek-harness-sdk-runtime`） |
| Host API | `host/1`，`host/hello` 返回 supported 版本；不兼容时 App 显示"需更新宿主/运行时" |
| profile | `dsh-full`，改名需同步 App 常量 |

兼容规则：

- Host API 只增不改：删字段/改语义必须 `host/2` 并保留 `host/1` 一个版本周期。
- 运行时升级后，若 SDK wire 变化超出 App 支持范围，**先拒绝启动会话**并给出可操作提示，不做"猜着兼容"。
- 插件/设置变更：`restart-required` 如实提示；HMR 关闭与 sdk-app 一致。
- 会话格式升级/迁移由运行时负责；App 不手改 JSONL。

---

## 10. 未决问题（实现前必须验证，不猜）

| # | 问题 | 验证方式 | 归属 |
|---|---|---|---|
| Q1 | proot 下 AF_UNIX 能否被 Kotlin 侧连上；不行就固定 127.0.0.1 + token | task-11 探针（启动最小 runtime 试着 bind/connect） | task-11 / 本文 §3.1 |
| Q2 | `initialize` 之后会话内**切模型**的确切 Host 方法（`sessionController` 模型选择 API 名称） | 读 `dsh-api-session-controller` 生成的 InvocationDescriptor；或 SDK 重新 initialize 新会话 | task-11 |
| Q3 | 文件附件"落工作区"的准入：走 `ctx.attachments` 还是普通 fs 写入 + 提示词路径 | 读 `dsh-attachment-local` 与 session-controller 的 `fileUploads` 契约 | 实现期 |
| Q4 | 团队/任务板服务的公开方法集（`ctx.agentTeams`） | `docs/subsystems/agent-team.md`（包内引用）+ 运行期探针 | task-11 |
| Q5 | 诊断 ZIP 导出是否可复用 `dsh-session-log-export` 的服务函数（而非浏览器路由） | 读该包 `lib` 导出；否则用会话 JSONL + 附件打包 | 实现期 |
| Q6 | 审批"超时"是否由服务端给 deadline | `dsh-user-approval` / `user-questions` 的 timed 语义 | 实现期 |

---

## 附录 A：SDK 通道方法/通知速查

- 请求（host→runtime）：`initialize`、`session/prompt`、`session/query`、`session/resume`、`session/wait`、`session/working-directory/get`、`session/working-directory/set`、`shutdown`。
- 请求（runtime→host）：`approval/request`、`user-question/ask`。
- 通知（runtime→host）：`session.event`、`session.status`、`session.query.completed`、`user-question.cancelled`、`subagent.started`、`subagent.finished`。
- 握手开关：`approvalRequests: true`；`capabilities.userQuestions: true`；`reasoningEffort`；`maxTokens`。
- 受支持命令：`/compact`、`/permission <preset>`、`/plan [off|message]`、`/goal [...]`；其余（含 `/model`）是普通消息。

## 附录 B：Host API 草案（`host/1`）

见 §3.3 表。分组：`session/*`、`model/*`、`fs/*`、`attachment/*`、`terminal/*`、`approval/*`、`plugin/*`、`skill/*`、`team/*`、`schedule/*`、`job/*`、`settings/*`、`credentials/*`、`diagnostics/*`、`lifecycle/*`、`hello`。
约定：换行 JSON-RPC 2.0；订阅帧带 `seq`；写操作带 `requestId` 幂等键；错误码枚举见 §3.3。

## 附录 C：与 task-10 / task-11 的接口

| 接口 | 提供方 | 本文档如何使用 |
|---|---|---|
| 运行时 payload 目录、启动命令、`DSH_HOME` 约定 | task-10 `runtime-host.md` | §3.1 进程模型、§5 启动页、§8.4 失败恢复直接引用，不重复细节 |
| 握手文件（端口/token/版本）格式 | task-10 定 | §3.5 读取它完成 Channel A/B 连接 |
| SDK framing / initialize 实测结论 | task-11 探针 | §3.2、Q1–Q6 的验证结果回填本文档 |
| 运行时退出码与日志路径 | task-10 / task-11 | 诊断页（S-18）展示 |

---

`DSH 1.0.0 · 爱偷懒的端 · https://lld09025.github.io/`
