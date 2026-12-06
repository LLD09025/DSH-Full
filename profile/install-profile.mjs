#!/usr/bin/env node
import { promises as fs } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const sourcePlugin = resolve(here, '../host-plugin')
let home = process.env.DSH_HOME || join(process.env.HOME || '', '.dsh')
let profile = 'dsh-full'
for (let i = 2; i < process.argv.length; i++) {
  if (process.argv[i] === '--home') home = resolve(process.argv[++i])
  else if (process.argv[i] === '--profile') profile = process.argv[++i]
  else throw new Error(`unknown argument: ${process.argv[i]}`)
}
if (!/^[a-z0-9][a-z0-9-]*$/.test(profile)) throw new Error('unsafe profile name')
const target = join(home, 'profiles', profile)
const pluginTarget = join(target, 'plugins', 'local-dsh-full-host')
await fs.mkdir(join(target, 'plugins'), { recursive: true, mode: 0o700 })
for (const file of ['package.json', 'cordis.yml', 'cordis.patch.yml', 'pnpm-workspace.yaml']) await fs.copyFile(join(here, file), join(target, file))
await fs.rm(pluginTarget, { recursive: true, force: true })
await fs.cp(sourcePlugin, pluginTarget, { recursive: true, filter: path => !path.includes('/test/') && !path.endsWith('/test') })
const moduleDir = join(target, 'node_modules')
await fs.mkdir(moduleDir, { recursive: true })
const moduleLink = join(moduleDir, 'local-dsh-full-host')
await fs.rm(moduleLink, { recursive: true, force: true })
await fs.symlink('../plugins/local-dsh-full-host', moduleLink, 'dir')
// Production payload resolves this as a profile-relative file dependency.
const manifestPath = join(target, 'package.json')
const manifest = JSON.parse(await fs.readFile(manifestPath, 'utf8'))
manifest.dependencies['local-dsh-full-host'] = 'file:./plugins/local-dsh-full-host'
await fs.writeFile(manifestPath, `${JSON.stringify(manifest, null, 2)}\n`, { mode: 0o600 })
console.log(JSON.stringify({ home, profile, target, plugin: pluginTarget }, null, 2))
