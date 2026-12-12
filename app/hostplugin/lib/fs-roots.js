import { constants as FS, lstat, mkdir, open, readdir, realpath, rename, rm, stat, writeFile } from 'node:fs/promises'
import { dirname, isAbsolute, relative, resolve, sep } from 'node:path'
import { ERRORS, RpcError } from './protocol.js'

const DEFAULT_READ_LIMIT = 256 * 1024
const MAX_READ_LIMIT = 1024 * 1024
const MAX_WRITE_BYTES = 4 * 1024 * 1024

function bad(message, data) {
  throw new RpcError(ERRORS.BAD_REQUEST, message, { kind: 'bad_request', ...data })
}

function notFound(path) {
  throw new RpcError(ERRORS.NOT_FOUND, '文件或目录不存在', { kind: 'not_found', path })
}

function normalizeRelative(value = '') {
  if (typeof value !== 'string') bad('path 必须是字符串')
  if (value.includes('\0')) bad('path 含无效字符')
  if (isAbsolute(value)) bad('path 必须是相对路径')
  const parts = value.split(/[\\/]+/).filter(Boolean)
  if (parts.some((part) => part === '.' || part === '..')) bad('path 不允许 . 或 ..')
  return parts.join(sep)
}

function inside(root, candidate) {
  const rel = relative(root, candidate)
  return rel === '' || (!rel.startsWith(`..${sep}`) && rel !== '..' && !isAbsolute(rel))
}

async function canonicalRoot(root) {
  await mkdir(root, { recursive: true })
  return await realpath(root)
}

async function ensureNoSymlink(root, relativePath, allowMissingLeaf = false) {
  const parts = relativePath ? relativePath.split(sep) : []
  let cursor = root
  for (let i = 0; i < parts.length; i += 1) {
    cursor = resolve(cursor, parts[i])
    if (!inside(root, cursor)) bad('path 超出允许目录')
    try {
      const info = await lstat(cursor)
      if (info.isSymbolicLink()) bad('不允许通过符号链接访问文件', { path: relativePath })
    } catch (error) {
      if (error?.code === 'ENOENT' && allowMissingLeaf && i === parts.length - 1) return cursor
      if (error?.code === 'ENOENT') notFound(relativePath)
      throw error
    }
  }
  return cursor
}

function rootRecord(roots, id) {
  if (typeof id !== 'string' || !roots.has(id)) bad('root 不在白名单内', { root: id })
  return roots.get(id)
}

