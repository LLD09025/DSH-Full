import assert from 'node:assert/strict'
import { mkdtemp, mkdir, readFile, rm, symlink, writeFile } from 'node:fs/promises'
import net from 'node:net'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { createContextAdapters, createHostApi, createHostServer, ERRORS } from '../lib/index.js'

const TOKEN = 'mock-token-with-at-least-twenty-four-chars'

async function fixture(options = {}) {
  const dir = await mkdtemp(path.join(os.tmpdir(), 'dsh-host-test-'))
  const writable = path.join(dir, 'writable')
  const readonly = path.join(dir, 'readonly')
  await mkdir(writable)
  await mkdir(readonly)
  await writeFile(path.join(readonly, 'hello.txt'), 'hello host')
  const registry = await createHostApi({
    startedAt: new Date('2026-12-05T00:00:00.000Z'),
    runtimeVersion: 'test-runtime',
    dshVersion: 'test-dsh',
    profile: 'test',
    roots: {
      workspace: { path: writable, writable: true },
      docs: { path: readonly, writable: false },
    },
    services: options.services || {},
  })
  const server = createHostServer({ registry, token: TOKEN, logger: { error() {} } })
  const address = await server.listen()
  return {
    dir, writable, readonly, registry, server, address,
    async close() {
      await server.close()
      await rm(dir, { recursive: true, force: true })
    },
  }
}

async function rpc(address, frame) {
  return await new Promise((resolve, reject) => {
    const socket = net.createConnection({ host: '127.0.0.1', port: address.port })
    let buffer = ''
    socket.setEncoding('utf8')
    socket.once('error', reject)
    socket.on('data', (chunk) => {
      buffer += chunk
      const at = buffer.indexOf('\n')
      if (at < 0) return
      socket.end()
      try { resolve(JSON.parse(buffer.slice(0, at))) } catch (error) { reject(error) }
    })
    socket.once('connect', () => socket.write(`${JSON.stringify(frame)}\n`))
  })
}

function request(id, method, params = {}) {
  return { jsonrpc: '2.0', id, method, params: { ...params, auth: { token: TOKEN } } }
}

test('hello and lifecycle/status return verifiable host facts', async (t) => {
  const fx = await fixture(); t.after(() => fx.close())
  const hello = await rpc(fx.address, request(1, 'host/hello'))
  assert.equal(hello.result.protocol, 'host/1')
  assert.equal(hello.result.runtimeVersion, 'test-runtime')
  assert.deepEqual(hello.result.fsRoots, [{ id: 'workspace', writable: true }, { id: 'docs', writable: false }])
  assert.ok(hello.result.capabilities.includes('host/fs/read'))
  const status = await rpc(fx.address, request(2, 'host/lifecycle/status'))
  assert.equal(status.result.state, 'running')
  assert.equal(status.result.protocol, 'host/1')
})

test('authentication is required and token is never echoed', async (t) => {
  const fx = await fixture(); t.after(() => fx.close())
  const reply = await rpc(fx.address, { jsonrpc: '2.0', id: 3, method: 'host/hello', params: {} })
  assert.equal(reply.error.code, ERRORS.UNAUTHENTICATED)
  assert.equal(JSON.stringify(reply).includes(TOKEN), false)
})

test('missing optional services return structured unavailable', async (t) => {
  const fx = await fixture(); t.after(() => fx.close())
  for (const [id, method, service] of [[4, 'host/session/list', 'sessions'], [5, 'host/session/search', 'sessions'], [6, 'host/models/list', 'models']]) {
    const reply = await rpc(fx.address, request(id, method))
    assert.equal(reply.error.code, ERRORS.UNAVAILABLE)
    assert.equal(reply.error.data.kind, 'unavailable')
    assert.equal(reply.error.data.service, service)
  }
})

