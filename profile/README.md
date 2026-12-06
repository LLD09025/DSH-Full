# dsh-full 独立 SDK profile

本模板只组合：

1. `@deepseek-ai/dsh-base`
2. `@deepseek-ai/dsh-sdk-app`
3. profile-relative `local-dsh-full-host`

它不读取、复制或依赖 `~/.dsh/profiles/web`。

## 安装到独立 DSH_HOME

```sh
node install-profile.mjs --home /path/to/dsh-home
DSH_HOME=/path/to/dsh-home \
DSH_FULL_HOST_HANDSHAKE=/path/to/private/host.json \
dsh --profile dsh-full
```

`install-profile.mjs` 复制 profile 模板与 host 插件到目标 profile，并创建 profile-local `node_modules/local-dsh-full-host` 链接。生产 payload 中依赖仍是 `file:./plugins/local-dsh-full-host`，不含开发机绝对路径。

## 真实 smoke

```sh
node smoke.mjs
```

测试创建临时 `DSH_HOME`，实际启动 `/usr/local/bin/dsh --profile dsh-full`，并要求：

- stdio JSON-RPC `initialize` 成功返回 `deepseek-harness-sdk-runtime`；
- host 握手文件以 `0600` 原子写入；
- 独立 TCP host/1 的 `host/hello` 成功；
- `host/lifecycle/status` 返回 running；
- `host/fs/list` 从配置的真实 workspace 根返回条目；
- SDK `shutdown` 后进程以 0 退出。

host adapter 工厂探测 `ctx.sessionQuery`、`ctx.sessionController`、`ctx.llm`、`ctx.workingDirectory`。SDK composition 缺少的可选服务不会伪造：对应 host 方法返回 structured unavailable。
