import { randomBytes } from 'node:crypto'
import { createHostApi } from './host-api.js'
import { createHostServer } from './server.js'
import { createContextAdapters } from './adapters.js'
import { promises as fs } from 'node:fs'
import { dirname } from 'node:path'

export const name = 'local-dsh-full-host'

export { createHostApi } from './host-api.js'
export { createHostServer } from './server.js'
export { createContextAdapters } from './adapters.js'
export { ERRORS, PROTOCOL, RpcError } from './protocol.js'

function loggerFor(ctx) {
  return ctx?.logger ? ctx.logger('dsh-full-host') : console
}

async function atomicWriteJson(path, value) {
  await fs.mkdir(dirname(path), { recursive: true, mode: 0o700 })
  const temp = `${path}.tmp-${process.pid}`
  await fs.writeFile(temp, `${JSON.stringify(value)}\n`, { mode: 0o600 })
  await fs.rename(temp, path)
}

function configFromContext(ctx, pluginConfig = {}) {
  const injectedConfig = ctx?.get?.('dshFullHostConfig', { optional: true }) || {}
  const config = { ...injectedConfig, ...(pluginConfig || {}) }
  const token = typeof config.token === 'string' && config.token.length >= 24
    ? config.token
    : randomBytes(32).toString('base64url')
  return {
    token,
    host: '127.0.0.1',
    port: Number.isInteger(config.port) && config.port >= 0 && config.port <= 65535 ? config.port : 0,
    roots: config.roots || {},
    runtimeVersion: config.runtimeVersion,
    dshVersion: config.dshVersion,
    profile: config.profile || 'dsh-full',
    services: ctx?.get?.('dshFullHostServices', { optional: true }) || null,
    publishHandshake: typeof config.publishHandshake === 'function' ? config.publishHandshake : null,
    handshakeFile: typeof config.handshakeFile === 'string' && config.handshakeFile ? config.handshakeFile : process.env.DSH_FULL_HOST_HANDSHAKE || null,
  }
}

export const inject = ['sessionQuery', 'llm', 'workingDirectory']

export function apply(ctx, pluginConfig = {}) {
  const logger = loggerFor(ctx)
  const config = configFromContext(ctx, pluginConfig)
  if (!config.services) config.services = createContextAdapters(ctx).services
  let server

  const start = async () => {
    const registry = await createHostApi(config)
    server = createHostServer({ registry, token: config.token, host: config.host, port: config.port, logger })
    const address = await server.listen()
    const handshake = {
      protocol: 'host/1',
      transport: 'tcp-jsonrpc-lines',
      host: '127.0.0.1',
      port: address.port,
      token: config.token,
    }
    if (config.publishHandshake) await config.publishHandshake(handshake)
    if (config.handshakeFile) await atomicWriteJson(config.handshakeFile, handshake)
    logger?.info?.(`host/1 listening on 127.0.0.1:${address.port}`)
  }

  const stop = async () => {
    if (server) await server.close()
  }

  const task = start().catch((error) => {
    logger?.error?.(`host/1 failed to start: ${error?.message || error}`)
    throw error
  })

  if (typeof ctx?.effect === 'function') {
    ctx.effect(() => {
      void task
      return () => { void stop() }
    })
  } else if (typeof ctx?.on === 'function') {
    ctx.on('dispose', () => stop())
  }

  return { ready: task, stop }
}
