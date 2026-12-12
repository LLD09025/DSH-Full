import { createFsApi } from './fs-roots.js'
import { ERRORS, PROTOCOL, RpcError, createMethodRegistry, unavailable } from './protocol.js'
import { createPhoneMethods } from './phone.js'
import { spawn } from 'node:child_process'

function object(value, name = 'params') {
  if (!value || typeof value !== 'object' || Array.isArray(value)) {
    throw new RpcError(ERRORS.BAD_REQUEST, `${name} 必须是对象`, { kind: 'bad_request' })
  }
  return value
}

function safeService(services, key) {
  return services?.[key] || null
}

function findMethod(target, names) {
  for (const name of names) {
    if (typeof target?.[name] === 'function') return target[name].bind(target)
  }
  return null
}

function service(services, key) {
  const value = services?.[key]
  if (!value) throw unavailable(key)
  return value
}

function method(target, names, serviceName) {
  for (const name of names) {
    if (typeof target?.[name] === 'function') return target[name].bind(target)
  }
  throw unavailable(serviceName)
}

function safeDiagnostics(value) {
  if (!value || typeof value !== 'object') return value
  const secret = /token|key|secret|credential|password/i
  if (Array.isArray(value)) return value.map(safeDiagnostics)
  const out = {}
  for (const [key, row] of Object.entries(value)) {
    if (secret.test(key)) continue
    out[key] = safeDiagnostics(row)
  }
  return out
}

const MAX_TERMINAL_BYTES = 256 * 1024
const MAX_TERMINAL_TIMEOUT_MS = 120000

function workspaceRoot(options) {
  const workspace = options?.roots?.workspace
  const path = typeof workspace === 'string' ? workspace : workspace?.path
  return typeof path === 'string' && path ? path : process.cwd()
}

