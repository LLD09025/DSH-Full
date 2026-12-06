#!/usr/bin/env node
import { spawn } from 'node:child_process'
import { promises as fs } from 'node:fs'
import net from 'node:net'
import os from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const temp = await fs.mkdtemp(join(os.tmpdir(), 'dsh-full-profile-'))
const handshakeFile = join(temp, 'host-handshake.json')
let child
const wait = ms => new Promise(r => setTimeout(r, ms))
async function waitFile(path, timeoutMs = 30000) {
  const until = Date.now() + timeoutMs
  while (Date.now() < until) { try { return JSON.parse(await fs.readFile(path, 'utf8')) } catch {} await wait(50) }
  throw new Error(`timed out waiting for ${path}`)
}
async function hostRpc(handshake, id, method, params = {}) {
  return await new Promise((resolve, reject) => {
    const socket = net.createConnection({ host: handshake.host, port: handshake.port })
    let buffer = ''
    socket.setEncoding('utf8'); socket.once('error', reject)
    socket.once('connect', () => socket.write(`${JSON.stringify({ jsonrpc: '2.0', id, method, params: { ...params, auth: { token: handshake.token } } })}\n`))
    socket.on('data', chunk => { buffer += chunk; const at = buffer.indexOf('\n'); if (at < 0) return; socket.end(); resolve(JSON.parse(buffer.slice(0, at))) })
  })
}
try {
  await new Promise((resolve, reject) => {
    const installer = spawn(process.execPath, [join(here, 'install-profile.mjs'), '--home', temp], { stdio: 'inherit' })
    installer.once('error', reject); installer.once('exit', code => code === 0 ? resolve() : reject(new Error(`installer exited ${code}`)))
  })
  const env = { ...process.env, DSH_HOME: temp, DSH_FULL_HOST_HANDSHAKE: handshakeFile, DSH_TELEMETRY_DISABLED: '1', DSH_PERMISSION_MODE: 'danger-full-access' }
  child = spawn('/usr/local/bin/dsh', ['--profile', 'dsh-full'], { cwd: here, env, stdio: ['pipe', 'pipe', 'pipe'] })
  child.stderr.setEncoding('utf8'); let stderr = ''; child.stderr.on('data', chunk => stderr += chunk)
  child.stdout.setEncoding('utf8'); let buffer = '', nextId = 1; const pending = new Map()
  child.stdout.on('data', chunk => { buffer += chunk; const lines = buffer.split('\n'); buffer = lines.pop() || ''; for (const line of lines) { if (!line.trim()) continue; let frame; try { frame = JSON.parse(line) } catch { continue } if (frame.id !== undefined && pending.has(frame.id)) { const { resolve, reject } = pending.get(frame.id); pending.delete(frame.id); frame.error ? reject(new Error(JSON.stringify(frame.error))) : resolve(frame.result) } } })
  const sdk = (method, params = {}, timeoutMs = 30000) => new Promise((resolve, reject) => {
    const id = nextId++; const timer = setTimeout(() => { pending.delete(id); reject(new Error(`SDK ${method} timeout\n${stderr}`)) }, timeoutMs)
    pending.set(id, { resolve: result => { clearTimeout(timer); resolve(result) }, reject: error => { clearTimeout(timer); reject(error) } })
    child.stdin.write(`${JSON.stringify({ jsonrpc: '2.0', id, method, params })}\n`)
  })
  const initialized = await sdk('initialize', { cwd: here, provider: 'deepseek-official', model: 'deepseek-chat' }, 60000)
  if (initialized?.serverInfo?.name !== 'deepseek-harness-sdk-runtime') throw new Error(`unexpected initialize: ${JSON.stringify(initialized)}`)
  const handshake = await waitFile(handshakeFile)
  const hello = await hostRpc(handshake, 101, 'host/hello')
  if (hello.result?.protocol !== 'host/1') throw new Error(`host hello failed: ${JSON.stringify(hello)}`)
  const status = await hostRpc(handshake, 102, 'host/lifecycle/status')
  if (status.result?.state !== 'running') throw new Error(`host status failed: ${JSON.stringify(status)}`)
  const fsStatus = await hostRpc(handshake, 103, 'host/fs/list', { root: 'workspace', path: '' })
  if (!Array.isArray(fsStatus.result?.entries)) throw new Error(`host fs status failed: ${JSON.stringify(fsStatus)}`)
  await sdk('shutdown', {}, 30000)
  await new Promise((resolve, reject) => { const timer = setTimeout(() => reject(new Error('DSH did not exit after shutdown')), 30000); child.once('exit', code => { clearTimeout(timer); code === 0 ? resolve() : reject(new Error(`DSH exited ${code}\n${stderr}`)) }) })
  child = null
  console.log(JSON.stringify({ ok: true, sdkInitialize: initialized, hostHello: { protocol: hello.result.protocol, profile: hello.result.profile, capabilities: hello.result.capabilities.length }, hostStatus: status.result.state, fsStatus: { roots: hello.result.fsRoots, entries: fsStatus.result.entries.length } }, null, 2))
} finally {
  if (child && child.exitCode === null) child.kill('SIGTERM')
  await fs.rm(temp, { recursive: true, force: true })
}
