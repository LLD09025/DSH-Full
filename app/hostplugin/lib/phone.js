import { promises as fs } from 'node:fs'
import net from 'node:net'
import { join } from 'node:path'

/**
 * 手机操控通道（phone/1）：Android 侧在 127.0.0.1 随机端口提供，握手文件由本进程读取。
 *
 * <p>文件：{@code <DSH_HOME>/phone-bridge.json}（含 host/port/token，0600）。
 * 每次调用都重读握手文件，端口/令牌变化（App 重启）后自动跟上；没有文件或连接失败时
 * 返回结构化 UNAVAILABLE，不伪造成功。</p>
 */

export const PROTOCOL = 'phone/1'

function handshakePath(options) {
  const home = options?.dshHome || process.env.DSH_HOME || join(process.env.HOME || '', '.dsh')
  return join(home, 'phone-bridge.json')
}

async function readHandshake(options) {
  let text
  try {
    text = await fs.readFile(handshakePath(options), 'utf8')
  } catch {
    return null
  }
  try {
    const parsed = JSON.parse(text)
    if (!parsed || parsed.protocol !== PROTOCOL) return null
    if (typeof parsed.port !== 'number' || parsed.port <= 0) return null
    if (typeof parsed.token !== 'string' || parsed.token.length < 32) return null
    return { host: '127.0.0.1', port: parsed.port, token: parsed.token }
  } catch {
    return null
  }
}

export function callPhone(options, method, params = {}, timeoutMs = 15000) {
  return new Promise((resolve, reject) => {
    readHandshake(options).then((handshake) => {
      if (!handshake) {
        reject(unavailable('手机操控通道未就绪：App 还没启动或无障碍服务未开启'))
        return
      }
      const socket = net.createConnection({ host: handshake.host, port: handshake.port })
      let buffer = ''
      let settled = false
      const finish = (error, value) => {
        if (settled) return
        settled = true
        socket.destroy()
        error ? reject(error) : resolve(value)
      }
      socket.setEncoding('utf8')
      socket.setTimeout(timeoutMs)
      socket.once('error', (error) => finish(unavailable(`手机操控连接失败：${error.message}`)))
      socket.once('timeout', () => finish(unavailable('手机操控超时：界面可能卡住或服务已断开')))
      socket.once('connect', () => {
        socket.write(`${JSON.stringify({
          jsonrpc: '2.0',
          id: 1,
          method,
          params: { ...params, auth: { token: handshake.token } },
        })}\n`)
      })
      socket.on('data', (chunk) => {
        buffer += chunk
        const at = buffer.indexOf('\n')
        if (at < 0) return
        let frame
        try {
          frame = JSON.parse(buffer.slice(0, at))
        } catch (error) {
          finish(unavailable('手机操控返回了无法解析的内容'))
          return
        }
        if (frame.error) {
          const code = frame.error.code === -32001 ? 'unauthenticated' : 'unavailable'
          finish(Object.assign(new Error(frame.error.message || '手机操控失败'), {
            code: frame.error.code, kind: code,
          }))
          return
        }
        finish(null, frame.result)
      })
    }, (error) => reject(unavailable(`读取手机操控握手失败：${error.message}`)))
  })
}

function unavailable(message) {
  return Object.assign(new Error(message), { code: -32106, kind: 'unavailable' })
}

/** 提供给 host-api 的方法清单：方法名 → 参数校验 + 调用。 */
export function createPhoneMethods(options) {
  return {
    'phone/capabilities': async () => await callPhone(options, 'phone/capabilities'),
    'phone/screen': async (params = {}) => {
      const limit = Number.isInteger(params.limit) ? params.limit : 120
      return await callPhone(options, 'phone/screen', { limit })
    },
    'phone/tapText': async (params = {}) => {
      const text = typeof params.text === 'string' ? params.text.trim() : ''
      if (!text) throw badRequest('phone/tapText 需要 text')
      return await callPhone(options, 'phone/tapText', { text })
    },
    'phone/tap': async (params = {}) => {
      const x = Number(params.x)
      const y = Number(params.y)
      if (!Number.isFinite(x) || !Number.isFinite(y) || x < 0 || y < 0) throw badRequest('phone/tap 需要 x/y 屏幕坐标')
      return await callPhone(options, 'phone/tap', { x: Math.round(x), y: Math.round(y) })
    },
    'phone/swipe': async (params = {}) => {
      const keys = ['x1', 'y1', 'x2', 'y2']
      for (const key of keys) {
        const value = Number(params[key])
        if (!Number.isFinite(value) || value < 0) throw badRequest(`phone/swipe 需要 ${key}`)
      }
      return await callPhone(options, 'phone/swipe', {
        x1: Math.round(params.x1), y1: Math.round(params.y1),
        x2: Math.round(params.x2), y2: Math.round(params.y2),
        durationMs: Number.isFinite(Number(params.durationMs)) ? Number(params.durationMs) : 300,
      })
    },
    'phone/input': async (params = {}) => {
      if (typeof params.text !== 'string') throw badRequest('phone/input 需要 text')
      return await callPhone(options, 'phone/input', { text: params.text })
    },
    'phone/key': async (params = {}) => {
      const key = typeof params.key === 'string' ? params.key : ''
      if (!['back', 'home', 'recents', 'notifications'].includes(key)) throw badRequest('phone/key 只支持 back/home/recents/notifications')
      return await callPhone(options, 'phone/key', { key })
    },
    'phone/open': async (params = {}) => {
      const pkg = typeof params.package === 'string' ? params.package.trim() : ''
      if (!pkg) throw badRequest('phone/open 需要 package')
      return await callPhone(options, 'phone/open', { package: pkg })
    },
  }
}

function badRequest(message) {
  return Object.assign(new Error(message), { code: -32101, kind: 'bad_request' })
}
