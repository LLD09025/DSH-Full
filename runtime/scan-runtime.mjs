#!/usr/bin/env node
import { createHash } from 'node:crypto';
import { promises as fs } from 'node:fs';
import { basename, dirname, join, posix, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const args = process.argv.slice(2);
const options = {
  node: '/opt/node',
  dsh: '/opt/dsh',
  output: resolve(process.cwd(), 'runtime-manifest'),
  runtimeVersion: null,
  nodeVersion: null,
  dshVersion: null,
  abi: 'arm64-v8a',
  pageSize: 4096,
  chunkEntries: 1000,
  generatedAt: null,
};
for (let i = 0; i < args.length; i++) {
  const value = args[i];
  if (value === '--help' || value === '-h') usage(0);
  if (!value.startsWith('--')) throw new Error(`unknown argument: ${value}`);
  const key = value.slice(2);
  if (!Object.hasOwn(options, key)) throw new Error(`unknown option: ${value}`);
  const next = args[++i];
  if (next === undefined) throw new Error(`${value} requires a value`);
  options[key] = ['pageSize', 'chunkEntries'].includes(key) ? Number(next) : next;
}
if (!Number.isSafeInteger(options.chunkEntries) || options.chunkEntries < 1 || options.chunkEntries > 10000) {
  throw new Error('--chunkEntries must be an integer from 1 to 10000');
}

function usage(code) {
  console.log(`Usage: node scan-runtime.mjs [options]\n\n` +
    `  --node DIR              Node root (default /opt/node)\n` +
    `  --dsh DIR               DSH root (default /opt/dsh)\n` +
    `  --output DIR            manifest output directory\n` +
    `  --runtimeVersion VER    payload version; default DSH version\n` +
    `  --nodeVersion VER       explicit Node version when root has no metadata\n` +
    `  --dshVersion VER        explicit DSH version override\n` +
    `  --abi ABI               default arm64-v8a\n` +
    `  --pageSize N            default 4096\n` +
    `  --chunkEntries N        file records per checksum chunk\n` +
    `  --generatedAt ISO       deterministic timestamp for tests\n`);
  process.exit(code);
}

const hex = (bytes) => createHash('sha256').update(bytes).digest('hex');
async function hashFile(path) {
  const hash = createHash('sha256');
  const file = await fs.open(path, 'r');
  try {
    const buffer = Buffer.allocUnsafe(1024 * 1024);
    for (;;) {
      const { bytesRead } = await file.read(buffer, 0, buffer.length, null);
      if (!bytesRead) break;
      hash.update(buffer.subarray(0, bytesRead));
    }
  } finally { await file.close(); }
  return hash.digest('hex');
}
function stable(value) {
  if (Array.isArray(value)) return `[${value.map(stable).join(',')}]`;
  if (value && typeof value === 'object') return `{${Object.keys(value).sort().map(k => `${JSON.stringify(k)}:${stable(value[k])}`).join(',')}}`;
  return JSON.stringify(value);
}
function safeRel(path) {
  const normalized = path.split(sep).join('/');
  if (!normalized || normalized.startsWith('/') || normalized.includes('\0') || normalized.split('/').includes('..')) {
    throw new Error(`unsafe relative path generated: ${JSON.stringify(path)}`);
  }
  return normalized;
}
async function readJson(path) {
  try { return JSON.parse(await fs.readFile(path, 'utf8')); } catch { return null; }
}
async function collect(root, prefix, records, counts) {
  const stat = await fs.lstat(root);
  if (!stat.isDirectory()) throw new Error(`${root} is not a directory`);
  async function walk(dir) {
    const entries = await fs.readdir(dir, { withFileTypes: true });
    entries.sort((a, b) => Buffer.from(a.name).compare(Buffer.from(b.name)));
    for (const entry of entries) {
      const absolute = join(dir, entry.name);
      const rel = safeRel(posix.join(prefix, relative(root, absolute).split(sep).join('/')));
      let info = await fs.lstat(absolute);
      let contentPath = absolute;
      let materializedFromSymlink = false;
      if (info.isSymbolicLink()) {
        const target = await fs.realpath(absolute);
        if (target !== root && !target.startsWith(root + sep)) throw new Error(`symlink escapes runtime root: ${rel}`);
        info = await fs.stat(target);
        if (!info.isFile()) throw new Error(`symlink target is not a regular file: ${rel}`);
        contentPath = target;
        materializedFromSymlink = true;
      }
      if (info.isDirectory()) { counts.dirs++; await walk(absolute); continue; }
      if (!info.isFile()) throw new Error(`special file is forbidden in runtime payload: ${rel}`);
      records.push({ path: rel, size: info.size, mode: (info.mode & 0o777).toString(8).padStart(4, '0'), sha256: await hashFile(contentPath), ...(materializedFromSymlink ? { materializedFromSymlink: true } : {}) });
      counts.files++;
      counts.uncompressedBytes += info.size;
    }
  }
  await walk(root);
}
async function detectLicenses(nodeRoot, dshRoot, nodeVersion, dshVersion) {
  const items = [];
  for (const name of ['LICENSE', 'LICENSE.txt', 'LICENSE.md']) {
    try {
      const path = join(nodeRoot, name); const stat = await fs.stat(path);
      if (stat.isFile()) { items.push({ component: 'node', version: nodeVersion, spdx: 'MIT', sourcePath: safeRel(posix.join('node', name)), sha256: await hashFile(path) }); break; }
    } catch {}
  }
  const packageRoot = join(dshRoot, 'node_modules', '@deepseek-ai', 'dsh');
  const pkg = await readJson(join(packageRoot, 'package.json'));
  for (const name of ['LICENSE', 'LICENSE.txt', 'LICENSE.md']) {
    try {
      const path = join(packageRoot, name); const stat = await fs.stat(path);
      if (stat.isFile()) { items.push({ component: '@deepseek-ai/dsh', version: dshVersion, spdx: pkg?.license || 'UNKNOWN', sourcePath: safeRel(posix.join('dsh/node_modules/@deepseek-ai/dsh', name)), sha256: await hashFile(path) }); break; }
    } catch {}
  }
  return items;
}

const nodeRoot = resolve(options.node);
const dshRoot = resolve(options.dsh);
const output = resolve(options.output);
const nodePkg = await readJson(join(nodeRoot, 'package.json'));
const dshRootPkg = await readJson(join(dshRoot, 'package.json'));
const dshPkg = await readJson(join(dshRoot, 'node_modules', '@deepseek-ai', 'dsh', 'package.json'));
let nodeVersion = nodePkg?.version || null;
if (!nodeVersion) {
  try { nodeVersion = (await fs.readFile(join(nodeRoot, 'VERSION'), 'utf8')).trim().replace(/^v/, ''); } catch {}
}
if (!nodeVersion && resolve(process.execPath).startsWith(nodeRoot + sep)) nodeVersion = process.version.replace(/^v/, '');
if (!nodeVersion) {
  const match = basename(nodeRoot).match(/node-v?([0-9][^/]*)/); nodeVersion = match?.[1] || 'unknown';
}
nodeVersion = options.nodeVersion || nodeVersion;
const dshVersion = options.dshVersion || dshPkg?.version || dshRootPkg?.dependencies?.['@deepseek-ai/dsh'] || 'unknown';
const runtimeVersion = options.runtimeVersion || dshVersion;
const records = [], counts = { files: 0, dirs: 0, uncompressedBytes: 0 };
await collect(nodeRoot, 'node', records, counts);
await collect(dshRoot, 'dsh', records, counts);
records.sort((a, b) => Buffer.from(a.path).compare(Buffer.from(b.path)));
await fs.rm(output, { recursive: true, force: true });
await fs.mkdir(join(output, 'checksums'), { recursive: true });
const chunks = [];
for (let offset = 0, index = 0; offset < records.length; offset += options.chunkEntries, index++) {
  const entries = records.slice(offset, offset + options.chunkEntries);
  const chunk = { schemaVersion: 1, index, firstPath: entries[0].path, lastPath: entries.at(-1).path, entries };
  const serialized = stable(chunk) + '\n';
  const file = `checksums/files-${String(index).padStart(5, '0')}.json`;
  await fs.writeFile(join(output, file), serialized, { mode: 0o644 });
  chunks.push({ file, index, entries: entries.length, bytes: Buffer.byteLength(serialized), sha256: hex(serialized), firstPath: chunk.firstPath, lastPath: chunk.lastPath });
}
const treeDigest = hex(records.map(r => `${r.path}\0${r.mode}\0${r.size}\0${r.sha256}\n`).join(''));
const generatedAt = options.generatedAt || new Date().toISOString();
const licenses = await detectLicenses(nodeRoot, dshRoot, nodeVersion, dshVersion);
const manifest = {
  schemaVersion: 1,
  product: 'DSH-runtime-prototype',
  manifestId: `dsh-runtime-${runtimeVersion}-${options.abi}-${hex(treeDigest).slice(0, 12)}`,
  generatedAt,
  runtime: {
    version: runtimeVersion,
    dshVersion,
    nodeVersion,
    abi: options.abi,
    elfPageSize: options.pageSize,
    roots: { node: 'node/', dsh: 'dsh/' },
    required: ['node/bin/node', 'dsh/package.json', 'dsh/node_modules/@deepseek-ai/dsh/package.json', 'dsh/node_modules/@deepseek-ai/dsh/lib/bin.js'],
    entrypoint: 'dsh/node_modules/@deepseek-ai/dsh/lib/bin.js',
  },
  payload: { files: counts.files, dirs: counts.dirs, uncompressedBytes: counts.uncompressedBytes, treeDigest: `sha256:${treeDigest}` },
  fileIndex: { algorithm: 'sha256', chunkEntries: options.chunkEntries, chunks },
  licenses,
  source: { nodeRoot, dshRoot, dshLockfileVersion: dshRootPkg?.lockfileVersion || null },
};
const manifestText = stable(manifest) + '\n';
await fs.writeFile(join(output, 'runtime-manifest.json'), manifestText, { mode: 0o644 });
await fs.writeFile(join(output, 'runtime-manifest.sha256'), `${hex(manifestText)}  runtime-manifest.json\n`, { mode: 0o644 });
console.log(JSON.stringify({ output, nodeVersion, dshVersion, ...counts, chunks: chunks.length, licenses: licenses.length, treeDigest: manifest.payload.treeDigest }, null, 2));
