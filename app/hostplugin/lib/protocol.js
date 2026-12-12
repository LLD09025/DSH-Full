import { createHash, timingSafeEqual } from 'node:crypto'

export const PROTOCOL = 'host/1'
export const JSONRPC = '2.0'
export const ERRORS = Object.freeze({
  PARSE_ERROR: -32700,
  INVALID_REQUEST: -32600,
  METHOD_NOT_FOUND: -32601,
  INVALID_PARAMS: -32602,
  INTERNAL_ERROR: -32603,
  UNAUTHENTICATED: -32001,
  BAD_REQUEST: -32100,
  NOT_FOUND: -32101,
  UNAVAILABLE: -32102,
  CONFLICT: -32103,
  POLICY_DENIED: -32104,
  RESTART_REQUIRED: -32105,
  INTERNAL: -32106,
})

export class RpcError extends Error {
  constructor(code, message, data) {
    super(message)
    this.name = 'RpcError'
    this.code = code
    this.data = data
  }
}

export function unavailable(service) {
  return new RpcError(ERRORS.UNAVAILABLE, '所需宿主服务不可用', {
    kind: 'unavailable',
    service,
    retryable: false,
  })
}

export function rpcResult(id, result) {
  return { jsonrpc: JSONRPC, id, result }
}

export function rpcError(id, error) {
  const known = error instanceof RpcError
  const code = known ? error.code : ERRORS.INTERNAL
  const message = known ? error.message : '宿主内部错误'
  const out = { jsonrpc: JSONRPC, id: id ?? null, error: { code, message } }
  if (known && error.data !== undefined) out.error.data = error.data
  return out
}

export function parseFrame(line) {
  let value
  try {
    value = JSON.parse(line)
  } catch {
    throw new RpcError(ERRORS.PARSE_ERROR, 'JSON 解析失败')
  }
  if (!value || typeof value !== 'object' || Array.isArray(value) || value.jsonrpc !== JSONRPC || typeof value.method !== 'string') {
    throw new RpcError(ERRORS.INVALID_REQUEST, '不是有效的 JSON-RPC 2.0 请求')
  }
  if (value.id !== undefined && typeof value.id !== 'string' && typeof value.id !== 'number' && value.id !== null) {
    throw new RpcError(ERRORS.INVALID_REQUEST, '请求 id 无效')
  }
  if (value.params !== undefined && (!value.params || typeof value.params !== 'object' || Array.isArray(value.params))) {
    throw new RpcError(ERRORS.INVALID_PARAMS, 'params 必须是对象')
  }
  return value
}

function digest(token) {
  return createHash('sha256').update(String(token), 'utf8').digest()
}

export function tokenMatches(expected, supplied) {
  if (typeof supplied !== 'string' || supplied === '') return false
  const a = digest(expected)
  const b = digest(supplied)
  return timingSafeEqual(a, b)
}

export function requireToken(request, expected) {
  const supplied = request?.params?.auth?.token
  if (!tokenMatches(expected, supplied)) {
    throw new RpcError(ERRORS.UNAUTHENTICATED, '认证失败', {
      kind: 'unauthenticated',
      retryable: false,
    })
  }
  const params = { ...(request.params || {}) }
  delete params.auth
  return params
}

export function createMethodRegistry() {
  const methods = new Map()
  return {
    register(name, handler) {
      if (typeof name !== 'string' || !name.startsWith('host/')) throw new TypeError('host methods must start with host/')
      if (typeof handler !== 'function') throw new TypeError('handler must be a function')
      if (methods.has(name)) throw new Error(`duplicate method: ${name}`)
      methods.set(name, handler)
    },
    has(name) { return methods.has(name) },
    names() { return [...methods.keys()].sort() },
    async call(name, params, context) {
      const handler = methods.get(name)
      if (!handler) throw new RpcError(ERRORS.METHOD_NOT_FOUND, '方法不存在', { method: name })
      return await handler(params, context)
    },
  }
}
