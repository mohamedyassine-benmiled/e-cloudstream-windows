#!/usr/bin/env node
// Vendors ONLY the allowlisted E-Cloudstream Sync launcher runtime files from the
// private e-cloudstream-sync checkout into the staging directory used by the
// e-cloudstream packaging build.
//
//   node tools/sync/vendor-sync.mjs [--source <dir>] [--out <dir>] [--check]
//
// Defaults: source = $E_CLOUDSTREAM_SYNC_SOURCE (legacy $EIMON_SYNC_SOURCE) or ../e-cloudstream-sync, out = tools/eimon-sync.
// No dependencies, no network, no git commands, no private CI credentials.
import fs from 'node:fs'
import path from 'node:path'
import { createHash } from 'node:crypto'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(here, '..', '..')
const allowlistFile = path.join(here, 'allowlist.json')
const manifestName = 'vendor-manifest.json'
const forbiddenRuntimeFiles = new Set(['src/server.mjs', 'src/owner.mjs'])
const usage = 'Usage: node tools/sync/vendor-sync.mjs [--source <dir>] [--out <dir>] [--check]'

const forbiddenPatterns = [
  { name: 'private key block', re: /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----/ },
  { name: 'GitHub token', re: /\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\b|\bgithub_pat_[A-Za-z0-9_]{20,}\b/ },
  { name: 'OpenAI-style secret key', re: /\bsk-[A-Za-z0-9_-]{20,}\b/ },
  { name: 'AWS access key id', re: /\bAKIA[0-9A-Z]{16}\b/ },
  { name: 'Slack token', re: /\bxox[baprs]-[A-Za-z0-9-]{10,}\b/ },
  { name: 'private IPv4 address', re: /(?<![\d.])(?:10\.\d{1,3}\.\d{1,3}\.\d{1,3}|192\.168\.\d{1,3}\.\d{1,3}|172\.(?:1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3})(?![\d.])/ },
]

function fail(message) {
  console.error(`vendor-sync: ${message}`)
  process.exit(1)
}

function parseArgs(argv) {
  const opts = { check: false }
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i]
    if (arg === '--help' || arg === '-h') { console.log(usage); process.exit(0) }
    else if (arg === '--check') opts.check = true
    else if (arg === '--source' || arg === '--out') {
      const value = argv[++i]
      if (!value || value.startsWith('--')) fail(`${arg} needs a directory\n${usage}`)
      opts[arg.slice(2)] = path.resolve(value)
    } else fail(`unknown argument: ${arg}\n${usage}`)
  }
  return opts
}

function sha256(bytes) {
  return createHash('sha256').update(bytes).digest('hex')
}

function readAllowlist() {
  let raw
  try { raw = fs.readFileSync(allowlistFile, 'utf8') } catch (e) { fail(`cannot read ${allowlistFile}: ${e.message}`) }
  let allow
  try { allow = JSON.parse(raw) } catch (e) { fail(`allowlist.json is not valid JSON: ${e.message}`) }
  if (!allow || allow.schema !== 1 || !Array.isArray(allow.files) || allow.files.length === 0) fail('allowlist.json has an unsupported shape')
  if (typeof allow.entrypoint !== 'string' || !allow.files.includes(allow.entrypoint)) fail('allowlist.json entrypoint is not in files')
  const seen = new Set()
  for (const rel of allow.files) {
    if (typeof rel !== 'string' || !/^(?:package\.json|src\/[A-Za-z0-9._-]+\.mjs)$/.test(rel) || rel.includes('..') || rel.startsWith('/')) {
      fail(`allowlist entry is not an allowed runtime path: ${JSON.stringify(rel)}`)
    }
    if (rel === manifestName || rel === 'RUNTIME-NOTICE.txt' || rel === 'LICENSE-node.txt') fail(`allowlist entry collides with a generated file: ${rel}`)
    if (seen.has(rel)) fail(`duplicate allowlist entry: ${rel}`)
    if (forbiddenRuntimeFiles.has(rel)) fail(`allowlist entry is a server-only runtime module and must not be published: ${rel}`)
    seen.add(rel)
  }
  if (!allow.files.includes('src/launcher.mjs')) fail('allowlist must include src/launcher.mjs')
  if (!Array.isArray(allow.forbiddenLiterals)) fail('allowlist.json forbiddenLiterals must be a list')
  return allow
}

