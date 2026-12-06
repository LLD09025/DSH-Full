# Channel B · Host API 客户端（Android 侧）

> 代码：`app/src/com/aifenduan/dshfull/hostapi/`（纯 Java，可 JVM 单测）
> 协议对端：`host-plugin/`（Cordis 插件 `local-dsh-full-host`，见 `host-plugin/PROTOCOL.md`）
> 测试：`app/test/com/aifenduan/dshfull/hostapi/`，串行接入 `app/test.sh`

## 1. 边界

| 项 | 值 |
|---|---|
| 传输 | 本机回环 TCP（`127.0.0.1:<port>`）+ 换行分隔 JSON-RPC 2.0（`host/1`） |
| 握手文件（Android 侧） | `<filesDir>/dsh-home/host-handshake.json`（`HostHandshakeFiles.defaultFile`） |
| 握手文件（proot guest 侧） | `/root/.dsh/host-handshake.json`（`<filesDir>/dsh-home` 绑定到 `/root/.dsh`） |
| 环境变量 | `DSH_FULL_HOST_HANDSHAKE=/root/.dsh/host-handshake.json`（`ProotLaunchPlan.environment()` 设置） |
| 握手内容 | `{protocol:"host/1", transport:"tcp-jsonrpc-lines", host:"127.0.0.1", port:N, token:"…"}` |
| 认证 | 每个请求 `params.auth.token`；服务端校验后剥掉。客户端不打印、不落盘、不进异常消息 |
| 文件权限 | 握手文件必须 0600；`HostHandshakeFiles.read` 在能拿到 POSIX 权限时拒绝过宽权限 |

## 2. 类

- `HostHandshake`：严格解析 + 校验（协议/传输名、回环 host、端口、token 形状）。
  `describe()`/`toString()` 只输出 `token=<redacted:N>`；`token()` 仅给客户端填请求。
- `HostHandshakeFiles`：路径常量 `GUEST_PATH`、`defaultFile(filesDir)`、`read(file)`
  （缺失/空/超大/坏 JSON/权限过宽分别给结构化 `HostApiException`）。
- `HostApiClient`：连接维护 + 请求/应答 + 超时 + 重连 + 状态回调；实现
  `host/hello`、`host/lifecycle/status`、`host/fs/list|read|write`、
  `host/session/list|search`、`host/models/list`、`host/diagnostics/summary`。
- `HostApiException`：服务端固定码 `-32001/-3210x/-326xx` → 稳定名
  （`UNAUTHENTICATED`/`UNAVAILABLE`/…），本地码 `-3300x`（`TIMEOUT`/`DISCONNECTED`/
  `HANDSHAKE_INVALID`…）；`retryable()` 供 UI 决定自动重试还是提示用户。

## 3. 生命周期（与 SDK 通道并行）

```
DshApp.onCreate()
  └─ HostApiClient(fileProvider(defaultFile(filesDir))).start()
       ├─ 每轮重连都重读握手文件（运行时重启后 port/token 会变）
       ├─ 运行时未启动 / 握手文件未出现：CONNECTING → 退避重试（1s 起，指数到 10s）
       ├─ 就绪：READY + 自动 host/hello（缓存 protocol/方法数给状态栏）
       └─ 断开：RECONNECTING → 自动重连；挂起请求按 DISCONNECTED 失败（不重放）
DshRuntimeService：只订阅状态（不另起连接），广播 EXTRA_HOST_STATE/EXTRA_HOST_DETAIL
MainActivity：主界面第二行显示 `Host 通道 <state> · <endpoint> · host/1 · N 个方法`
```

单实例原则：运行时重启会换端口和 token，但 Android 侧始终只有 `DshApp` 持有的
一个 `HostApiClient`（local-kit 的 `HostApiClientAdapter` 也指向它）。

## 4. 线程安全与竞态

- 一个读线程顺序处理入站帧；写帧串行（`writeLock`）；请求 `id → CompletableFuture`。
- 请求超时由独立调度线程处理，超时后移除 pending 并按 `TIMEOUT` 失败。
- 断线竞态：读到 EOF 时先推进 `connectionEpoch` 并拒绝所有挂起请求；请求在写帧后
  发现 epoch 变化会立刻 `DISCONNECTED`，不会傻等到超时。
- 并发调用（多线程同时 `fsList`）通过单测验证。

## 5. 测试覆盖（本地 mock TCP server，`test.sh` 串行）

- 握手：合法解析、协议/传输/回环/端口/token 形状拒绝、缺失/空/超大文件、0644 权限拒绝、错误码映射表。
- 客户端：连接/hello、lifecycle、fs/list|read|write、session/list|search、models、diagnostics。
- 故障：认证失败 `-32001`、未知方法 `-32601`、宿主内部错误 `-32106` 且可重试、请求超时、
  断线后自动重连（服务端看到第二条连接）、无握手文件时永不 ready。
- 安全：`debugDescription()`/`statusLine()`/状态 detail/异常消息均不含 token；
  并发 6 线程 × 4 请求全部成功。
