# `local-dsh-full-host` · Host API `host/1`

这是独立宿主 Channel B 的最小 Cordis 插件骨架。它只暴露本机回环 JSON-RPC 服务，不启动 Web UI，不依赖 DSH Go。

## 传输与认证

- TCP 只监听 `127.0.0.1`；端口默认传 `0`，由系统随机分配。
- UTF-8，每行一条 JSON-RPC 2.0 消息，以 `\n` 结束；单行上限 1 MiB。
- 每个请求的 `params.auth.token` 必须等于本次启动随机 token；比较使用 SHA-256 固定长度摘要 + `timingSafeEqual`。
- token 由宿主通过 `dshFullHostConfig.publishHandshake(handshake)` 写进 App 私有握手文件；插件本身不规定文件路径，也不把 token 写进日志或返回体。
- 通知（无 `id`）不返回响应；解析失败返回标准 JSON-RPC error。

请求：

```json
{"jsonrpc":"2.0","id":1,"method":"host/hello","params":{"auth":{"token":"<每次启动随机值>"}}}
```

响应：

```json
{"jsonrpc":"2.0","id":1,"result":{"protocol":"host/1","supported":["host/1"],"capabilities":["..."]}}
```

## 已注册方法（第一期）

| 方法 | 行为 |
|---|---|
| `host/hello` | 协议、运行时/profile 声明、方法目录、可用文件根目录；缺失版本返回 `null`，不猜。 |
| `host/lifecycle/status` | 当前插件进程的 running/since/uptime。 |
| `host/session/list` | 只调用注入的 `services.sessions.list(params)`。 |
| `host/session/search` | 只调用注入的 `services.sessions.search(params)`。 |
| `host/models/list` | 只调用注入的 `services.models.list(params)` 或 `catalog(params)`。 |
| `host/fs/list` | 列出白名单根目录内非符号链接项目。 |
| `host/fs/read` | 读取白名单内普通文件，默认 256 KiB、最多 1 MiB，可 `utf8` / `base64`。 |
| `host/fs/write` | 只写标记为 `writable:true` 的白名单根；不覆盖现有文件，除非 `overwrite:true`；最多 4 MiB。 |
| `host/diagnostics/summary` | Node/协议/服务可用性；若注入 diagnostics.summary，附加其脱敏结果。 |

会话、搜索或模型服务没有出现在 composition 时返回：

```json
{"jsonrpc":"2.0","id":2,"error":{"code":-32102,"message":"所需宿主服务不可用","data":{"kind":"unavailable","service":"sessions","retryable":false}}}
```

插件不会从会话日志、SQLite 文件或 Web 路由“凑”结果。

## 错误码

标准 JSON-RPC：`-32700` parse、`-32600` invalid request、`-32601` method not found、`-32602` invalid params。

Host 固定码：

| 数字 | 名称 |
|---:|---|
| -32001 | UNAUTHENTICATED |
| -32100 | BAD_REQUEST |
| -32101 | NOT_FOUND |
| -32102 | UNAVAILABLE |
| -32103 | CONFLICT |
| -32104 | POLICY_DENIED |
| -32105 | RESTART_REQUIRED |
| -32106 | INTERNAL |

## 文件根目录安全模型

宿主显式提供：

```js
ctx.dshFullHostConfig = {
  roots: {
    workspace: { path: '/absolute/workspace', writable: true },
    downloads: { path: '/absolute/downloads', writable: false },
  },
  publishHandshake(handshake) { /* 原子写入 App 私有 0600 文件 */ },
}
```

客户端必须传 `{root:"workspace", path:"relative/name.txt"}`。绝对路径、`.` / `..`、未知 root、跨根目录、路径链上的符号链接都拒绝。根目录只向客户端暴露 ID 和可写性，不返回主机绝对路径。

## 服务适配

本骨架不硬编码尚未验证的 DSH Host 服务名。composition 负责把已验证适配器挂到：

```js
ctx.dshFullHostServices = {
  sessions: { list, search },
  models: { list },
  diagnostics: { summary },
}
```

缺方法与缺服务都返回 structured `UNAVAILABLE`。后续确认真实服务后只替换适配层，不改 wire contract。

## 测试

```bash
cd dsh-full/host-plugin
npm test
```

mock 测试覆盖认证、framing、hello/status、服务缺失 unavailable、服务注入透传、文件根目录/只读/遍历/符号链接防护、诊断秘密字段脱敏。