test('provided session/model mocks are called, not synthesized', async (t) => {
  const calls = []
  const services = {
    sessions: {
      async list(params) { calls.push(['list', params]); return { items: [{ id: 's1', title: 'mock' }], next: null } },
      async search(params) { calls.push(['search', params]); return { hits: [{ id: 's1', excerpt: params.q }], next: null } },
    },
    models: { async list() { calls.push(['models']); return { providers: [{ id: 'mock', models: [{ id: 'm1' }] }] } } },
  }
  const fx = await fixture({ services }); t.after(() => fx.close())
  assert.equal((await rpc(fx.address, request(7, 'host/session/list', { limit: 10 }))).result.items[0].id, 's1')
  assert.equal((await rpc(fx.address, request(8, 'host/session/search', { q: 'needle' }))).result.hits[0].excerpt, 'needle')
  assert.equal((await rpc(fx.address, request(9, 'host/models/list'))).result.providers[0].id, 'mock')
  assert.deepEqual(calls, [['list', { limit: 10 }], ['search', { q: 'needle' }], ['models']])
})

test('filesystem API enforces roots, read-only policy and traversal/symlink fences', async (t) => {
  const fx = await fixture(); t.after(() => fx.close())
  const read = await rpc(fx.address, request(10, 'host/fs/read', { root: 'docs', path: 'hello.txt' }))
  assert.equal(read.result.content, 'hello host')
  const list = await rpc(fx.address, request(11, 'host/fs/list', { root: 'docs', path: '' }))
  assert.equal(list.result.entries[0].name, 'hello.txt')
  const write = await rpc(fx.address, request(12, 'host/fs/write', { root: 'workspace', path: 'note.txt', content: 'saved' }))
  assert.equal(write.result.bytes, 5)
  assert.equal(await readFile(path.join(fx.writable, 'note.txt'), 'utf8'), 'saved')
  assert.equal((await rpc(fx.address, request(13, 'host/fs/write', { root: 'docs', path: 'x', content: 'no' }))).error.code, ERRORS.POLICY_DENIED)
  assert.equal((await rpc(fx.address, request(14, 'host/fs/read', { root: 'docs', path: '../outside' }))).error.code, ERRORS.BAD_REQUEST)
  assert.equal((await rpc(fx.address, request(15, 'host/fs/read', { root: 'unknown', path: '' }))).error.code, ERRORS.BAD_REQUEST)
  await symlink('/etc', path.join(fx.readonly, 'escape'))
  assert.equal((await rpc(fx.address, request(16, 'host/fs/read', { root: 'docs', path: 'escape/passwd' }))).error.code, ERRORS.BAD_REQUEST)
})

test('context adapter uses detected real services and does not synthesize missing ones', async () => {
  const ctx = { get(name) {
    return {
      sessionQuery: { async listSessions() { return [{ header: { id: 'real' } }] } },
      llm: { listProviders() { return [{ id: 'p1' }] }, async listModels() { return [{ id: 'm1' }] } },
      workingDirectory: { defaultDirectory: '/workspace' },
    }[name]
  } }
  const { services } = createContextAdapters(ctx)
  assert.equal((await services.sessions.list()).items[0].header.id, 'real')
  assert.equal((await services.models.list()).providers[0].models[0].id, 'm1')
  assert.equal(services.sessions.search, undefined)
  assert.deepEqual((await services.diagnostics.summary()).adapters, { sessionQuery: true, sessionController: false, llm: true, workingDirectory: true })
})

test('diagnostics service is required and its summary is redacted', async (t) => {
  const missing = await fixture(); t.after(() => missing.close())
  const unavailable = await rpc(missing.address, request(17, 'host/diagnostics/summary'))
  assert.equal(unavailable.error.code, ERRORS.UNAVAILABLE)
  assert.equal(unavailable.error.data.service, 'diagnostics')

  const services = { diagnostics: { async summary() { return { engine: 'ok', apiKey: 'secret', nested: { token: 'secret', visible: 1 } } } } }
  const fx = await fixture({ services }); t.after(() => fx.close())
  const reply = await rpc(fx.address, request(18, 'host/diagnostics/summary'))
  assert.equal(reply.result.host.engine, 'ok')
  assert.equal(reply.result.host.apiKey, undefined)
  assert.deepEqual(reply.result.host.nested, { visible: 1 })
})