function assertSafeContent(rel, bytes, allow) {
  const text = bytes.toString('utf8')
  if (text.includes('\u0000')) fail(`${rel} contains NUL bytes`)
  for (const lit of allow.forbiddenLiterals) {
    if (typeof lit === 'string' && lit.length > 0 && text.includes(lit)) {
      fail(`${rel} contains a forbidden personal or server literal`)
    }
  }
  for (const p of forbiddenPatterns) {
    if (p.re.test(text)) fail(`${rel} looks like it contains a secret (${p.name})`)
  }
}

function readSourceFile(sourceRoot, rel, allow) {
  const full = path.join(sourceRoot, ...rel.split('/'))
  let st
  try { st = fs.lstatSync(full) } catch { fail(`missing allowlisted source file: ${rel}`) }
  if (st.isSymbolicLink()) fail(`allowlisted source file is a symlink: ${rel}`)
  if (!st.isFile()) fail(`allowlisted source path is not a regular file: ${rel}`)
  const realRoot = fs.realpathSync(sourceRoot)
  const realFull = fs.realpathSync(full)
  if (!realFull.startsWith(realRoot + path.sep)) fail(`allowlisted source file escapes the source folder: ${rel}`)
  const bytes = fs.readFileSync(full)
  assertSafeContent(rel, bytes, allow)
  return bytes
}

