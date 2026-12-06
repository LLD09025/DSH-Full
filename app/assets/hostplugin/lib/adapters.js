import { ERRORS, RpcError } from './protocol.js'
import { join } from 'node:path'
function summarizeValue(value) {
  if (value === undefined || value === null) return value
  if (Array.isArray(value)) return { array: value.length, sample: value[0] ?? null }
  if (typeof value === 'object') {
    const keys = Object.keys(value).slice(0, 12)
    const out = {}
    for (const key of keys) {
      const item = value[key]
      out[key] = typeof item === 'function' ? 'function' : (item === null || typeof item !== 'object' ? item : '[object]')
    }
    return out
  }
  return value
}

function requireService(ctx, name) {
  const value = getService(ctx, name)
  if (!value) {
    throw new RpcError(ERRORS.UNAVAILABLE, '运行时服务尚未就绪：' + name, { kind: 'unavailable', service: name })
  }
  return value
}

function getService(ctx, name) {
  try { return ctx?.get?.(name, { optional: true }) ?? null } catch { return null }
}

function firstFunction(target, names) {
  for (const name of names) if (typeof target?.[name] === 'function') return target[name].bind(target)
  return null
}

export function createContextAdapters(ctx) {
  const sessionQuery = getService(ctx, 'sessionQuery')
  const sessionController = getService(ctx, 'sessionController')
  const llm = getService(ctx, 'llm')
  const workingDirectory = getService(ctx, 'workingDirectory')

  const listSessions = firstFunction(sessionQuery, ['listSessions']) || firstFunction(sessionController, ['list'])
  const searchSessions = firstFunction(sessionQuery, ['searchSessions']) || firstFunction(sessionController, ['search'])
  const listProviders = firstFunction(llm, ['listProviders'])
  const listModels = firstFunction(llm, ['listModels'])

  const services = {}
  if (listSessions || searchSessions) {
    services.sessions = {
      ...(listSessions ? { async list(params = {}) {
        const rows = await listSessions(params.signal)
        return Array.isArray(rows) ? { items: rows, next: null } : rows
      } } : {}),
      ...(searchSessions ? { async search(params = {}) {
        return await searchSessions({ query: params.q ?? params.query ?? '', limit: params.limit, cursor: params.cursor }, params.signal)
      } } : {}),
    }
  }
  if (listProviders && listModels) {
    services.models = { async list() {
      const providers = listProviders()
      return { providers: await Promise.all(providers.map(async provider => ({ ...provider, models: await listModels(provider.id) }))) }
    } }
  }
  // 探测用：列出 ctx 上真实存在的服务及其方法名（不发外网、不读数据）
  const candidateNames = ['sessionQuery','sessionController','session','sessions','llm','workingDirectory',
    'plugins','pluginManager','skills','tools','commands','credentials','models','automation',
    'schedules','team','subagents','fs','terminal','shell','workspace','host','agent','goal','permission']
  services.liveSessions = {
    async list() {
      const live = requireService(ctx, 'sessions')
      const rows = live.list() || []
      return { items: rows.map(row => ({
        id: row?.id ?? row?.sessionId ?? null,
        cwd: row?.meta?.cwd ?? row?.cwd ?? null,
        live: true,
      })), next: null }
    },
    async create(params = {}) {
      const live = requireService(ctx, 'sessions')
      const id = typeof params.id === 'string' && params.id ? params.id : 'session-' + Date.now().toString(36)
      const session = live.create(id, { meta: { cwd: params.cwd || process.cwd() } })
      return { id: session?.id ?? id, cwd: params.cwd || process.cwd() }
    },
    async get(params = {}) {
      const live = requireService(ctx, 'sessions')
      const row = live.get(params.id)
      if (!row) throw Object.assign(new Error('会话不存在：' + params.id), { kind: 'not_found' })
      return { id: row.id ?? params.id, live: true }
    },
  }

  services.plugins = {
    async list() {
      const manager = requireService(ctx, 'pluginManager')
      if (typeof manager.listPlugins !== 'function') {
        throw new RpcError(ERRORS.UNAVAILABLE, '运行时没有 listPlugins', { kind: 'unavailable', service: 'pluginManager' })
      }
      const rows = await manager.listPlugins()
      const items = (rows || []).map(row => ({
        id: row?.entryId ?? row?.id ?? null,
        name: row?.moduleName ?? row?.name ?? null,
        enabled: row?.enabled === true,
        phase: row?.fiberPhase ?? null,
        readOnlyReason: row?.readOnlyReason ?? null,
      }))
      return { items, count: items.length }
    },
    async bundles() {
      const manager = requireService(ctx, 'pluginManager')
      if (typeof manager.listBundles !== 'function') {
        throw new RpcError(ERRORS.UNAVAILABLE, '运行时没有 listBundles', { kind: 'unavailable', service: 'pluginManager' })
      }
      const rows = await manager.listBundles()
      const items = (rows || []).map(row => ({
        id: row?.packageName ?? row?.name ?? row?.id ?? null,
        name: row?.name ?? row?.packageName ?? row?.id ?? null,
        version: row?.version ?? null,
        installed: row?.installed !== false,
        enabled: row?.enabled === true,
        kind: row?.kind ?? null,
      }))
      return { items, count: items.length }
    },
    async registries() {
      const manager = requireService(ctx, 'pluginManager')
      if (typeof manager.registries !== 'function') {
        throw new RpcError(ERRORS.UNAVAILABLE, '运行时没有 registries', { kind: 'unavailable', service: 'pluginManager' })
      }
      let rows
      try {
        rows = await manager.registries()
      } catch (error) {
        throw new RpcError(ERRORS.UNAVAILABLE, '运行时没有可用的插件渠道（registries 调用失败）', { kind: 'unavailable', service: 'pluginManager' })
      }
      const items = (rows || []).map(row => ({
        id: row?.id ?? row?.name ?? null,
        url: row?.url ?? row?.registry ?? null,
      }))
      return { items, count: items.length }
    },
    async install(params = {}) {
      const manager = requireService(ctx, 'pluginManager')
      const spec = typeof params.spec === 'string' ? params.spec.trim() : ''
      if (!spec) throw new RpcError(ERRORS.BAD_REQUEST, 'spec 不能为空', { kind: 'bad_request' })
      if (typeof manager.installBundle !== 'function') {
        throw new RpcError(ERRORS.UNAVAILABLE, '运行时没有 installBundle', { kind: 'unavailable', service: 'pluginManager' })
      }
      const result = await manager.installBundle(spec)
      if (typeof manager.waitForInstall === 'function') {
        try { await manager.waitForInstall(result) } catch {}
      }
      return { spec, result: typeof result === 'object' ? result : { ok: true } }
    },
    async remove(params = {}) {
      const manager = requireService(ctx, 'pluginManager')
      const spec = typeof params.spec === 'string' ? params.spec.trim() : ''
      if (!spec) throw new RpcError(ERRORS.BAD_REQUEST, 'spec 不能为空', { kind: 'bad_request' })
      if (typeof manager.removeBundle !== 'function') {
        throw new RpcError(ERRORS.UNAVAILABLE, '运行时没有 removeBundle', { kind: 'unavailable', service: 'pluginManager' })
      }
      await manager.removeBundle(spec)
      return { spec, removed: true }
    },
    async setEnabled(params = {}) {
      const manager = requireService(ctx, 'pluginManager')
      if (typeof manager.setPluginEnabled !== 'function') {
        throw new RpcError(ERRORS.UNAVAILABLE, '运行时没有 setPluginEnabled', { kind: 'unavailable', service: 'pluginManager' })
      }
      await manager.setPluginEnabled(params.id, params.enabled === true)
      return { id: params.id, enabled: params.enabled === true }
    },
  }

  services.skills = {
    async list() {
      const registry = requireService(ctx, 'skills')
      if (typeof registry.list !== 'function') {
        throw new RpcError(ERRORS.UNAVAILABLE, '运行时没有 skills.list', { kind: 'unavailable', service: 'skills' })
      }
      const rows = await registry.list()
      const items = (rows || []).map(row => ({
        name: row?.name ?? row?.id ?? null,
        description: row?.description ?? row?.summary ?? null,
        source: row?.source ?? row?.provider ?? null,
      }))
      return { items, count: items.length }
    },
  }

  // 工具清单：ctx.tools.definitions/schemas（真实注册表）
  services.toolsCatalog = {
    async list() {
      const tools = requireService(ctx, 'tools')
      let rows = null
      try { rows = typeof tools.definitions === 'function' ? await tools.definitions() : null } catch { rows = null }
      if (rows == null) {
        try { rows = typeof tools.schemas === 'function' ? await tools.schemas() : null } catch { rows = null }
      }
      const items = (Array.isArray(rows) ? rows : Object.values(rows || {})).map(row => ({
        name: row?.name ?? row?.id ?? null,
        description: row?.description ?? row?.summary ?? null,
      })).filter(row => row.name)
      return { items, count: items.length }
    },
  }

  // 斜杠命令清单：ctx.commands.list
  services.commandsCatalog = {
    async list() {
      const commands = requireService(ctx, 'commands')
      if (typeof commands.list !== 'function') {
        throw new RpcError(ERRORS.UNAVAILABLE, '运行时没有 commands.list', { kind: 'unavailable', service: 'commands' })
      }
      const rows = await commands.list()
      const items = (rows || []).map(row => ({
        name: row?.name ?? row?.id ?? null,
        description: row?.description ?? row?.summary ?? null,
        argumentHint: row?.argumentHint ?? null,
      })).filter(row => row.name)
      return { items, count: items.length }
    },
  }

  // 凭据状态：只报名字与是否存在，绝不返回密钥
  services.credentialsStatus = {
    async list() {
      const credentials = requireService(ctx, 'credentials')
      const names = new Set()
      try {
        if (typeof credentials.listRecords === 'function') {
          for (const row of (await credentials.listRecords()) || []) {
            const name = row?.ref ?? row?.name ?? row?.id
            if (name) names.add(String(name))
          }
        }
      } catch {}
      try {
        if (typeof credentials.describe === 'function') {
          const rows = await credentials.describe()
          for (const row of (rows || [])) {
            const name = row?.ref ?? row?.name ?? row?.id
            if (name) names.add(String(name))
          }
        }
      } catch {}
      return { refs: [...names], count: names.size }
    },
  }

  // 定时任务：ctx.schedule（dsh-schedule，sdk-app 已挂载）
  services.schedules = {
    async list() {
      const schedule = requireService(ctx, 'schedule')
      const rows = await schedule.list()
      const items = (rows || []).map(row => ({
        id: row?.id ?? row?.taskId ?? null,
        name: row?.name ?? row?.title ?? null,
        rrule: row?.rrule ?? row?.rule ?? null,
        enabled: row?.enabled !== false,
        nextAt: row?.nextAt ?? row?.next ?? null,
        target: row?.target ?? row?.sessionId ?? null,
      }))
      return { items, count: items.length }
    },
    async create(params = {}) {
      const schedule = requireService(ctx, 'schedule')
      const result = await schedule.create(params)
      return { created: true, result: result ?? null }
    },
    async cancel(params = {}) {
      const schedule = requireService(ctx, 'schedule')
      const id = params.id
      if (!id) throw new RpcError(ERRORS.BAD_REQUEST, 'cancel 需要 id', { kind: 'bad_request' })
      if (typeof schedule.deleteInactive === 'function') {
        await schedule.deleteInactive(id)
      } else if (typeof schedule.edit === 'function') {
        await schedule.edit(id, { enabled: false })
      } else {
        throw new RpcError(ERRORS.UNAVAILABLE, '运行时没有可用的删除接口', { kind: 'unavailable', service: 'schedule' })
      }
      return { id, cancelled: true }
    },
  }

  // 智能体团队：ctx.agentTeams（实验包，若组合里没挂载则如实不可用）
  services.agentTeams = {
    async list() {
      const teams = requireService(ctx, 'agentTeams')
      const fn = teams.list || teams.listTeams || teams.roster
      if (typeof fn !== 'function') {
        throw new RpcError(ERRORS.UNAVAILABLE, '运行时没有 agentTeams.list', { kind: 'unavailable', service: 'agentTeams' })
      }
      const rows = await fn.call(teams)
      const items = (rows || []).map(row => ({
        id: row?.id ?? row?.sessionId ?? null,
        name: row?.name ?? row?.title ?? null,
        members: Array.isArray(row?.members) ? row.members.length : (row?.memberCount ?? null),
        phase: row?.phase ?? row?.status ?? null,
      }))
      return { items, count: items.length }
    },
  }

  services.diagnostics = { async summary() {
    return {
      adapters: {
        sessionQuery: !!sessionQuery,
        sessionController: !!sessionController,
        llm: !!llm,
        workingDirectory: !!workingDirectory,
      },
      cwd: process.cwd(),
    }
  } }
  return { services, detected: services.diagnostics.summary() }
}
