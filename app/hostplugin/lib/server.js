import { createServer } from 'node:net'
import { ERRORS, RpcError, parseFrame, requireToken, rpcError, rpcResult } from './protocol.js'

const MAX_LINE_BYTES = 1024 * 1024

function write(socket, frame) {
  if (!socket.destroyed) socket.write(`${JSON.stringify(frame)}\n`)
}

export function createHostServer(options) {
  const { registry, token, host = '127.0.0.1', port = 0, logger = console } = options || {}
  if (!registry || typeof registry.call !== 'function') throw new TypeError('registry is required')
  if (typeof token !== 'string' || token.length < 24) throw new TypeError('token must contain at least 24 characters')

  const sockets = new Set()
  const server = createServer((socket) => {
    sockets.add(socket)
    socket.setEncoding('utf8')
    let buffer = ''
    let chain = Promise.resolve()

    socket.on('data', (chunk) => {
      buffer += chunk
      if (Buffer.byteLength(buffer, 'utf8') > MAX_LINE_BYTES) {
        write(socket, rpcError(null, new RpcError(ERRORS.BAD_REQUEST, '请求帧超过 1 MiB')))
        socket.destroy()
        return
      }
      const lines = buffer.split('\n')
      buffer = lines.pop() || ''
      for (const raw of lines) {
        const line = raw.endsWith('\r') ? raw.slice(0, -1) : raw
        if (!line.trim()) continue
        chain = chain.then(async () => {
          let request
          try {
            request = parseFrame(line)
            const params = requireToken(request, token)
            const result = await registry.call(request.method, params, { remoteAddress: socket.remoteAddress })
            if (request.id !== undefined) write(socket, rpcResult(request.id, result))
          } catch (error) {
            if (request?.id !== undefined || !request) write(socket, rpcError(request?.id ?? null, error))
          }
        }).catch((error) => {
          logger?.error?.('[local-dsh-full-host] request chain failed', error?.message || error)
        })
      }
    })
    socket.on('error', (error) => logger?.error?.('[local-dsh-full-host] socket error', error?.message || error))
    socket.on('close', () => sockets.delete(socket))
  })

  return {
    async listen() {
      await new Promise((resolve, reject) => {
        server.once('error', reject)
        server.listen({ host, port, exclusive: true }, () => {
          server.off('error', reject)
          resolve()
        })
      })
      const address = server.address()
      return { host, port: address.port }
    },
    address() { return server.address() },
    async close() {
      for (const socket of sockets) socket.destroy()
      if (!server.listening) return
      await new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve()))
    },
  }
}