export async function createHostApi(options = {}) {
  const services = options.services || {}
  const registry = createMethodRegistry()
  const startedAt = options.startedAt || new Date()
  const fsApi = await createFsApi(options.roots || {})

  registry.register('host/hello', async () => ({
    protocol: PROTOCOL,
    supported: [PROTOCOL],
    runtimeVersion: options.runtimeVersion || null,
    dshVersion: options.dshVersion || null,
    profile: options.profile || null,
    since: startedAt.toISOString(),
    capabilities: registry.names(),
    fsRoots: fsApi.describe(),
  }))

  registry.register('host/lifecycle/status', async () => ({
    state: 'running',
    since: startedAt.toISOString(),
    uptimeMs: Math.max(0, Date.now() - startedAt.getTime()),
    protocol: PROTOCOL,
  }))

  registry.register('host/session/list', async (params) => {
    // 先试实时会话（新建的会话立刻可见），再回落到历史查询
    if (services.liveSessions) {
      try {
        const live = await services.liveSessions.list()
        if (live && Array.isArray(live.items) && live.items.length > 0) return live
      } catch {
        // 回落到历史查询
      }
    }
    const target = service(services, 'sessions')
    return await method(target, ['list'], 'sessions')(object(params))
  })

  registry.register('host/session/create', async (params) => {
    const target = service(services, 'liveSessions')
    return await method(target, ['create'], 'liveSessions.create')(object(params))
  })

  registry.register('host/session/get', async (params) => {
    const target = service(services, 'liveSessions')
    return await method(target, ['get'], 'liveSessions.get')(object(params))
  })

  registry.register('host/plugins/list', async (params) => {
    const target = service(services, 'plugins')
    return await method(target, ['list'], 'plugins')(object(params))
  })

  registry.register('host/plugins/bundles', async () => {
    const target = service(services, 'plugins')
    return await method(target, ['bundles'], 'plugins.bundles')()
  })

  registry.register('host/plugins/registries', async () => {
    const target = service(services, 'plugins')
    return await method(target, ['registries'], 'plugins.registries')()
  })

  registry.register('host/plugins/install', async (params) => {
    const target = service(services, 'plugins')
    return await method(target, ['install'], 'plugins.install')(object(params))
  })

  registry.register('host/plugins/remove', async (params) => {
    const target = service(services, 'plugins')
    return await method(target, ['remove'], 'plugins.remove')(object(params))
  })

  registry.register('host/plugins/set-enabled', async (params) => {
    const target = service(services, 'plugins')
    return await method(target, ['setEnabled'], 'plugins.setEnabled')(object(params))
  })

  registry.register('host/skills/list', async (params) => {
    const target = service(services, 'skills')
    return await method(target, ['list'], 'skills')(object(params))
  })

  registry.register('host/skills/get', async (params) => {
    const target = service(services, 'skills')
    return await method(target, ['get'], 'skills.get')(object(params))
  })

  registry.register('host/session/search', async (params) => {
    const body = object(params)
    const query = String(body.q ?? body.query ?? '').trim()
    const target = safeService(services, 'sessions')
    const search = target ? findMethod(target, ['search']) : null
    if (search) {
      try {
        const result = await search(body)
        return { mode: 'fulltext', ...(result || {}) }
      } catch {
        // 后端没挂载时回落到本地过滤，并如实标注
      }
    }
    if (!services.liveSessions) throw unavailable('sessions')
    const source = await services.liveSessions.list()
    const rows = (source?.items || []).filter(row => JSON.stringify(row).toLowerCase().includes(query.toLowerCase()))
    return { mode: 'filter', items: rows, next: null,
      note: '运行时没有挂载全文搜索后端；这里是对会话元数据的本地过滤，不是全文检索' }
  })

  registry.register('host/models/list', async (params) => {
    const target = service(services, 'models')
    return await method(target, ['list', 'catalog'], 'models')(object(params))
  })

  registry.register('host/fs/list', async (params) => await fsApi.list(object(params)))
  registry.register('host/fs/read', async (params) => await fsApi.read(object(params)))
  registry.register('host/fs/write', async (params) => await fsApi.write(object(params)))
  registry.register('host/fs/rename', async (params) => await fsApi.rename(object(params)))
  registry.register('host/fs/delete', async (params) => await fsApi.remove(object(params)))

  // 终端：在运行时（guest）里真实执行命令。不是 PTY，输出一次性返回并截断。
  registry.register('host/terminal/capabilities', async () => ({
    exec: true, pty: false,
    cwd: workspaceRoot(options),
    note: '一次性命令执行：stdout/stderr 返回后截断，不提供交互式 PTY',
    maxOutputBytes: MAX_TERMINAL_BYTES,
    maxTimeoutMs: MAX_TERMINAL_TIMEOUT_MS,
  }))

  registry.register('host/terminal/exec', async (params) => {
    const body = object(params)
    const command = typeof body.command === 'string' ? body.command.trim() : ''
    if (!command) throw new RpcError(ERRORS.BAD_REQUEST, 'command 不能为空', { kind: 'bad_request' })
    if (command.length > 8192) throw new RpcError(ERRORS.BAD_REQUEST, 'command 太长', { kind: 'bad_request' })
    const cwd = typeof body.cwd === 'string' && body.cwd ? body.cwd : workspaceRoot(options)
    const timeoutMs = Math.max(1000, Math.min(MAX_TERMINAL_TIMEOUT_MS,
      Number.isFinite(Number(body.timeoutMs)) ? Number(body.timeoutMs) : 30000))
    const started = Date.now()
    return await new Promise((resolve) => {
      const child = spawn('/bin/sh', ['-c', command], {
        cwd, env: { ...process.env, TERM: 'dumb' }, stdio: ['ignore', 'pipe', 'pipe'],
      })
      let stdout = ''
      let stderr = ''
      let truncated = false
      const collect = (target, chunk) => {
        if (target.length >= MAX_TERMINAL_BYTES) { truncated = true; return target }
        const next = target + chunk.toString('utf8')
        if (next.length > MAX_TERMINAL_BYTES) { truncated = true; return next.slice(0, MAX_TERMINAL_BYTES) }
        return next
      }
      child.stdout.on('data', (chunk) => { stdout = collect(stdout, chunk) })
      child.stderr.on('data', (chunk) => { stderr = collect(stderr, chunk) })
      let finished = false
      const timer = setTimeout(() => {
        if (finished) return
        finished = true
        try { child.kill('SIGKILL') } catch {}
        resolve({ exitCode: null, signal: 'SIGKILL', timedOut: true, stdout, stderr,
          truncated, durationMs: Date.now() - started, cwd, command })
      }, timeoutMs)
      const done = (code, signal) => {
        if (finished) return
        finished = true
        clearTimeout(timer)
        resolve({ exitCode: code, signal: signal ?? null, timedOut: false, stdout, stderr,
          truncated, durationMs: Date.now() - started, cwd, command })
      }
      child.on('error', (error) => {
        if (finished) return
        finished = true
        clearTimeout(timer)
        resolve({ exitCode: null, signal: null, timedOut: false, stdout, stderr: stderr + String(error?.message || error),
          truncated, durationMs: Date.now() - started, cwd, command, spawnError: true })
      })
      child.on('close', done)
    })
  })

  const guarded = (serviceName, key, methodName) => async (params) => {
    const target = safeService(services, key)
    if (!target) throw unavailable(serviceName)
    const fn = findMethod(target, [methodName])
    if (!fn) throw unavailable(serviceName)
    try {
      return await fn(params ? object(params) : undefined)
    } catch (error) {
      throw unavailable(serviceName)
    }
  }
  registry.register('host/schedules/list', guarded('schedule', 'schedules', 'list'))
  registry.register('host/schedules/create', guarded('schedule', 'schedules', 'create'))
  registry.register('host/schedules/cancel', guarded('schedule', 'schedules', 'cancel'))
  registry.register('host/team/list', guarded('agentTeams', 'agentTeams', 'list'))

  registry.register('host/tools/list', async () => await method(service(services, 'toolsCatalog'), ['list'], 'tools')())
  registry.register('host/commands/list', async () => await method(service(services, 'commandsCatalog'), ['list'], 'commands')())
  registry.register('host/credentials/status', async () => await method(service(services, 'credentialsStatus'), ['list'], 'credentials')())

  registry.register('host/diagnostics/summary', async (params) => {
    const target = service(services, 'diagnostics')
    const extra = await method(target, ['summary'], 'diagnostics')(object(params))
    return {
      protocol: PROTOCOL,
      state: 'running',
      since: startedAt.toISOString(),
      uptimeMs: Math.max(0, Date.now() - startedAt.getTime()),
      memory: process.memoryUsage(),
      versions: {
        node: process.version,
        runtime: options.runtimeVersion || null,
        dsh: options.dshVersion || null,
      },
      host: safeDiagnostics(extra),
    }
  })

  return registry
}
