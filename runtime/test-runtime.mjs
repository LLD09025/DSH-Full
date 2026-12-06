#!/usr/bin/env node
import { promises as fs } from 'node:fs';
import { spawn } from 'node:child_process';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const fixture = join(here, 'fixtures/source');
const tmp = await fs.mkdtemp(join(here, '.test-'));
async function run(cmd, args, { expect = 0 } = {}) {
  return new Promise((done, fail) => {
    const child = spawn(cmd, args, { cwd: here, stdio: ['ignore', 'pipe', 'pipe'] });
    let out = '', err = '';
    child.stdout.on('data', b => out += b); child.stderr.on('data', b => err += b);
    child.on('error', fail); child.on('close', code => code === expect ? done({ out, err }) : fail(new Error(`${cmd} exited ${code}; expected ${expect}\n${out}${err}`)));
  });
}
try {
  await fs.chmod(join(fixture, 'node/bin/node'), 0o755);
  await fs.chmod(join(fixture, 'dsh/node_modules/@deepseek-ai/dsh/lib/bin.js'), 0o755);
  const manifestDir = join(tmp, 'manifest');
  await run(process.execPath, [join(here, 'scan-runtime.mjs'), '--node', join(fixture, 'node'), '--dsh', join(fixture, 'dsh'), '--output', manifestDir, '--chunkEntries', '2', '--generatedAt', '2026-12-05T00:00:00.000Z']);
  const manifestPath = join(manifestDir, 'runtime-manifest.json');
  await run(process.execPath, [join(here, 'verify-runtime.mjs'), '--root', fixture, '--manifest', manifestPath]);
  const manifest = JSON.parse(await fs.readFile(manifestPath, 'utf8'));
  if (manifest.runtime.nodeVersion !== '24.22.1' || manifest.runtime.dshVersion !== '0.2.2-rc.1') throw new Error('version detection failed');
  if (manifest.fileIndex.chunks.length < 2 || manifest.licenses.length !== 2) throw new Error('chunk/license scan failed');

  // Hash corruption must fail.
  const corrupt = join(tmp, 'corrupt'); await fs.cp(fixture, corrupt, { recursive: true });
  await fs.appendFile(join(corrupt, 'node/package.json'), 'tampered');
  let rejected = false;
  try { await run(process.execPath, [join(here, 'verify-runtime.mjs'), '--root', corrupt, '--manifest', manifestPath]); } catch (e) { rejected = /size mismatch|hash mismatch/.test(String(e)); }
  if (!rejected) throw new Error('corrupt file was not rejected');

  // Manifest path traversal must fail before filesystem access.
  const unsafeDir = join(tmp, 'unsafe'); await fs.cp(manifestDir, unsafeDir, { recursive: true });
  const unsafePath = join(unsafeDir, 'runtime-manifest.json'); const unsafe = JSON.parse(await fs.readFile(unsafePath));
  unsafe.fileIndex.chunks[0].file = '../escape.json'; await fs.writeFile(unsafePath, JSON.stringify(unsafe));
  rejected = false;
  try { await run(process.execPath, [join(here, 'verify-runtime.mjs'), '--root', fixture, '--manifest', unsafePath]); } catch (e) { rejected = /unsafe chunk path/.test(String(e)); }
  if (!rejected) throw new Error('path traversal was not rejected');

  // Pack only the tiny fixture; verify dry-run and explicit execute.
  const dryOut = join(tmp, 'dry'); const dry = await run('bash', [join(here, 'pack-runtime.sh'), '--source-root', fixture, '--out', dryOut]);
  if (!/dry-run only/.test(dry.out)) throw new Error('pack dry-run guard missing');
  try { await fs.stat(dryOut); throw new Error('dry-run created output'); } catch (e) { if (e.code !== 'ENOENT') throw e; }
  const packed = join(tmp, 'packed');
  await run('bash', [join(here, 'pack-runtime.sh'), '--source-root', fixture, '--out', packed, '--part-bytes', '256', '--compression', 'gzip', '--execute']);
  const parts = (await fs.readdir(packed)).filter(x => x.startsWith('part-'));
  if (!parts.length) throw new Error('fixture pack made no parts');
  console.log(JSON.stringify({ ok: true, fixtureFiles: manifest.payload.files, checksumChunks: manifest.fileIndex.chunks.length, licenses: manifest.licenses.length, packedParts: parts.length, tests: ['valid manifest', 'hash corruption rejected', 'path traversal rejected', 'dry-run guard', 'tiny fixture pack'] }, null, 2));
} finally {
  await fs.rm(tmp, { recursive: true, force: true });
}
