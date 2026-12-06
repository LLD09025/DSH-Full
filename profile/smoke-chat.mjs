#!/usr/bin/env node
// 独立 dsh-full profile 的真实对话冒烟：SDK initialize → session/query → assistant/message → turn/end → shutdown
// 不依赖 DSH Go；模型路由用本机凭据引用（只传 env 名，不传密钥）。
// 用法：DSH_PATCH=/path/to/overlay.yml DSH_PROVIDER=... DSH_MODEL=... node smoke-chat.mjs
import { spawn } from 'node:child_process'
import { promises as fs } from 'node:fs'
import os from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const home = await fs.mkdtemp(join(os.tmpdir(), 'dsh-full-chat-'))
const patch = process.env.DSH_PATCH || join(here, '../../dsh-full-probe/overlay/pi-ai.patch.yml')
const provider = process.env.DSH_PROVIDER || 'custom-kakouai'
const model = process.env.DSH_MODEL || 'deepseek-v4.1-flash'
const dshBin = process.env.DSH_BIN || '/usr/local/bin/dsh'

async function run(cmd, args, env) {
  return await new Promise((resolve, reject) => {
    const child = spawn(cmd, args, { env, stdio: 'inherit' })
    child.once('error', reject)
    child.once('exit', code => code === 0 ? resolve() : reject(new Error(`${cmd} exited ${code}`)))
  })
}

let child
try {
  await run(process.execPath, [join(here, 'install-profile.mjs'), '--home', home], process.env)
  // 测试准备：把已有凭据引用文件复制进临时 home（宿主上线后由 App 内「模型与 Key」页写入，不再复制）
  if (process.env.DSH_CRED_SRC) await fs.copyFile(process.env.DSH_CRED_SRC, join(home, '.credentials.yaml'))
  const env = { ...process.env, DSH_HOME: home, DSH_TELEMETRY_DISABLED: '1', DSH_PERMISSION_MODE: 'danger-full-access' }
  child = spawn(dshBin, ['--profile', 'dsh-full', '--patch', patch], { cwd: here, env, stdio: ['pipe', 'pipe', 'pipe'] })
  child.stderr.setEncoding('utf8')
  let stderr = ''
  child.stderr.on('data', c => { stderr += c })

  let nextId = 1
  const pending = new Map()
  const events = []
  let buffer = ''
  child.stdout.setEncoding('utf8')
  child.stdout.on('data', chunk => {
    buffer += chunk
    const lines = buffer.split('\n')
    buffer = lines.pop() || ''
    for (const line of lines) {
      if (!line.trim()) continue
      let frame
      try { frame = JSON.parse(line) } catch { continue }
      if (frame.id !== undefined && frame.method) {
        if (frame.method === 'approval/request') {
          child.stdin.write(`${JSON.stringify({ jsonrpc: '2.0', id: frame.id, result: { outcome: 'rejected' } })}\n`)
        } else {
          child.stdin.write(`${JSON.stringify({ jsonrpc: '2.0', id: frame.id, result: { cancelled: true } })}\n`)
        }
        continue
      }
      if (frame.id !== undefined) {
        const p = pending.get(frame.id)
        if (p) { pending.delete(frame.id); frame.error ? p.reject(new Error(JSON.stringify(frame.error))) : p.resolve(frame.result) }
        continue
      }
      if (frame.method === 'session.event') events.push(frame.params?.event)
      if (frame.method === 'session.status') statuses.push(frame.params?.status)
    }
  })
  const statuses = []
  const rpc = (method, params = {}, timeoutMs = 180000) => new Promise((resolve, reject) => {
    const id = nextId++
    const timer = setTimeout(() => { pending.delete(id); reject(new Error(`${method} timeout\n${stderr.slice(-2000)}`)) }, timeoutMs)
    pending.set(id, { resolve: v => { clearTimeout(timer); resolve(v) }, reject: e => { clearTimeout(timer); reject(e) } })
    child.stdin.write(`${JSON.stringify({ jsonrpc: '2.0', id, method, params })}\n`)
  })

  const init = await rpc('initialize', {
    cwd: here, provider, model, approvalRequests: true,
    capabilities: { userQuestions: true }, maxTokens: 128,
  })
  await rpc('session/working-directory/get', { sessionId: 'smoke-chat-1' })
  const receipt = await rpc('session/query', {
    sessionId: 'smoke-chat-1',
    contentBlocks: [{ type: 'text', text: '只回复两个字符：OK' }],
  })
  await rpc('session/wait', { sessionId: 'smoke-chat-1' })
  const assistant = events
    .filter(e => e?.type === 'assistant/message')
    .map(e => (e.data?.message?.content ?? []).filter(b => b.type === 'text').map(b => b.text).join(''))
    .filter(Boolean)
  const turnEnds = events.filter(e => e?.type === 'turn/end').map(e => e.data?.reason?.kind)
  const errors = events.filter(e => e?.type === 'turn/end' && e.data?.reason?.kind !== 'completed').map(e => JSON.stringify(e.data).slice(0, 1500))
  await rpc('shutdown', {})
  await new Promise((resolve, reject) => {
    const t = setTimeout(() => reject(new Error('no exit after shutdown')), 30000)
    child.once('exit', code => { clearTimeout(t); code === 0 ? resolve() : reject(new Error(`exit ${code}\n${stderr.slice(-2000)}`)) })
  })
  child = null
  console.log(JSON.stringify({
    ok: true, home, route: { provider, model }, init: init?.serverInfo,
    receipt: receipt?.kind, assistant: assistant.slice(-3), turnEnd: turnEnds.slice(-1), errorDetail: errors,
    statuses: statuses.slice(-4), eventTypes: [...new Set(events.map(e => e?.type))].length,
  }, null, 2))
} finally {
  if (child && child.exitCode === null) child.kill('SIGTERM')
  await fs.rm(home, { recursive: true, force: true })
}