export async function createFsApi(rootConfig = {}) {
  const roots = new Map()
  for (const [id, config] of Object.entries(rootConfig)) {
    if (!/^[a-z][a-z0-9-]{0,31}$/.test(id)) throw new Error(`invalid root id: ${id}`)
    const row = typeof config === 'string' ? { path: config, writable: false } : config
    if (!row || typeof row.path !== 'string' || !isAbsolute(row.path)) throw new Error(`root ${id} needs an absolute path`)
    roots.set(id, { id, path: await canonicalRoot(row.path), writable: row.writable === true })
  }

  const resolveExisting = async (params) => {
    const root = rootRecord(roots, params.root)
    const rel = normalizeRelative(params.path || '')
    const target = await ensureNoSymlink(root.path, rel)
    const canonical = await realpath(target).catch((error) => {
      if (error?.code === 'ENOENT') notFound(rel)
      throw error
    })
    if (!inside(root.path, canonical)) bad('path 超出允许目录')
    return { root, rel, target: canonical }
  }

  return {
    describe() {
      return [...roots.values()].map(({ id, writable }) => ({ id, writable }))
    },
    async list(params = {}) {
      const { root, rel, target } = await resolveExisting(params)
      const info = await stat(target)
      if (!info.isDirectory()) bad('path 不是目录', { root: root.id, path: rel })
      const entries = await readdir(target, { withFileTypes: true })
      const items = []
      for (const entry of entries) {
        if (entry.isSymbolicLink()) continue
        const child = resolve(target, entry.name)
        const childInfo = await stat(child)
        items.push({
          name: entry.name,
          type: entry.isDirectory() ? 'directory' : entry.isFile() ? 'file' : 'other',
          size: entry.isFile() ? childInfo.size : null,
          mtime: childInfo.mtime.toISOString(),
        })
      }
      items.sort((a, b) => a.name.localeCompare(b.name))
      return { root: root.id, path: rel, entries: items }
    },
    async read(params = {}) {
      const { root, rel, target } = await resolveExisting(params)
      const info = await stat(target)
      if (!info.isFile()) bad('path 不是普通文件', { root: root.id, path: rel })
      const offset = Number.isSafeInteger(params.offset) && params.offset >= 0 ? params.offset : 0
      const requested = Number.isSafeInteger(params.limit) && params.limit > 0 ? params.limit : DEFAULT_READ_LIMIT
      const limit = Math.min(requested, MAX_READ_LIMIT)
      const handle = await open(target, FS.O_RDONLY)
      try {
        const buffer = Buffer.alloc(Math.min(limit, Math.max(0, info.size - offset)))
        const { bytesRead } = await handle.read(buffer, 0, buffer.length, offset)
        const body = buffer.subarray(0, bytesRead)
        const encoding = params.encoding === 'base64' ? 'base64' : 'utf8'
        return {
          root: root.id,
          path: rel,
          encoding,
          content: encoding === 'base64' ? body.toString('base64') : body.toString('utf8'),
          meta: { size: info.size, offset, bytesRead, truncated: offset + bytesRead < info.size, mtime: info.mtime.toISOString() },
        }
      } finally {
        await handle.close()
      }
    },
    async write(params = {}) {
      const root = rootRecord(roots, params.root)
      if (!root.writable) throw new RpcError(ERRORS.POLICY_DENIED, '此根目录只读', { kind: 'policy_denied', root: root.id })
      const rel = normalizeRelative(params.path || '')
      if (!rel) bad('不能直接写根目录')
      const target = await ensureNoSymlink(root.path, rel, true)
      const parentRel = dirname(rel) === '.' ? '' : dirname(rel)
      const parent = await ensureNoSymlink(root.path, parentRel)
      const parentCanonical = await realpath(parent)
      if (!inside(root.path, parentCanonical) || dirname(target) !== parent) bad('path 超出允许目录')
      const encoding = params.encoding === 'base64' ? 'base64' : 'utf8'
      if (typeof params.content !== 'string') bad('content 必须是字符串')
      const data = Buffer.from(params.content, encoding)
      if (data.length > MAX_WRITE_BYTES) bad('单次写入超过 4 MiB')
      const exists = await lstat(target).then((s) => s, (e) => e?.code === 'ENOENT' ? null : Promise.reject(e))
      if (exists?.isSymbolicLink()) bad('不允许覆盖符号链接')
      if (exists?.isDirectory()) bad('不能覆盖目录')
      if (exists && params.overwrite !== true) throw new RpcError(ERRORS.CONFLICT, '文件已存在', { kind: 'conflict', root: root.id, path: rel })
      await writeFile(target, data, { flag: exists ? 'w' : 'wx', mode: 0o600 })
      const info = await stat(target)
      return { root: root.id, path: rel, bytes: data.length, mtime: info.mtime.toISOString() }
    },
    async rename(params = {}) {
      const root = rootRecord(roots, params.root)
      if (!root.writable) throw new RpcError(ERRORS.POLICY_DENIED, '此根目录只读', { kind: 'policy_denied', root: root.id })
      const fromRel = normalizeRelative(params.from || '')
      const toRel = normalizeRelative(params.to || '')
      if (!fromRel || !toRel) bad('from/to 不能为空')
      const from = await resolveExisting({ root: params.root, path: fromRel })
      if (!from || !from.target) bad('源文件不存在', { root: root.id, path: fromRel })
      const sourceInfo = await lstat(from.target)
      if (sourceInfo.isSymbolicLink()) bad('不允许移动符号链接')
      const toTarget = await ensureNoSymlink(root.path, toRel, true)
      const parentRel = dirname(toRel) === '.' ? '' : dirname(toRel)
      const parent = await ensureNoSymlink(root.path, parentRel)
      const parentCanonical = await realpath(parent)
      if (!inside(root.path, parentCanonical) || dirname(toTarget) !== parent) bad('path 超出允许目录')
      const exists = await lstat(toTarget).then((s) => s, (e) => e?.code === 'ENOENT' ? null : Promise.reject(e))
      if (exists && params.overwrite !== true) {
        throw new RpcError(ERRORS.CONFLICT, '目标已存在', { kind: 'conflict', root: root.id, path: toRel })
      }
      if (exists && exists.isSymbolicLink()) bad('不允许覆盖符号链接')
      await rename(from.target, toTarget)
      return { root: root.id, from: fromRel, to: toRel, moved: true }
    },
    async remove(params = {}) {
      const root = rootRecord(roots, params.root)
      if (!root.writable) throw new RpcError(ERRORS.POLICY_DENIED, '此根目录只读', { kind: 'policy_denied', root: root.id })
      const rel = normalizeRelative(params.path || '')
      if (!rel) bad('不能删除根目录')
      const resolved = await resolveExisting({ root: params.root, path: rel })
      if (!resolved || !resolved.target) bad('目标不存在', { root: root.id, path: rel })
      const info = await lstat(resolved.target)
      if (info.isSymbolicLink()) bad('不允许删除符号链接')
      if (info.isDirectory()) {
        if (params.recursive !== true) {
          throw new RpcError(ERRORS.CONFLICT, '目标是目录；需要 recursive:true 才会删除', { kind: 'conflict', root: root.id, path: rel })
        }
        await rm(resolved.target, { recursive: true })
        return { root: root.id, path: rel, removed: 'directory' }
      }
      await rm(resolved.target)
      return { root: root.id, path: rel, removed: 'file' }
    },
  }
}
