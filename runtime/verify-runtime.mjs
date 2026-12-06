#!/usr/bin/env node
import { createHash } from 'node:crypto';
import { promises as fs } from 'node:fs';
import { dirname, join, posix, resolve, sep } from 'node:path';

const argv = process.argv.slice(2);
let root = null, manifestPath = null, maxFileBytes = 536870912, maxTotalBytes = 1610612736, maxEntries = 30000;
for (let i = 0; i < argv.length; i++) {
  const arg = argv[i];
  if (arg === '--help' || arg === '-h') usage(0);
  const value = argv[++i]; if (value === undefined) throw new Error(`${arg} requires a value`);
  if (arg === '--root') root = resolve(value);
  else if (arg === '--manifest') manifestPath = resolve(value);
  else if (arg === '--maxFileBytes') maxFileBytes = Number(value);
  else if (arg === '--maxTotalBytes') maxTotalBytes = Number(value);
  else if (arg === '--maxEntries') maxEntries = Number(value);
  else throw new Error(`unknown option: ${arg}`);
}
if (!root || !manifestPath) usage(2);
function usage(code) {
  console.log('Usage: node verify-runtime.mjs --root DIR --manifest DIR/runtime-manifest.json');
  process.exit(code);
}
function rejectPath(path) {
  if (typeof path !== 'string' || !path || path.includes('\0') || path.startsWith('/') || path.startsWith('\\') || path.includes('\\') || path.includes('//')) return true;
  const parts = path.split('/');
  if (parts.some(p => !p || p === '.' || p === '..' || /[\x00-\x1f\x7f]/.test(p))) return true;
  return posix.normalize(path) !== path;
}
function canonical(value) {
  if (Array.isArray(value)) return `[${value.map(canonical).join(',')}]`;
  if (value && typeof value === 'object') return `{${Object.keys(value).sort().map(k => `${JSON.stringify(k)}:${canonical(value[k])}`).join(',')}}`;
  return JSON.stringify(value);
}
async function hashFile(path) {
  const hash = createHash('sha256'); const handle = await fs.open(path, 'r');
  try { const buffer = Buffer.allocUnsafe(1024 * 1024); for (;;) { const { bytesRead } = await handle.read(buffer, 0, buffer.length, null); if (!bytesRead) break; hash.update(buffer.subarray(0, bytesRead)); } }
  finally { await handle.close(); }
  return hash.digest('hex');
}
function inside(base, child) { return child === base || child.startsWith(base + sep); }
const manifest = JSON.parse(await fs.readFile(manifestPath, 'utf8'));
if (manifest.schemaVersion !== 1) throw new Error('unsupported manifest schema');
if (!manifest.fileIndex?.chunks?.length) throw new Error('manifest has no file index chunks');
if (!manifest.payload || !Number.isSafeInteger(manifest.payload.files)) throw new Error('manifest payload counters invalid');
if (manifest.payload.files > maxEntries) throw new Error(`entry count ${manifest.payload.files} exceeds ${maxEntries}`);
const seen = new Set(); const records = []; let bytes = 0;
for (const meta of manifest.fileIndex.chunks) {
  if (rejectPath(meta.file) || !meta.file.startsWith('checksums/')) throw new Error(`unsafe chunk path: ${meta.file}`);
  const path = resolve(dirname(manifestPath), meta.file);
  if (!inside(dirname(manifestPath), path)) throw new Error(`chunk escapes manifest root: ${meta.file}`);
  const text = await fs.readFile(path, 'utf8');
  if (createHash('sha256').update(text).digest('hex') !== meta.sha256) throw new Error(`checksum chunk hash mismatch: ${meta.file}`);
  const chunk = JSON.parse(text);
  if (!Array.isArray(chunk.entries) || chunk.entries.length !== meta.entries) throw new Error(`checksum chunk count mismatch: ${meta.file}`);
  for (const entry of chunk.entries) {
    if (rejectPath(entry.path)) throw new Error(`unsafe payload path: ${entry.path}`);
    if (seen.has(entry.path)) throw new Error(`duplicate payload path: ${entry.path}`); seen.add(entry.path);
    if (!/^[0-9a-f]{64}$/.test(entry.sha256)) throw new Error(`invalid sha256: ${entry.path}`);
    if (!Number.isSafeInteger(entry.size) || entry.size < 0 || entry.size > maxFileBytes) throw new Error(`invalid/oversize file: ${entry.path}`);
    if (!/^[0-7]{4}$/.test(entry.mode) || parseInt(entry.mode, 8) > 0o755) throw new Error(`unsafe mode: ${entry.path}`);
    const absolute = resolve(root, entry.path.split('/').join(sep));
    if (!inside(root, absolute)) throw new Error(`payload file escapes root: ${entry.path}`);
    const stat = await fs.lstat(absolute);
    if (stat.isSymbolicLink() || !stat.isFile()) throw new Error(`payload entry is not a regular file: ${entry.path}`);
    if (stat.size !== entry.size) throw new Error(`size mismatch: ${entry.path}`);
    if (await hashFile(absolute) !== entry.sha256) throw new Error(`file hash mismatch: ${entry.path}`);
    bytes += entry.size; if (bytes > maxTotalBytes) throw new Error(`payload exceeds ${maxTotalBytes} bytes`);
    records.push(entry);
  }
}
if (records.length !== manifest.payload.files) throw new Error(`file count mismatch: expected ${manifest.payload.files}, got ${records.length}`);
if (bytes !== manifest.payload.uncompressedBytes) throw new Error(`byte count mismatch: expected ${manifest.payload.uncompressedBytes}, got ${bytes}`);
for (const required of manifest.runtime?.required || []) {
  if (rejectPath(required) || !seen.has(required)) throw new Error(`required runtime file missing from manifest: ${required}`);
}
const nodePath = resolve(root, 'node/bin/node');
const nodeStat = await fs.stat(nodePath);
if (!nodeStat.isFile() || (nodeStat.mode & 0o111) === 0) throw new Error('node/bin/node is missing or not executable');
const treeDigest = createHash('sha256').update(records.sort((a,b)=>Buffer.from(a.path).compare(Buffer.from(b.path))).map(r => `${r.path}\0${r.mode}\0${r.size}\0${r.sha256}\n`).join('')).digest('hex');
if (manifest.payload.treeDigest !== `sha256:${treeDigest}`) throw new Error('tree digest mismatch');
for (const license of manifest.licenses || []) {
  if (rejectPath(license.sourcePath) || !seen.has(license.sourcePath)) throw new Error(`license file missing from payload: ${license.sourcePath}`);
}
console.log(JSON.stringify({ ok: true, root, files: records.length, uncompressedBytes: bytes, treeDigest: `sha256:${treeDigest}`, required: manifest.runtime.required.length, licenses: manifest.licenses?.length || 0 }, null, 2));