function assertExactClosure(allow, contents) {
  const allowed = new Set(allow.files)
  const graph = new Map()
  // every module specifier: static `import ... from`, `export ... from`, side-effect `import 'x'`, and `import('x')`
  const specifierRe = /(?:\bfrom\s*|\bimport\s*\(\s*|\bimport\s*)(['"])([^'"\r\n]*)\1/g
  // a dynamic import whose target is not a string literal cannot be checked, so it is refused
  const nonLiteralImportRe = /\bimport\s*\(\s*(?![\s'"])/
  for (const [rel, bytes] of contents) {
    if (!rel.endsWith('.mjs')) continue
    graph.set(rel, [])
    const text = bytes.toString('utf8')
    if (nonLiteralImportRe.test(text)) fail(`${rel} has a dynamic import() of a non-literal target, which cannot be checked`)
    let m
    while ((m = specifierRe.exec(text))) {
      const spec = m[2]
      // Node built-ins are fixed by the runtime itself; anything else must be a ./ sibling listed in the allowlist
      if (spec.startsWith('node:')) continue
      if (!spec.startsWith('./')) {
        fail(`${rel} imports ${JSON.stringify(spec)}: only node: built-ins and ./ files of the allowlist are allowed`)
      }
      const target = path.posix.normalize(path.posix.join(path.posix.dirname(rel), spec))
      if (forbiddenRuntimeFiles.has(target)) fail(`${rel} imports excluded server-only runtime module ${target}`)
      if (!allowed.has(target)) fail(`allowlist is not the exact runtime closure: ${rel} imports ${target}, which is not allowlisted`)
      graph.get(rel).push(target)
    }
  }
  const reachable = new Set()
  const visit = (rel) => { if (reachable.has(rel)) return; reachable.add(rel); for (const dep of graph.get(rel) ?? []) visit(dep) }
  visit(allow.entrypoint)
  const unreachable = [...allowed].filter((rel) => rel.endsWith('.mjs') && !reachable.has(rel))
  if (unreachable.length) fail(`allowlist contains unreachable runtime files: ${unreachable.sort().join(', ')}`)
}

function buildManifest(sourceRoot, allow) {
  const files = {}
  const contents = new Map()
  for (const rel of [...allow.files].sort()) {
    const bytes = readSourceFile(sourceRoot, rel, allow)
    contents.set(rel, bytes)
    files[rel] = { sha256: sha256(bytes), size: bytes.length }
  }
  assertExactClosure(allow, contents)
  return {
    contents,
    manifest: { schema: 1, entrypoint: allow.entrypoint, files },
  }
}

function serializeManifest(manifest) {
  return JSON.stringify(manifest, null, 2) + '\n'
}

function verifyExisting(outRoot, expected) {
  if (!fs.existsSync(outRoot) || !fs.statSync(outRoot).isDirectory()) fail(`staging directory does not exist: ${outRoot}`)
  const allowed = new Set([...expected.contents.keys(), manifestName])
  const actual = []
  const walk = (dir) => {
    for (const name of fs.readdirSync(dir).sort()) {
      const full = path.join(dir, name)
      const st = fs.lstatSync(full)
      if (st.isSymbolicLink()) fail(`staged path is a symlink: ${path.relative(outRoot, full)}`)
      if (st.isDirectory()) walk(full)
      else if (st.isFile()) actual.push(path.relative(outRoot, full).split(path.sep).join('/'))
      else fail(`staged path is not a regular file or directory: ${path.relative(outRoot, full)}`)
    }
  }
  walk(outRoot)
  for (const rel of actual) {
    if (!allowed.has(rel)) fail(`unexpected file in staging directory: ${rel}`)
  }
  for (const [rel, bytes] of expected.contents) {
    let staged
    try { staged = fs.readFileSync(path.join(outRoot, ...rel.split('/'))) } catch { fail(`missing staged file: ${rel}`) }
    if (!staged.equals(bytes)) fail(`staged file differs from allowlisted source: ${rel}`)
  }
  let manifestText
  try { manifestText = fs.readFileSync(path.join(outRoot, manifestName), 'utf8') } catch { fail(`missing ${manifestName} in staging directory`) }
  if (manifestText !== serializeManifest(expected.manifest)) fail(`${manifestName} is stale or hand-edited; rerun vendor-sync.mjs`)
}

function main() {
  const opts = parseArgs(process.argv.slice(2))
  const allow = readAllowlist()
  const sourceRoot = path.resolve(opts.source ?? process.env.E_CLOUDSTREAM_SYNC_SOURCE ?? process.env.EIMON_SYNC_SOURCE ?? path.join(repoRoot, '..', 'e-cloudstream-sync'))
  const outRoot = path.resolve(opts.out ?? path.join(repoRoot, 'tools', 'eimon-sync'))

  let st
  try { st = fs.statSync(sourceRoot) } catch { fail(`source folder not found: ${sourceRoot}`) }
  if (!st.isDirectory()) fail(`source path is not a folder: ${sourceRoot}`)
  const realSource = fs.realpathSync(sourceRoot)
  if (outRoot === repoRoot || repoRoot.startsWith(outRoot + path.sep)) fail('refusing to use the repository root or its parent as output directory')
  const realOut = fs.existsSync(outRoot) ? fs.realpathSync(outRoot) : outRoot
  if (realOut === realSource || realOut.startsWith(realSource + path.sep) || realSource.startsWith(realOut + path.sep)) {
    fail('output directory must not overlap the source folder')
  }

  const expected = buildManifest(sourceRoot, allow)
  if (opts.check) {
    verifyExisting(outRoot, expected)
    console.log(`vendor-sync: OK (${allow.files.length} runtime files match ${sourceRoot})`)
    return
  }

  // Staging replaces the output folder. Only a folder this script made before (it has the manifest) or an empty one may be replaced:
  // a --out that points at someone's own folder must never be deleted.
  if (fs.existsSync(outRoot)) {
    if (!fs.statSync(outRoot).isDirectory()) fail(`output path is not a folder: ${outRoot}`)
    const nonEmpty = fs.readdirSync(outRoot).length > 0
    if (nonEmpty && !fs.existsSync(path.join(outRoot, manifestName))) {
      fail(`refusing to replace ${outRoot}: it is not empty and has no ${manifestName}; choose an empty folder or a folder staged by vendor-sync.mjs`)
    }
  }
  fs.rmSync(outRoot, { recursive: true, force: true })
  for (const [rel, bytes] of expected.contents) {
    const dest = path.join(outRoot, ...rel.split('/'))
    fs.mkdirSync(path.dirname(dest), { recursive: true })
    fs.writeFileSync(dest, bytes)
  }
  fs.writeFileSync(path.join(outRoot, manifestName), serializeManifest(expected.manifest))
  console.log(`vendor-sync: staged ${allow.files.length} runtime files into ${path.relative(repoRoot, outRoot).split(path.sep).join('/')}`)
  console.log('vendor-sync: review the staged files locally; commit them only as described in tools/sync/README.md')
}

main()
