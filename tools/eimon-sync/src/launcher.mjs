// Module C: launcher. Opens one person's profile: sync, run the app, sync again.
//
// Every step is exported as a function that takes injectable dependencies
// (spawn, listProcesses, portInUse, portAnswers, notify, now, sleep, platform,
// homeDir, env, processStartTime, onRestoreStep). portInUse is the bind probe
// for pre-launch checks; portAnswers only connects and is used while a session
// runs, so the launcher never binds the port the app is about to bind.
// The CLI at the bottom is a thin wrapper.
//
// Restore effect (rule 10): restore swaps the five data folders back to a backup
// and keeps the sync state. The next sync therefore merges the restored content
// as an ordinary edit: items added after the backup look like removals, and the
// client's mass-delete guard stops the sync with MASS_DELETE if too much would
// disappear (25+ items and 40%+ of a side). Nothing is lost; the local copy opens.
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import net from 'node:net'
import https from 'node:https'
import { spawn as nodeSpawn, spawnSync as nodeSpawnSync } from 'node:child_process'
import { createHash, randomBytes, randomInt, timingSafeEqual, X509Certificate } from 'node:crypto'
import { pathToFileURL } from 'node:url'
import { SyncError, canonicalJson, parsePairing, ID_RE, readSetting } from './types.mjs'
import {
  createClient, syncProfile, writeFileAtomicSync, pushLive, loadBaseSnapshot, composeLiveLocal,
} from './client.mjs'
import {
  exportSnapshot, readFileBlob, applySnapshot, checkSnapshot, exportHistorySnapshot, isHistoryItemKey,
} from './profile.mjs'
import { readStore, writeStore } from './prefs.mjs'
import { generateProfileKey, normalizeProfileKey } from './crypto.mjs'

export const PORT_MIN = 53000
export const PORT_MAX = 53999
export const RESERVED_PORT_MIN = 52525
export const RESERVED_PORT_MAX = 52536
export const KEEP_BACKUPS = 10
export const FREE_WAIT_MS = 10_000
export const FAIL_WAIT_MS = 3_000
export const POLL_MS = 500
export const ANSWER_TIMEOUT_MS = 400
export const LOCK_STALE_MS = 60_000
export const AFTER_EXIT_TIMEOUT_MS = 30_000
export const AFTER_EXIT_FINAL_SYNC_TIMEOUT_MS = 10 * 60 * 1000
export const BACKUP_ITEMS = Object.freeze([
  'shared_prefs', 'shared_prefs_host', 'shared_prefs_runtime', 'files/Extensions', 'eimon-sync',
])
const ADD_OPENS = '--add-opens=java.desktop/java.awt.event=ALL-UNNAMED'
const REMOVE_CLOUD_OPTIONS = [
  '-Dcloudstream.data', '-Dcloudstream.ipcport', '-Dcloudstream.downloads', '-Dcloudstream.devport',
]
const PINNED_OPTION_RE = /-Dcloudstream\.(?:data|ipcport|downloads)(?![A-Za-z0-9_.-])/
// Handoff markers. The current names are set on every supervised child; the legacy
// EIMON_SYNC_ names are set too so older apps keep working, and are read as a fallback.
const MARKER_ACTIVE_PROFILE = 'E_CLOUDSTREAM_SYNC_ACTIVE_PROFILE_ID'
const MARKER_SUPERVISOR = 'E_CLOUDSTREAM_SYNC_SUPERVISOR_PID'
const LEGACY_MARKER_ACTIVE_PROFILE = 'EIMON_SYNC_ACTIVE_PROFILE_ID'
const LEGACY_MARKER_SUPERVISOR = 'EIMON_SYNC_SUPERVISOR_PID'
const REFUSAL_TEXT = {
  LOCAL_EMPTY: 'The local profile looks empty or damaged. Restore a backup before opening.',
  STORE_UNREADABLE: 'The local profile settings could not be read. Restore a backup before opening.',
  SETTINGS_INVALID: 'The local profile settings are not valid. Restore a backup before opening.',
}
const USAGE = 'Usage: config --app <path> | pair | connect <host[:port]> [--json] | profile add <id> <name> | ' +
  'profile export <name> | profile join | profile list | open <name> [--tv] | open-id <id> [--tv] | sync <name> | ' +
  'backups <name> | restore <name> <timestamp>'

const isObject = (v) => v !== null && typeof v === 'object' && !Array.isArray(v)
const isWinPlatform = (platform) => platform === 'win32'
const hostIsWin = () => process.platform === 'win32'

function randHex(bytes) { return randomBytes(bytes).toString('hex') }
function plural(n, one, many) { return `${n} ${n === 1 ? one : many}` }

function isValidPort(port) {
  return Number.isInteger(port) && port >= PORT_MIN && port <= PORT_MAX &&
    !(port >= RESERVED_PORT_MIN && port <= RESERVED_PORT_MAX)
}

function validateName(name, code = 'BAD_ARGS') {
  if (typeof name !== 'string' || name.length === 0 || name.length > 120 ||
      name.trim().length === 0 || /[\x00-\x1f\x7f]/.test(name)) {
    throw new SyncError(code, 'Profile name is invalid')
  }
  return name
}

// ---------------------------------------------------------------- paths and safety

function computePaths(platform, userHome, env) {
  const win = isWinPlatform(platform)
  const stdBase = win
    ? (env.APPDATA || path.join(userHome, 'AppData', 'Roaming'))
    : (env.XDG_DATA_HOME || path.join(userHome, '.local', 'share'))
  const standard = path.resolve(stdBase, 'CloudStream')
  const explicit = readSetting(env, 'HOME')
  let home
  if (typeof explicit === 'string' && explicit.length > 0) home = path.resolve(explicit)
  else if (win) home = path.resolve(env.LOCALAPPDATA || path.join(userHome, 'AppData', 'Local'), 'EimonSync')
  else home = path.resolve(env.XDG_DATA_HOME || path.join(userHome, '.local', 'share'), 'eimon-sync')
  return { home, standard }
}

/** Home and standard CloudStream data folder for the given injected platform/home/env. */
export function resolveHomePaths(deps = {}) {
  const platform = deps.platform ?? process.platform
  const env = deps.env ?? process.env
  const userHome = typeof deps.homeDir === 'function' ? deps.homeDir() : (deps.homeDir ?? os.homedir())
  return computePaths(platform, userHome, env)
}

function lstatOrNull(p) {
  try { return fs.lstatSync(p) } catch (e) {
    if (e && (e.code === 'ENOENT' || e.code === 'ENOTDIR')) return null
    throw new SyncError('UNSAFE_PATH', 'A launcher folder could not be inspected')
  }
}

function realResolve(p) {
  let cur = path.resolve(p)
  const tail = []
  for (;;) {
    let real
    try { real = fs.realpathSync(cur) } catch (e) {
      if (!e || (e.code !== 'ENOENT' && e.code !== 'ENOTDIR')) {
        throw new SyncError('UNSAFE_PATH', 'A launcher folder could not be resolved')
      }
      const parent = path.dirname(cur)
      if (parent === cur) return path.resolve(p)
      tail.push(path.basename(cur))
      cur = parent
      continue
    }
    return tail.length ? path.join(real, ...tail.reverse()) : real
  }
}

function comparePath(p, platform) {
  const resolved = path.resolve(p)
  return (hostIsWin() || isWinPlatform(platform)) ? resolved.toLowerCase() : resolved
}

function pathsOverlap(a, b, platform) {
  const la = comparePath(a, platform)
  const lb = comparePath(b, platform)
  if (la === lb) return true
  const sep = path.sep
  const childOf = (child, parent) => child.startsWith(parent.endsWith(sep) ? parent : parent + sep)
  return childOf(la, lb) || childOf(lb, la)
}

function assertNoLinks(root) {
  const st = lstatOrNull(root)
  if (!st) return
  if (st.isSymbolicLink()) throw new SyncError('UNSAFE_PATH', 'A launcher folder is a symlink or junction')
  if (!st.isDirectory()) throw new SyncError('UNSAFE_PATH', 'A launcher path is not a folder')
  let names
  try { names = fs.readdirSync(root) } catch { throw new SyncError('UNSAFE_PATH', 'A launcher folder could not be read') }
  for (const name of names) {
    const full = path.join(root, name)
    const est = lstatOrNull(full)
    if (!est) continue
    if (est.isSymbolicLink()) throw new SyncError('UNSAFE_PATH', 'A launcher folder is a symlink or junction')
    if (est.isDirectory()) assertNoLinks(full)
  }
}

function readConfiguredAppPath(home) {
  let text
  try { text = fs.readFileSync(path.join(home, 'config.json'), 'utf8') } catch { return null }
  let cfg
  try { cfg = JSON.parse(text) } catch { return null }
  if (!isObject(cfg) || typeof cfg.app !== 'string' || cfg.app.length === 0 || /[\x00-\x1f\x7f]/.test(cfg.app)) return null
  return cfg.app
}

/** Folders beside the configured app that a portable or installed update replaces. */
function protectedUpdateTrees(appPath, platform) {
  const exeDir = path.dirname(path.resolve(appPath))
  const installRoot = isWinPlatform(platform)
    ? exeDir
    : (path.basename(exeDir) === 'bin' ? path.dirname(exeDir) : exeDir)
  return ['eimon-sync', 'app', 'runtime'].map((name) => path.join(installRoot, name))
}

function assertSafeHomeLocation(ctx, extraAppPath = null) {
  const homeAbs = path.resolve(ctx.home)
  const standardAbs = path.resolve(ctx.standard)
  const homeReal = realResolve(homeAbs)
  const standardReal = realResolve(standardAbs)
  for (const a of [homeAbs, homeReal]) {
    for (const b of [standardAbs, standardReal]) {
      if (pathsOverlap(a, b, ctx.platform)) {
        throw new SyncError('UNSAFE_PATH', 'The launcher folder must not equal, contain or lie inside the standard CloudStream data folder')
      }
    }
  }
  const appPaths = []
  if (typeof extraAppPath === 'string' && extraAppPath.length > 0) appPaths.push(extraAppPath)
  const configuredApp = readConfiguredAppPath(ctx.home)
  if (configuredApp !== null && configuredApp !== extraAppPath) appPaths.push(configuredApp)
  for (const appPath of appPaths) {
    if (typeof appPath !== 'string' || appPath.length === 0 || /[\x00-\x1f\x7f]/.test(appPath)) continue
    for (const tree of protectedUpdateTrees(appPath, ctx.platform)) {
      const treeAbs = path.resolve(tree)
      if (treeAbs === path.parse(treeAbs).root) continue
      const treeReal = realResolve(treeAbs)
      for (const a of [homeAbs, homeReal]) {
        for (const b of [treeAbs, treeReal]) {
          if (pathsOverlap(a, b, ctx.platform)) {
            throw new SyncError('UNSAFE_PATH',
              'The launcher folder must not equal, contain or lie inside the CloudStream program folders that an update replaces')
          }
        }
      }
    }
  }
  assertNoLinks(homeAbs)
}

/** Refuse a home overlapping standard data or replaceable program folders, or containing links. */
export function assertSafeHome(ctx) {
  assertSafeHomeLocation(ctx)
  // Finish or roll back an interrupted connect profile move before anything
  // reads or changes this home.
  reconcileConnectJournal(ctx)
}

function mkdirPrivate(dir) {
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
  chmodBestEffort(dir, 0o700)
}

function chmodBestEffort(file, mode) {
  if (hostIsWin()) return
  try { fs.chmodSync(file, mode) } catch { /* best effort */ }
}

function fsyncDirBestEffort(dir) {
  if (hostIsWin()) return
  let fd
  try {
    fd = fs.openSync(dir, 'r')
    fs.fsyncSync(fd)
  } catch { /* not all filesystems allow opening a directory */ } finally {
    if (fd !== undefined) { try { fs.closeSync(fd) } catch { /* ignore */ } }
  }
}

// ---------------------------------------------------------------- environment for the app

/** Split a JAVA_TOOL_OPTIONS string the way the JVM launcher does (quotes group, no escapes). */
export function tokenizeJavaOptions(str) {
  const s = typeof str === 'string' ? str : ''
  const tokens = []
  let i = 0
  while (i < s.length) {
    while (i < s.length && /\s/.test(s[i])) i++
    if (i >= s.length) break
    let raw = ''
    let value = ''
    while (i < s.length && !/\s/.test(s[i])) {
      const ch = s[i]
      if (ch === '"' || ch === "'") {
        raw += ch
        i++
        while (i < s.length && s[i] !== ch) { raw += s[i]; value += s[i]; i++ }
        if (i < s.length) { raw += s[i]; i++ }
      } else {
        raw += ch
        value += ch
        i++
      }
    }
    tokens.push({ raw, value })
  }
  return tokens
}

function checkJvmPath(p, label) {
  if (typeof p !== 'string' || p.length === 0) throw new SyncError('BAD_PATH', `${label} is empty`)
  if (/[\x00-\x1f\x7f"']/.test(p)) {
    throw new SyncError('BAD_PATH', `${label} contains a quote, newline or control character`)
  }
}

const quoteJvmToken = (token) => `"${token}"`
const isRemovedCloudOption = (value) =>
  REMOVE_CLOUD_OPTIONS.some((k) => value === k || value.startsWith(`${k}=`))

function envKeyMatches(key, name, win) {
  return win ? key.toLowerCase() === name.toLowerCase() : key === name
}

function sanitizeJavaEnvVariable(env, name, win) {
  for (const key of Object.keys(env)) {
    if (!envKeyMatches(key, name, win)) continue
    const tokens = tokenizeJavaOptions(typeof env[key] === 'string' ? env[key] : '')
    const kept = tokens.filter((t) => !isRemovedCloudOption(t.value)).map((t) => t.raw)
    if (kept.length > 0) env[key] = kept.join(' ')
    else delete env[key]
  }
}

function normalizeSupervisorPid(value) {
  if (typeof value === 'number' && Number.isSafeInteger(value) && value > 0 && value <= 0xffffffff) return String(value)
  if (typeof value === 'string' && /^[1-9][0-9]{0,9}$/.test(value)) {
    const n = Number(value)
    if (n > 0 && n <= 0xffffffff) return String(n)
  }
  throw new SyncError('BAD_ARGS', 'Supervisor PID is invalid')
}

/**
 * Child environment: the parent's plus JAVA_TOOL_OPTIONS (existing options kept,
 * earlier profile-pinned cloudstream options removed, our options appended and
 * double-quoted so the JVM keeps spaces and non-ASCII characters intact). The
 * same pinned options are stripped from inherited _JAVA_OPTIONS and
 * JDK_JAVA_OPTIONS, which override JAVA_TOOL_OPTIONS (env names compared
 * case-insensitively on Windows). Stale launcher handoff markers are always
 * removed and, for a supervised app launch, replaced with this profile's ID and
 * this launcher's PID. None of these values are secrets.
 */
export function buildChildEnv({
  baseEnv, dataDir, downloadsDir, port, tv, platform, profileId, supervisorPid,
} = {}) {
  const win = isWinPlatform(platform)
  if (!isValidPort(port)) throw new SyncError('PORT_INVALID', 'Profile port is invalid')
  checkJvmPath(dataDir, 'Profile data folder')
  checkJvmPath(downloadsDir, 'Profile downloads folder')
  const fmt = (p) => win ? p.replaceAll('\\', '/') : p
  const data = fmt(dataDir)
  const downloads = fmt(downloadsDir)
  const env = { ...(baseEnv ?? {}) }
  const toolKeys = Object.keys(env).filter((key) => envKeyMatches(key, 'JAVA_TOOL_OPTIONS', win))
  const existingKey = toolKeys.includes('JAVA_TOOL_OPTIONS') ? 'JAVA_TOOL_OPTIONS' : toolKeys[0]
  const existing = existingKey !== undefined && typeof env[existingKey] === 'string' ? env[existingKey] : ''
  const tokens = tokenizeJavaOptions(existing)
  const kept = tokens
    .filter((t) => !isRemovedCloudOption(t.value))
    .map((t) => t.raw)
  const added = [
    quoteJvmToken(`-Dcloudstream.data=${data}`),
    quoteJvmToken(`-Dcloudstream.ipcport=${port}`),
    quoteJvmToken(`-Dcloudstream.downloads=${downloads}`),
    quoteJvmToken('-Dcloudstream.devport=disabled'),
  ]
  if (!win && !tokens.some((t) => t.value === ADD_OPENS)) added.push(quoteJvmToken(ADD_OPENS))
  for (const key of toolKeys) delete env[key]
  env.JAVA_TOOL_OPTIONS = [...kept, ...added].join(' ')
  sanitizeJavaEnvVariable(env, '_JAVA_OPTIONS', win)
  sanitizeJavaEnvVariable(env, 'JDK_JAVA_OPTIONS', win)
  for (const marker of [
    MARKER_ACTIVE_PROFILE, MARKER_SUPERVISOR, LEGACY_MARKER_ACTIVE_PROFILE, LEGACY_MARKER_SUPERVISOR, 'CLOUDSTREAM_TV',
  ]) {
    for (const key of Object.keys(env)) {
      if (envKeyMatches(key, marker, win)) delete env[key]
    }
  }
  // Set by a jpackage app for itself and inherited here when the app hands off to us. The app we start
  // would take it to mean it is already set up, and fail with "Could not create the Java Virtual Machine".
  delete env._JPACKAGE_LAUNCHER
  if (profileId !== undefined || supervisorPid !== undefined) {
    if (typeof profileId !== 'string' || !ID_RE.test(profileId)) {
      throw new SyncError('PROFILE_INVALID', 'Profile ID is invalid')
    }
    const supervisor = normalizeSupervisorPid(supervisorPid)
    env[MARKER_ACTIVE_PROFILE] = profileId
    env[MARKER_SUPERVISOR] = supervisor
    env[LEGACY_MARKER_ACTIVE_PROFILE] = profileId
    env[LEGACY_MARKER_SUPERVISOR] = supervisor
  }
  env.CLOUDSTREAM_TV = tv ? '1' : '0'
  return env
}

// ---------------------------------------------------------------- default OS helpers

/**
 * Bind probe for pre-launch/apply/backup/restore checks, when no app of this
 * profile is starting: true when the port cannot be bound (never connects).
 * Resolves only after every probe server is fully closed.
 */
export function defaultPortInUse(port) {
  const probe = (host) => new Promise((resolve) => {
    const srv = net.createServer()
    let settled = false
    const finish = (busy) => { if (!settled) { settled = true; resolve(busy) } }
    const timer = setTimeout(() => finish(true), 3000)
    if (typeof timer.unref === 'function') timer.unref()
    srv.once('error', () => { clearTimeout(timer); finish(true) })
    try {
      srv.listen({ host, port, exclusive: true }, () => {
        srv.close(() => { clearTimeout(timer); finish(false) })
      })
    } catch {
      clearTimeout(timer)
      finish(true)
    }
  })
  return probe('127.0.0.1').then((busy) => busy ? true : probe('0.0.0.0'))
}

/**
 * Ask whether the profile's app answers on 127.0.0.1:<port>: connect, send
 * nothing, destroy. Used while a session runs (including an in-app restart gap)
 * so the launcher never binds the port the app is about to bind. A 400 ms
 * timeout with no connection means "not answering" (same rule as the app).
 */
export function defaultPortAnswers(port) {
  return new Promise((resolve) => {
    let settled = false
    let sock
    const finish = (answers) => {
      if (settled) return
      settled = true
      try { if (sock) sock.destroy() } catch { /* ignore */ }
      resolve(answers)
    }
    try {
      sock = net.connect({ host: '127.0.0.1', port })
    } catch {
      finish(false)
      return
    }
    sock.setTimeout(ANSWER_TIMEOUT_MS)
    sock.once('connect', () => finish(true))
    sock.once('timeout', () => finish(false))
    sock.once('error', () => finish(false))
  })
}

/** A running CloudStream main process (packaged app or development java command). */
export function isCloudStreamProcess(proc) {
  if (!proc) return false
  const name = path.basename(String(proc.name ?? '')).toLowerCase()
  if (/^cloudstream(-desktop)?(\.exe)?$/.test(name)) return true
  const cmdline = Array.isArray(proc.cmdline) ? proc.cmdline.join(' ') : String(proc.cmdline ?? '')
  return /(^|[\s"'=])com\.lagradost\.desktop\.(MainKt|Main)(\s|$|["'])/.test(cmdline)
}

/** List running processes (pid, name, cmdline). Injected in tests; never used to signal anything. */
export function defaultListProcesses() {
  if (hostIsWin()) {
    const script = "[Console]::OutputEncoding=[Text.Encoding]::UTF8; " +
      "Get-CimInstance Win32_Process | Where-Object { $_.Name -match '(?i)^(cloudstream(-desktop)?|java|javaw)(\\.exe)?$' } | " +
      'Select-Object ProcessId,Name,CommandLine | ConvertTo-Json -Compress'
    const r = nodeSpawnSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', script], {
      encoding: 'utf8', windowsHide: true, timeout: 15_000, maxBuffer: 8 * 1024 * 1024,
    })
    if (r.error || r.status !== 0) throw new SyncError('PROCESS_LIST_FAILED', 'Running programs could not be checked')
    const text = (r.stdout ?? '').trim()
    if (!text) return []
    let parsed
    try { parsed = JSON.parse(text) } catch { throw new SyncError('PROCESS_LIST_FAILED', 'Running programs could not be checked') }
    const list = Array.isArray(parsed) ? parsed : [parsed]
    return list.filter(Boolean).map((p) => ({
      pid: Number(p.ProcessId), name: String(p.Name ?? ''), cmdline: String(p.CommandLine ?? ''),
    }))
  }
  let names
  try { names = fs.readdirSync('/proc') } catch { throw new SyncError('PROCESS_LIST_FAILED', 'Running programs could not be checked') }
  const out = []
  for (const n of names) {
    if (!/^\d+$/.test(n)) continue
    try {
      const raw = fs.readFileSync(`/proc/${n}/cmdline`, 'utf8')
      const parts = raw.split('\0').filter((x) => x.length > 0)
      if (parts.length === 0) continue
      let name = path.basename(parts[0])
      try { name = fs.readFileSync(`/proc/${n}/comm`, 'utf8').trim() || name } catch { /* keep argv0 */ }
      out.push({ pid: Number(n), name, cmdline: parts.join(' ') })
    } catch { /* process ended or not readable */ }
  }
  return out
}

const ownStartCache = new Map()

/**
 * Linux process start identity: boot ID plus start ticks from /proc/<pid>/stat.
 * The boot ID keeps identities distinct across reboots (ticks restart at boot).
 * Remains null when the process is gone; throws when it cannot be inspected.
 */
export function readLinuxProcessStartTime(pid, procRoot = '/proc') {
  if (!Number.isInteger(pid) || pid <= 0) return null
  let stat
  try { stat = fs.readFileSync(path.join(procRoot, String(pid), 'stat'), 'utf8') } catch (e) {
    if (e && (e.code === 'ENOENT' || e.code === 'ESRCH')) return null
    throw new SyncError('PROCESS_QUERY_FAILED', 'A running process could not be checked')
  }
  const close = stat.lastIndexOf(')')
  if (close < 0) throw new SyncError('PROCESS_QUERY_FAILED', 'A running process could not be checked')
  const fields = stat.slice(close + 2).trim().split(/\s+/)
  const start = fields[19]
  if (!start || !/^\d+$/.test(start)) throw new SyncError('PROCESS_QUERY_FAILED', 'A running process could not be checked')
  let bootId
  try {
    bootId = fs.readFileSync(path.join(procRoot, 'sys', 'kernel', 'random', 'boot_id'), 'utf8').trim()
  } catch {
    throw new SyncError('PROCESS_QUERY_FAILED', 'A running process could not be checked')
  }
  if (!bootId) throw new SyncError('PROCESS_QUERY_FAILED', 'A running process could not be checked')
  return `${bootId}:${start}`
}

/** Process start identity for lock staleness: string when alive, null when gone, throws when unknown. */
export function defaultProcessStartTime(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return null
  if (hostIsWin()) {
    if (pid === process.pid && ownStartCache.has(pid)) return ownStartCache.get(pid)
    const script = `$p = Get-Process -Id ${pid} -ErrorAction SilentlyContinue; ` +
      "if ($null -eq $p) { [Console]::Out.Write('GONE') } else { [Console]::Out.Write($p.StartTime.ToFileTimeUtc()) }"
    const r = nodeSpawnSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', script], {
      encoding: 'utf8', windowsHide: true, timeout: 15_000,
    })
    if (r.error || r.status !== 0) throw new SyncError('PROCESS_QUERY_FAILED', 'A running process could not be checked')
    const out = (r.stdout ?? '').trim()
    if (out === 'GONE') return null
    if (!/^\d+$/.test(out)) throw new SyncError('PROCESS_QUERY_FAILED', 'A running process could not be checked')
    if (pid === process.pid) ownStartCache.set(pid, out)
    return out
  }
  return readLinuxProcessStartTime(pid)
}

/**
 * Default child process launcher: no shell, ignored stdio, detached so the app
 * keeps running if the launcher is killed, visible window (windowsHide defaults
 * to false and the caller's value is kept), returns { pid, exited }.
 */
export function spawnProcess(command, args, options = {}) {
  const child = nodeSpawn(command, args, {
    windowsHide: false, ...options, shell: false, stdio: 'ignore', detached: true,
  })
  const exited = new Promise((resolve) => {
    child.once('exit', (code, signal) => resolve({ code, signal }))
    child.once('error', () => resolve({ code: -1, error: true }))
  })
  return { pid: child.pid, exited, child }
}

/** Best-effort dialog that never blocks; 15 s auto-dismiss timeout is built into each tool. */
function defaultDialog(message, platform) {
  try {
    if (isWinPlatform(platform)) {
      if (hostIsWin()) {
        const encoded = Buffer.from(String(message), 'utf16le').toString('base64')
        const script = `$t=[Text.Encoding]::Unicode.GetString([Convert]::FromBase64String('${encoded}')); ` +
          "(New-Object -ComObject WScript.Shell).Popup($t, 15, 'E-Cloudstream Sync', 64) | Out-Null"
        const child = nodeSpawn('powershell.exe', ['-NoProfile', '-NonInteractive', '-WindowStyle', 'Hidden', '-Command', script], {
          detached: true, stdio: 'ignore', windowsHide: true, shell: false,
        })
        child.on('error', () => {})
        child.unref()
        return
      }
    }
    const kd = nodeSpawn('kdialog', ['--title', 'E-Cloudstream Sync', '--passivepopup', String(message), '15'], {
      detached: true, stdio: 'ignore', shell: false,
    })
    kd.on('error', () => {
      try {
        const ns = nodeSpawn('notify-send', ['-t', '15000', '--', 'E-Cloudstream Sync', String(message)], {
          detached: true, stdio: 'ignore', shell: false,
        })
        ns.on('error', () => {})
        ns.unref()
      } catch { /* best effort */ }
    })
    kd.unref()
  } catch { /* best effort */ }
}

function makeDefaultNotify(io, ctx) {
  return (message, info = {}) => {
    const text = String(message)
    if (info.level === 'error') io.error(text)
    else io.log(text)
    if (info.dialog !== false) {
      try { ctx.dialog(text) } catch { /* best effort */ }
    }
  }
}

function makeCtx(deps = {}) {
  const io = deps.io ?? console
  const platform = deps.platform ?? process.platform
  const env = deps.env ?? process.env
  const userHome = typeof deps.homeDir === 'function' ? deps.homeDir() : (deps.homeDir ?? os.homedir())
  const { home, standard } = computePaths(platform, userHome, env)
  const ctx = {
    io, platform, env, userHome, home, standard,
    now: deps.now ?? Date.now,
    sleep: deps.sleep ?? ((ms) => new Promise((resolve) => setTimeout(resolve, ms))),
    pid: deps.pid ?? process.pid,
    spawn: deps.spawn ?? spawnProcess,
    listProcesses: deps.listProcesses ?? defaultListProcesses,
    portInUse: deps.portInUse ?? defaultPortInUse,
    portAnswers: deps.portAnswers ?? defaultPortAnswers,
    processStartTime: deps.processStartTime ?? defaultProcessStartTime,
    readStdin: deps.readStdin ?? (() => fs.readFileSync(0, 'utf8')),
    customReadStdin: typeof deps.readStdin === 'function' ? deps.readStdin : null,
    stdin: deps.stdin ?? null,
    afterExitTimeoutMs: (() => {
      const raw = deps.afterExitTimeoutMs ?? (readSetting(env, 'AFTER_EXIT_TIMEOUT_MS') ?? null)
      if (raw === null || raw === undefined || raw === '') return AFTER_EXIT_TIMEOUT_MS
      const value = Number(raw)
      return Number.isFinite(value) && value > 0 ? value : AFTER_EXIT_TIMEOUT_MS
    })(),
    afterExitFinalSyncTimeoutMs: (() => {
      const raw = deps.afterExitFinalSyncTimeoutMs ??
        (readSetting(env, 'AFTER_EXIT_FINAL_SYNC_TIMEOUT_MS') ?? readSetting(env, 'FINAL_SYNC_TIMEOUT_MS') ?? null)
      if (raw === null || raw === undefined || raw === '') return AFTER_EXIT_FINAL_SYNC_TIMEOUT_MS
      const value = Number(raw)
      return Number.isFinite(value) && value > 0 ? value : AFTER_EXIT_FINAL_SYNC_TIMEOUT_MS
    })(),
    onRestoreStep: typeof deps.onRestoreStep === 'function' ? deps.onRestoreStep : null,
    pollMs: deps.pollMs ?? POLL_MS,
    freeMs: deps.freeMs ?? FREE_WAIT_MS,
    failMs: deps.failMs ?? FAIL_WAIT_MS,
    liveMs: deps.liveMs ?? 60_000,
    liveTimeoutMs: deps.liveTimeoutMs ?? 10_000,
    livePush: typeof deps.livePush === 'function' ? deps.livePush : null,
    dialog: typeof deps.dialog === 'function' ? deps.dialog : (message) => defaultDialog(message, platform),
  }
  ctx.notify = deps.notify ?? makeDefaultNotify(io, ctx)
  return ctx
}

// ---------------------------------------------------------------- config and profiles

function configFile(home) { return path.join(home, 'config.json') }

function validateConfig(cfg) {
  if (!isObject(cfg) || cfg.v !== 1 || !(cfg.app === null || typeof cfg.app === 'string') ||
      !Object.hasOwn(cfg, 'server') || typeof cfg.exclusive !== 'boolean') {
    throw new SyncError('CONFIG_INVALID', 'Launcher config is missing or invalid')
  }
  if (cfg.server !== null) {
    const s = cfg.server
    if (!isObject(s) || typeof s.url !== 'string' || typeof s.cert !== 'string' || typeof s.token !== 'string') {
      throw new SyncError('CONFIG_INVALID', 'Launcher config has an invalid server entry')
    }
    try { createClient({ url: s.url, cert: s.cert, token: s.token }) } catch {
      throw new SyncError('CONFIG_INVALID', 'Launcher config has an invalid server entry')
    }
  }
  return cfg
}

function readConfigIfExists(home) {
  let text
  try { text = fs.readFileSync(configFile(home), 'utf8') } catch (e) {
    if (e && e.code === 'ENOENT') return null
    throw new SyncError('CONFIG_INVALID', 'Launcher config could not be read')
  }
  let cfg
  try { cfg = JSON.parse(text) } catch { throw new SyncError('CONFIG_INVALID', 'Launcher config is invalid') }
  return validateConfig(cfg)
}

function loadConfigCtx(ctx) {
  const cfg = readConfigIfExists(ctx.home)
  if (!cfg) throw new SyncError('CONFIG_INVALID', 'Launcher config is missing; run config --app first')
  return cfg
}

function writeConfigFile(home, cfg) {
  validateConfig(cfg)
  writeFileAtomicSync(configFile(home), JSON.stringify(cfg, null, 2) + '\n', 0o600)
}

/**
 * jpackage java-options in the app's .cfg files are command-line options and
 * override JAVA_TOOL_OPTIONS; a copy pinning our data/ipcport/downloads options
 * would open the wrong profile, so refuse it. A missing .cfg is fine; one that
 * exists but cannot be read refuses. Error messages never include the path.
 */
function assertAppNotPinned(appPath) {
  const exeDir = path.dirname(appPath)
  const dirs = [
    path.join(exeDir, 'app'),
    path.join(exeDir, 'lib', 'app'),
    path.resolve(exeDir, '..', 'lib', 'app'),
  ]
  const seen = new Set()
  const refuseUnreadable = () => new SyncError('APP_PINNED', 'The CloudStream app configuration could not be read')
  for (const dir of dirs) {
    const abs = path.resolve(dir)
    const key = hostIsWin() ? abs.toLowerCase() : abs
    if (seen.has(key)) continue
    seen.add(key)
    let st
    try { st = fs.statSync(abs) } catch (e) {
      if (e && (e.code === 'ENOENT' || e.code === 'ENOTDIR')) continue
      throw refuseUnreadable()
    }
    if (!st.isDirectory()) continue
    let names
    try { names = fs.readdirSync(abs) } catch { throw refuseUnreadable() }
    for (const name of names) {
      if (!name.toLowerCase().endsWith('.cfg')) continue
      let text
      try { text = fs.readFileSync(path.join(abs, name), 'utf8') } catch { throw refuseUnreadable() }
      if (PINNED_OPTION_RE.test(text)) {
        throw new SyncError('APP_PINNED', 'The CloudStream app has pinned launch options that would open the wrong profile')
      }
    }
  }
}

function validateApp(app, ctx) {
  if (typeof app !== 'string' || app.length === 0 || /[\x00-\x1f\x7f]/.test(app)) {
    throw new SyncError('APP_MISSING', 'The CloudStream app path is missing or invalid; run config --app first')
  }
  const resolved = path.resolve(app)
  let st
  try { st = fs.statSync(resolved) } catch {
    throw new SyncError('APP_MISSING', 'The CloudStream app was not found at the configured path')
  }
  if (!st.isFile()) throw new SyncError('APP_MISSING', 'The CloudStream app path is not a file')
  if (!isWinPlatform(ctx.platform)) {
    try { fs.accessSync(resolved, fs.constants.X_OK) } catch {
      throw new SyncError('APP_MISSING', 'The CloudStream app is not executable')
    }
  }
  assertAppNotPinned(resolved)
  return resolved
}

function profilePathsFor(ctx, id) {
  const dir = path.join(ctx.home, 'profiles', id)
  return {
    dir,
    data: path.join(dir, 'data'),
    downloads: path.join(dir, 'downloads'),
    state: path.join(dir, 'state'),
    backups: path.join(dir, 'backups'),
    lock: path.join(dir, 'lock'),
    meta: path.join(dir, 'meta.json'),
    journal: path.join(dir, 'restore.json'),
  }
}

function readProfileMeta(ctx, id) {
  if (!ID_RE.test(id)) throw new SyncError('PROFILE_INVALID', 'A profile folder is invalid')
  const file = path.join(ctx.home, 'profiles', id, 'meta.json')
  let meta
  try { meta = JSON.parse(fs.readFileSync(file, 'utf8')) } catch {
    throw new SyncError('PROFILE_INVALID', 'A profile description is missing or unreadable')
  }
  if (!isObject(meta) || meta.v !== 1 || meta.id !== id || typeof meta.name !== 'string' ||
      typeof meta.key !== 'string' || !isValidPort(meta.port)) {
    throw new SyncError('PROFILE_INVALID', 'A profile description is invalid')
  }
  try { validateName(meta.name, 'PROFILE_INVALID') } catch { throw new SyncError('PROFILE_INVALID', 'A profile description is invalid') }
  try { normalizeProfileKey(meta.key) } catch { throw new SyncError('PROFILE_INVALID', 'A profile description is invalid') }
  return { v: 1, id: meta.id, name: meta.name, key: meta.key, port: meta.port }
}

function scanProfiles(ctx) {
  const profilesDir = path.join(ctx.home, 'profiles')
  let names
  try { names = fs.readdirSync(profilesDir) } catch (e) {
    if (e && e.code === 'ENOENT') return []
    throw new SyncError('PROFILE_INVALID', 'The profiles folder could not be read')
  }
  const metas = []
  const ports = new Set()
  for (const id of names.sort()) {
    if (!ID_RE.test(id)) throw new SyncError('PROFILE_INVALID', 'A profile folder is invalid')
    const dir = path.join(profilesDir, id)
    const st = lstatOrNull(dir)
    if (!st || st.isSymbolicLink() || !st.isDirectory()) throw new SyncError('PROFILE_INVALID', 'A profile folder is invalid')
    const meta = readProfileMeta(ctx, id)
    if (ports.has(meta.port)) throw new SyncError('PORT_CONFLICT', 'Two profiles use the same port')
    ports.add(meta.port)
    metas.push(meta)
  }
  return metas
}

function loadProfile(ctx, name) {
  const metas = scanProfiles(ctx)
  const matches = metas.filter((m) => m.name === name)
  if (matches.length === 0) throw new SyncError('PROFILE_NOT_FOUND', 'No profile has that name')
  if (matches.length > 1) throw new SyncError('AMBIGUOUS_NAME', 'More than one profile has that name')
  return { meta: matches[0], paths: profilePathsFor(ctx, matches[0].id) }
}

function loadProfileById(ctx, id) {
  if (typeof id !== 'string' || !ID_RE.test(id)) throw new SyncError('BAD_ARGS', 'Profile ID is invalid')
  const dir = path.join(ctx.home, 'profiles', id)
  const st = lstatOrNull(dir)
  if (!st) throw new SyncError('PROFILE_NOT_FOUND', 'No profile has that ID')
  if (st.isSymbolicLink() || !st.isDirectory()) throw new SyncError('PROFILE_INVALID', 'A profile folder is invalid')
  if (!lstatOrNull(path.join(dir, 'meta.json'))) throw new SyncError('PROFILE_NOT_FOUND', 'No profile has that ID')
  const meta = readProfileMeta(ctx, id)
  return { meta, paths: profilePathsFor(ctx, id) }
}

function resolveOpenProfile(ctx, selector) {
  if (selector && selector.kind === 'id') return loadProfileById(ctx, selector.id)
  return loadProfile(ctx, selector.name)
}

/** Public profile information plus its folders (never the key). */
export function getProfile(name, deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  const { meta, paths } = loadProfile(ctx, name)
  return { id: meta.id, name: meta.name, port: meta.port, ...paths }
}

/** Public list of profiles (id, name, port only). */
export function listProfiles(deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  return scanProfiles(ctx).map((m) => ({ id: m.id, name: m.name, port: m.port })).sort((a, b) => a.name < b.name ? -1 : a.name > b.name ? 1 : 0)
}

export function configureApp(appPath, deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHomeLocation(ctx)
  if (typeof appPath !== 'string' || appPath.length === 0 || /[\x00-\x1f\x7f]/.test(appPath)) {
    throw new SyncError('BAD_ARGS', 'App path is missing or invalid')
  }
  const app = validateApp(path.resolve(appPath), ctx)
  return withHomeMutationLock(ctx, () => {
    const existing = readConfigIfExists(ctx.home)
    const cfg = existing ? { ...existing, app } : { v: 1, app, server: null, exclusive: true }
    validateConfig(cfg)
    assertSafeHomeLocation(ctx, app)
    writeConfigFile(ctx.home, cfg)
    return { app }
  }, app)
}

export function pairDevice(pairingString, deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  return withHomeMutationLock(ctx, () => {
    if (readConnectJournal(ctx.home)) {
      throw new SyncError('CONNECT_PENDING', 'A device setup is still pending; finish or recover it first')
    }
    if (typeof pairingString !== 'string') throw new SyncError('BAD_PAIRING', 'Pairing string is missing')
    const parsed = parsePairing(pairingString)
    try { createClient({ url: parsed.url, cert: parsed.cert, token: parsed.token }) } catch {
      throw new SyncError('BAD_PAIRING', 'Pairing string is invalid')
    }
    const existing = readConfigIfExists(ctx.home)
    const server = { url: parsed.url, cert: parsed.cert, token: parsed.token }
    const cfg = existing ? { ...existing, server } : { v: 1, app: null, server, exclusive: true }
    validateConfig(cfg)
    assertSafeHomeLocation(ctx)
    writeConfigFile(ctx.home, cfg)
    return { paired: true }
  })
}

function allocatePort(metas) {
  const used = new Set(metas.map((m) => m.port))
  const free = []
  for (let p = PORT_MIN; p <= PORT_MAX; p++) if (!used.has(p) && isValidPort(p)) free.push(p)
  if (free.length === 0) throw new SyncError('NO_PORT_AVAILABLE', 'No free profile port is left')
  return free[randomInt(free.length)]
}

function createProfile(ctx, { id, name, key }) {
  if (typeof id !== 'string' || !ID_RE.test(id)) throw new SyncError('BAD_ARGS', 'Profile ID is invalid')
  validateName(name)
  try { normalizeProfileKey(key) } catch { throw new SyncError('BAD_KEY', 'Profile key is invalid') }
  mkdirPrivate(path.join(ctx.home, 'profiles'))
  assertSafeHome(ctx)
  const metas = scanProfiles(ctx)
  if (metas.some((m) => m.id === id)) throw new SyncError('PROFILE_EXISTS', 'A profile with that ID already exists')
  if (metas.some((m) => m.name === name)) throw new SyncError('PROFILE_EXISTS', 'A profile with that name already exists')
  const port = allocatePort(metas)
  const canonicalKey = normalizeProfileKey(key).toString('base64url')
  const paths = profilePathsFor(ctx, id)
  try {
    fs.mkdirSync(paths.dir, { mode: 0o700 })
  } catch (e) {
    if (e && e.code === 'EEXIST') throw new SyncError('PROFILE_EXISTS', 'A profile with that ID already exists')
    throw new SyncError('PROFILE_WRITE_FAILED', 'The profile folder could not be created')
  }
  try {
    chmodBestEffort(paths.dir, 0o700)
    for (const dir of [paths.data, paths.downloads, paths.state, paths.backups]) mkdirPrivate(dir)
    writeFileAtomicSync(paths.meta, JSON.stringify({ v: 1, id, name, key: canonicalKey, port }, null, 2) + '\n', 0o600)
  } catch (e) {
    try { fs.rmSync(paths.dir, { recursive: true, force: true }) } catch { /* ignore */ }
    if (e instanceof SyncError) throw e
    throw new SyncError('PROFILE_WRITE_FAILED', 'The profile could not be created')
  }
  return { id, name, port }
}

export function addProfile(id, name, deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  return withHomeMutationLock(ctx, () => {
    if (typeof id !== 'string' || !ID_RE.test(id)) throw new SyncError('BAD_ARGS', 'Profile ID is invalid')
    validateName(name)
    return createProfile(ctx, { id, name, key: generateProfileKey().toString('base64url') })
  })
}

/** Join string carries id, name and key; the only value a user copies between computers. */
export function exportJoinString(name, deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  const { meta } = loadProfile(ctx, name)
  const payload = { v: 1, id: meta.id, name: meta.name, key: meta.key }
  return `eimonsync://profile/${Buffer.from(JSON.stringify(payload), 'utf8').toString('base64url')}`
}

export function joinProfile(joinString, deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  if (typeof joinString !== 'string') throw new SyncError('BAD_JOIN', 'Join string is missing')
  const m = /^eimonsync:\/\/profile\/([A-Za-z0-9_-]+)$/.exec(joinString.trim())
  if (!m) throw new SyncError('BAD_JOIN', 'Join string is invalid')
  let obj
  try { obj = JSON.parse(Buffer.from(m[1], 'base64url').toString('utf8')) } catch {
    throw new SyncError('BAD_JOIN', 'Join string is invalid')
  }
  if (!isObject(obj) || obj.v !== 1 || typeof obj.id !== 'string' || !ID_RE.test(obj.id) ||
      typeof obj.name !== 'string' || typeof obj.key !== 'string') {
    throw new SyncError('BAD_JOIN', 'Join string is invalid')
  }
  try { validateName(obj.name) } catch { throw new SyncError('BAD_JOIN', 'Join string is invalid') }
  let key
  try { key = normalizeProfileKey(obj.key).toString('base64url') } catch { throw new SyncError('BAD_JOIN', 'Join string is invalid') }
  return withHomeMutationLock(ctx, () => createProfile(ctx, { id: obj.id, name: obj.name, key }))
}

// ---------------------------------------------------------------- device connect helpers

const CONNECT_JOURNAL_NAME = 'connect.journal.json'
const CONNECT_LOCK_NAME = 'connect.lock'
const CONNECT_STAGE_RE = /^\.connect-stage-[0-9a-f]{8,32}$/
const CONNECT_SESSION_RE = /^ps_[A-Za-z0-9_-]{16,40}$/
const CONNECT_TOKEN_RE = /^[A-Za-z0-9_-]{43}$/
const CONNECT_OLD_TOKEN_RE = /^\S{1,512}$/
const CONNECT_RECOVERY_TIMEOUT_MS = 5000

function connectJournalPath(home) {
  return path.join(home, CONNECT_JOURNAL_NAME)
}

function connectLockPath(home) {
  return path.join(home, CONNECT_LOCK_NAME)
}

function parseConnectJournal(text) {
  let j
  try { j = JSON.parse(text) } catch {
    throw new SyncError('CONNECT_JOURNAL_INVALID', 'A connect transaction record is unreadable')
  }
  const baseOk = isObject(j) && j.v === 1 &&
    (j.phase === 'staged' || j.phase === 'confirming' || j.phase === 'confirmed' || j.phase === 'revoking') &&
    typeof j.stage === 'string' && CONNECT_STAGE_RE.test(j.stage) &&
    Array.isArray(j.newProfiles) && j.newProfiles.length <= 64 &&
    j.newProfiles.every((id) => typeof id === 'string' && ID_RE.test(id)) &&
    new Set(j.newProfiles).size === j.newProfiles.length &&
    (j.oldConfig === null || (typeof j.oldConfig === 'string' && j.oldConfig.length <= 200000)) &&
    typeof j.newConfig === 'string' && j.newConfig.length <= 200000
  const opt = (value, re) => value === undefined || value === null || (typeof value === 'string' && re.test(value))
  const fieldsOk = opt(j.sessionId, CONNECT_SESSION_RE) && opt(j.pollSecret, CONNECT_TOKEN_RE) &&
    opt(j.newProbeProfileId, ID_RE) && opt(j.oldToken, CONNECT_OLD_TOKEN_RE) &&
    opt(j.oldProbeProfileId, ID_RE)
  if (!baseOk || !fieldsOk) {
    throw new SyncError('CONNECT_JOURNAL_INVALID', 'A connect transaction record is invalid')
  }
  if (j.phase === 'confirming') {
    if (typeof j.sessionId !== 'string' || typeof j.pollSecret !== 'string' ||
        typeof j.newProbeProfileId !== 'string') {
      throw new SyncError('CONNECT_JOURNAL_INVALID', 'A connect confirmation record is incomplete')
    }
  }
  return {
    ...j,
    sessionId: typeof j.sessionId === 'string' ? j.sessionId : null,
    pollSecret: typeof j.pollSecret === 'string' ? j.pollSecret : null,
    newProbeProfileId: typeof j.newProbeProfileId === 'string' ? j.newProbeProfileId : null,
    oldToken: typeof j.oldToken === 'string' ? j.oldToken : null,
    oldProbeProfileId: typeof j.oldProbeProfileId === 'string' ? j.oldProbeProfileId : null,
  }
}

function readConnectJournal(home) {
  let text
  try { text = fs.readFileSync(connectJournalPath(home), 'utf8') } catch (e) {
    if (e && e.code === 'ENOENT') return null
    throw new SyncError('CONNECT_JOURNAL_INVALID', 'A connect transaction record could not be read')
  }
  return parseConnectJournal(text)
}

function writeConnectJournal(home, journal) {
  writeFileAtomicSync(connectJournalPath(home), JSON.stringify(journal) + '\n', 0o600)
}

function removeConnectJournal(home) {
  try { fs.rmSync(connectJournalPath(home), { force: true }) } catch {
    throw new SyncError('CONNECT_JOURNAL_FAILED', 'A connect transaction record could not be removed')
  }
  fsyncDirBestEffort(home)
}

function journalOldToken(journal) {
  if (typeof journal.oldToken === 'string' && journal.oldToken.length > 0) return journal.oldToken
  if (typeof journal.oldConfig === 'string') {
    try {
      const cfg = JSON.parse(journal.oldConfig)
      if (isObject(cfg) && isObject(cfg.server) && typeof cfg.server.token === 'string' && cfg.server.token.length > 0) {
        return cfg.server.token
      }
    } catch { /* ignore legacy malformed old config; no old token can be derived */ }
  }
  return null
}

function journalServer(configText) {
  let cfg
  try { cfg = JSON.parse(configText) } catch {
    throw new SyncError('CONNECT_JOURNAL_INVALID', 'A connect transaction server record is invalid')
  }
  if (!isObject(cfg) || !isObject(cfg.server) || typeof cfg.server.url !== 'string' ||
      typeof cfg.server.cert !== 'string' || typeof cfg.server.token !== 'string') {
    throw new SyncError('CONNECT_JOURNAL_INVALID', 'A connect transaction server record is invalid')
  }
  try { createClient({ url: cfg.server.url, cert: cfg.server.cert, token: cfg.server.token }) } catch {
    throw new SyncError('CONNECT_JOURNAL_INVALID', 'A connect transaction server record is invalid')
  }
  return { url: cfg.server.url, cert: cfg.server.cert, token: cfg.server.token }
}

function readConfigObjectQuiet(home) {
  try {
    const cfg = JSON.parse(fs.readFileSync(configFile(home), 'utf8'))
    return isObject(cfg) ? cfg : null
  } catch {
    return null
  }
}

/**
 * Restore the pre-connect server entry without clobbering local-only edits
 * (app path / exclusive) made while the transaction was pending. When there
 * was no config before connect, keep a config containing such an edit and just
 * remove the transaction's server entry instead of deleting the file.
 */
function restoreJournalOldConfig(home, journal) {
  const current = readConfigObjectQuiet(home)
  if (journal.oldConfig !== null) {
    let cfg = null
    try {
      const old = JSON.parse(journal.oldConfig)
      if (isObject(old)) cfg = old
    } catch { cfg = null }
    if (!cfg) {
      writeFileAtomicSync(configFile(home), Buffer.from(journal.oldConfig, 'utf8'), 0o600)
      return
    }
    if (current) {
      if (current.app === null || typeof current.app === 'string') cfg.app = current.app
      if (typeof current.exclusive === 'boolean') cfg.exclusive = current.exclusive
    }
    try {
      validateConfig(cfg)
      writeFileAtomicSync(configFile(home), JSON.stringify(cfg, null, 2) + '\n', 0o600)
    } catch {
      writeFileAtomicSync(configFile(home), Buffer.from(journal.oldConfig, 'utf8'), 0o600)
    }
    return
  }
  let keep = null
  if (current) {
    const app = current.app === null || typeof current.app === 'string' ? current.app : null
    const exclusive = typeof current.exclusive === 'boolean' ? current.exclusive : true
    if (app !== null || exclusive !== true) keep = { v: 1, app, server: null, exclusive }
  }
  if (keep) {
    try {
      validateConfig(keep)
      writeFileAtomicSync(configFile(home), JSON.stringify(keep, null, 2) + '\n', 0o600)
      return
    } catch { /* fall through and remove the transaction-created config */ }
  }
  try { fs.rmSync(configFile(home), { force: true }) } catch { /* ignore */ }
}

/**
 * Restore the pre-connect config after a local commit when retirement was
 * safely refused (for example the replacement was revoked). Only restores a
 * valid old config for the same pinned server certificate, merges local-only
 * app/exclusive edits, and never touches live profile folders.
 */
function restoreCommittedOldConfig(home, journal) {
  let newCfg = null
  try { newCfg = JSON.parse(journal.newConfig) } catch { newCfg = null }
  let oldCfg = null
  if (typeof journal.oldConfig === 'string' && journal.oldConfig.length > 0) {
    try {
      const parsed = JSON.parse(journal.oldConfig)
      if (isObject(parsed) && isObject(parsed.server)) oldCfg = parsed
    } catch { oldCfg = null }
  }
  const oldToken = journalOldToken(journal)
  if (!oldCfg && oldToken && isObject(newCfg) && isObject(newCfg.server) &&
      typeof newCfg.server.url === 'string' && typeof newCfg.server.cert === 'string') {
    // Even if the recorded old config text is damaged, the old token was
    // verified active against this same pinned server; rebuild a valid old
    // config using the current server's URL/certificate.
    oldCfg = {
      v: 1,
      app: newCfg.app === null || typeof newCfg.app === 'string' ? newCfg.app : null,
      server: { url: newCfg.server.url, cert: newCfg.server.cert, token: oldToken },
      exclusive: typeof newCfg.exclusive === 'boolean' ? newCfg.exclusive : true,
    }
  }
  if (!isObject(oldCfg) || !isObject(oldCfg.server)) return false
  if (isObject(newCfg) && isObject(newCfg.server) && typeof newCfg.server.cert === 'string') {
    if (typeof oldCfg.server.cert !== 'string' || !sameCert(oldCfg.server.cert, newCfg.server.cert)) return false
  }
  const current = readConfigObjectQuiet(home)
  if (current) {
    if (current.app === null || typeof current.app === 'string') oldCfg.app = current.app
    if (typeof current.exclusive === 'boolean') oldCfg.exclusive = current.exclusive
  }
  try { validateConfig(oldCfg) } catch { return false }
  writeFileAtomicSync(configFile(home), JSON.stringify(oldCfg, null, 2) + '\n', 0o600)
  return true
}

function cleanupJournalStage(home, journal) {
  const stageRoot = path.join(home, journal.stage)
  const st = lstatOrNull(stageRoot)
  if (!st) return
  if (st.isSymbolicLink()) throw new SyncError('UNSAFE_PATH', 'A launcher folder is a symlink or junction')
  fs.rmSync(stageRoot, { recursive: true, force: true })
}

/**
 * Roll back only what this transaction owns: its hidden stage folder, journal
 * and server config entry. Live `profiles/<id>` folders are never deleted
 * here: before confirmation the transaction has not moved anything into the
 * live profile folder, and a folder with a matching ID may hold unrelated user
 * data created concurrently or after a crash.
 */
function rollbackJournalLocal(ctx, journal) {
  const home = ctx.home
  const profilesRoot = path.join(home, 'profiles')
  restoreJournalOldConfig(home, journal)
  cleanupJournalStage(home, journal)
  removeConnectJournal(home)
  fsyncDirBestEffort(profilesRoot)
  fsyncDirBestEffort(home)
}

/**
 * Complete a confirmed transaction locally: move staged profiles into place,
 * replace config.json atomically, then either move to phase 'revoking' when
 * an old registration must still be revoked, or remove the journal.
 * Never rolls back after confirmation: the new device is active on the server.
 */
function completeJournalLocal(ctx, journal) {
  const home = ctx.home
  const profilesRoot = path.join(home, 'profiles')
  const stageRoot = path.join(home, journal.stage)
  for (const id of journal.newProfiles) {
    const staged = path.join(stageRoot, id)
    const finalDir = path.join(profilesRoot, id)
    const sSt = lstatOrNull(staged)
    const fSt = lstatOrNull(finalDir)
    if ((sSt && sSt.isSymbolicLink()) || (fSt && fSt.isSymbolicLink())) {
      throw new SyncError('UNSAFE_PATH', 'A launcher folder is a symlink or junction')
    }
    if (sSt) {
      if (!sSt.isDirectory() || fSt) {
        throw new SyncError('CONNECT_JOURNAL_INVALID', 'An interrupted profile move is ambiguous')
      }
      mkdirPrivate(profilesRoot)
      fs.renameSync(staged, finalDir)
      chmodBestEffort(finalDir, 0o700)
    } else if (!fSt) {
      throw new SyncError('CONNECT_JOURNAL_INVALID', 'An interrupted profile move is incomplete')
    }
    if (fSt && !fSt.isDirectory()) {
      throw new SyncError('CONNECT_JOURNAL_INVALID', 'An interrupted profile move is not a folder')
    }
  }
  let cfg
  try { cfg = JSON.parse(journal.newConfig) } catch {
    throw new SyncError('CONNECT_JOURNAL_INVALID', 'A connect transaction config record is unreadable')
  }
  if (!isObject(cfg)) throw new SyncError('CONNECT_JOURNAL_INVALID', 'A connect transaction config record is invalid')
  let newToken = null
  if (isObject(cfg.server) && typeof cfg.server.token === 'string') newToken = cfg.server.token
  // Keep local-only app/exclusive edits made while a recovery was pending.
  try {
    const current = JSON.parse(fs.readFileSync(configFile(home), 'utf8'))
    if (isObject(current)) {
      if (current.app === null || typeof current.app === 'string') cfg.app = current.app
      if (typeof current.exclusive === 'boolean') cfg.exclusive = current.exclusive
    }
  } catch { /* no current config to merge */ }
  const newConfigOut = JSON.stringify(cfg, null, 2) + '\n'
  writeFileAtomicSync(configFile(home), Buffer.from(newConfigOut, 'utf8'), 0o600)
  fsyncDirBestEffort(profilesRoot)
  cleanupJournalStage(home, journal)
  const oldToken = journalOldToken(journal)
  if (oldToken && oldToken !== newToken) {
    const probeId = journal.oldProbeProfileId ?? journal.newProbeProfileId ?? journal.newProfiles[0] ??
      scanProfiles(ctx)[0]?.id ?? null
    // Confirmation is complete: the poll secret and session id are no longer needed.
    const updated = {
      ...journal, phase: 'revoking', oldToken, oldProbeProfileId: probeId, sessionId: null, pollSecret: null,
    }
    writeConnectJournal(home, updated)
    fsyncDirBestEffort(home)
    return { journal: updated }
  }
  removeConnectJournal(home)
  fsyncDirBestEffort(home)
  return { journal: null }
}

// ---------------------------------------------------------------- connect journal network helpers

function pinnedRequest(server, {
  method = 'GET', path: reqPath, token = null, pollSecret = null, body = null,
  timeoutMs = CONNECT_RECOVERY_TIMEOUT_MS,
}) {
  return new Promise((resolve, reject) => {
    let base
    try { base = new URL(server.url) } catch { reject(new SyncError('CONNECT_JOURNAL_INVALID', 'Invalid server URL')); return }
    if (base.protocol !== 'https:') { reject(new SyncError('CONNECT_JOURNAL_INVALID', 'Invalid server URL')); return }
    const pinnedRaw = certRaw(server.cert)
    if (!pinnedRaw) { reject(new SyncError('CONNECT_JOURNAL_INVALID', 'Invalid pinned certificate')); return }
    const headers = { accept: 'application/json' }
    if (token) headers.authorization = `Bearer ${token}`
    if (pollSecret) headers['x-poll-secret'] = pollSecret
    let payload = null
    if (body !== null && body !== undefined) {
      headers['content-type'] = 'application/json'
      payload = Buffer.from(JSON.stringify(body), 'utf8')
      headers['content-length'] = String(payload.length)
    }
    const req = https.request({
      hostname: base.hostname,
      port: base.port ? Number(base.port) : 443,
      path: reqPath,
      method,
      headers,
      ca: [server.cert],
      rejectUnauthorized: true,
      minVersion: 'TLSv1.2',
      timeout: timeoutMs,
      agent: new https.Agent({ keepAlive: false, maxCachedSessions: 0 }),
      checkServerIdentity(_host, peer) {
        const raw = peer && peer.raw ? Buffer.from(peer.raw) : null
        if (!raw || raw.length !== pinnedRaw.length || !timingSafeEqual(raw, pinnedRaw)) {
          const err = new Error('CERT_MISMATCH')
          err.code = 'CERT_MISMATCH'
          return err
        }
        return undefined
      },
    }, (res) => {
      const chunks = []
      let total = 0
      res.on('data', (chunk) => {
        total += chunk.length
        if (total > 65536) {
          req.destroy()
          reject(new SyncError('SERVER_ERROR', 'Server response is too large'))
          return
        }
        chunks.push(chunk)
      })
      res.on('end', () => {
        const text = Buffer.concat(chunks, total).toString('utf8')
        let json = null
        try { json = JSON.parse(text) } catch { json = null }
        resolve({ status: res.statusCode, json })
      })
      res.on('error', () => reject(new SyncError('OFFLINE', 'Server is unreachable')))
      res.on('aborted', () => reject(new SyncError('OFFLINE', 'Server closed the connection')))
    })
    req.on('timeout', () => req.destroy(Object.assign(new Error('request timed out'), { code: 'ETIMEDOUT' })))
    req.on('error', (e) => {
      const code = String(e && e.code || '')
      if (code === 'CERT_MISMATCH' || /CERT|SELF_SIGNED|UNABLE_TO_VERIFY|ALTNAME/i.test(code) ||
          /certificate/i.test(String(e && e.message || ''))) {
        reject(new SyncError('CERT_MISMATCH', 'Server certificate does not match the pinned certificate'))
      } else {
        reject(new SyncError('OFFLINE', 'Server is unreachable'))
      }
    })
    if (payload !== null) req.end(payload)
    else req.end()
  })
}

async function probeNewToken(server, token, profileId, timeoutMs) {
  try {
    const res = await pinnedRequest(server, {
      method: 'GET', path: `/v1/profiles/${encodeURIComponent(profileId)}`, token, timeoutMs,
    })
    if (res.status === 401) return 'inactive'
    if (res.status === 200 || res.status === 404 || res.status === 400) return 'active'
    return 'ambiguous'
  } catch {
    return 'ambiguous'
  }
}

async function probeOldToken(server, token, profileId, timeoutMs) {
  try {
    const res = await pinnedRequest(server, {
      method: 'GET', path: `/v1/profiles/${encodeURIComponent(profileId)}`, token, timeoutMs,
    })
    if (res.status === 401) return 'revoked'
    if (res.status === 200 || res.status === 404 || res.status === 400) return 'active'
    return 'ambiguous'
  } catch {
    return 'ambiguous'
  }
}

async function confirmOnServer(server, sessionId, pollSecret, timeoutMs) {
  try {
    const res = await pinnedRequest(server, {
      method: 'POST', path: '/pair/confirm', pollSecret, body: { sessionId }, timeoutMs,
    })
    if (res.status === 200) return 'confirmed'
    if (res.status === 400 || res.status === 409) return 'inactive'
    return 'ambiguous'
  } catch {
    return 'ambiguous'
  }
}

async function retireOldOnServer(server, oldToken, replacementToken, timeoutMs) {
  for (let attempt = 0; attempt < 3; attempt++) {
    let res
    try {
      res = await pinnedRequest(server, {
        method: 'POST', path: '/v1/device/retire', token: oldToken,
        body: { replacementToken }, timeoutMs,
      })
    } catch {
      continue
    }
    if (res.status === 200) return { outcome: 'retired' }
    if (res.status >= 400 && res.status < 500) {
      const error = res.json && typeof res.json.error === 'string' ? res.json.error : `http_${res.status}`
      return { outcome: 'refused', error, status: res.status }
    }
  }
  return { outcome: 'unverified', error: 'retire-unverified' }
}

async function recoverRevokingRefusal(ctx, journal, oldToken, server, refusal, timeoutMs) {
  const oldProbeId = journal.oldProbeProfileId ?? journal.newProbeProfileId ?? journal.newProfiles[0] ??
    scanProfiles(ctx)[0]?.id ?? null
  const oldState = oldProbeId ? await probeOldToken(server, oldToken, oldProbeId, timeoutMs) : 'ambiguous'
  if (oldState === 'active') {
    const restored = restoreCommittedOldConfig(ctx.home, journal)
    removeConnectJournal(ctx.home)
    fsyncDirBestEffort(ctx.home)
    return restored
      ? { status: 'rolled-back', reason: refusal }
      : { status: 'rolled-back', reason: 'old-config-invalid', refuseReason: refusal }
  }
  if (oldState === 'ambiguous') return { status: 'pending', phase: 'revoking', reason: 'old-unverified' }
  // The old token is definitively inactive too. There is no valid active old
  // config to restore; clear the journal so re-pairing is possible while all
  // live profile data and local edits stay in place.
  removeConnectJournal(ctx.home)
  fsyncDirBestEffort(ctx.home)
  return { status: 'rolled-back', reason: refusal, oldInactive: true }
}

async function recoverConnectJournalLocked(ctx, {
  timeoutMs = CONNECT_RECOVERY_TIMEOUT_MS, retirementRefused = null,
} = {}) {
  let journal = readConnectJournal(ctx.home)
  if (!journal) return { status: 'none' }
  if (journal.phase === 'staged') {
    rollbackJournalLocal(ctx, journal)
    return { status: 'rolled-back' }
  }
  if (journal.phase === 'confirmed') {
    const result = completeJournalLocal(ctx, journal)
    if (!result.journal) return { status: 'committed' }
    journal = result.journal
  }
  if (journal.phase === 'revoking') {
    const oldToken = journalOldToken(journal)
    if (!oldToken) {
      removeConnectJournal(ctx.home)
      return { status: 'committed' }
    }
    const server = journalServer(journal.newConfig)
    // The dedicated retirement request proves both tokens and performs the
    // active/successor/grants/retire checks in one server SQLite transaction.
    // Never fall back to the unguarded single-token self-revoke endpoint.
    let retirement
    if (retirementRefused) {
      const error = typeof retirementRefused === 'string'
        ? retirementRefused : (retirementRefused.error ?? 'retire_refused')
      retirement = { outcome: 'refused', error }
    } else {
      retirement = await retireOldOnServer(server, oldToken, server.token, timeoutMs)
    }
    if (retirement.outcome === 'retired') {
      removeConnectJournal(ctx.home)
      fsyncDirBestEffort(ctx.home)
      return { status: 'committed' }
    }
    if (retirement.outcome === 'refused') {
      return recoverRevokingRefusal(ctx, journal, oldToken, server, retirement.error, timeoutMs)
    }
    return { status: 'pending', phase: 'revoking', reason: retirement.error || 'retire-unverified' }
  }
  if (journal.phase === 'confirming') {
    const server = journalServer(journal.newConfig)
    const newProbeId = journal.newProbeProfileId
    const probeNew = () => probeNewToken(server, server.token, newProbeId, timeoutMs)
    const markConfirmed = () => {
      writeConnectJournal(ctx.home, { ...journal, phase: 'confirmed', sessionId: null, pollSecret: null })
      return recoverConnectJournalLocked(ctx, { timeoutMs })
    }
    const first = await probeNew()
    if (first === 'active') return markConfirmed()
    if (first === 'ambiguous') return { status: 'pending', phase: 'confirming', reason: 'offline' }
    const confirmation = await confirmOnServer(server, journal.sessionId, journal.pollSecret, timeoutMs)
    if (confirmation === 'confirmed') return markConfirmed()
    // Probe again immediately after a failed/inactive retry: the token may
    // have become active after the first probe (a processed confirmation whose
    // reply was lost, or server state settling across a restart).
    const recheck = await probeNew()
    if (recheck === 'active') return markConfirmed()
    if (recheck === 'ambiguous') return { status: 'pending', phase: 'confirming', reason: 'confirm-unverified' }
    // The new token is definitively inactive; probe once more immediately
    // before any rollback so a late activation is never rolled back.
    const probeBeforeRollback = () => probeNew()
    const oldToken = journalOldToken(journal)
    if (oldToken) {
      const oldProbe = journal.oldProbeProfileId ?? journal.newProbeProfileId ?? journal.newProfiles[0] ??
        scanProfiles(ctx)[0]?.id ?? null
      const oldState = oldProbe ? await probeOldToken(server, oldToken, oldProbe, timeoutMs) : 'ambiguous'
      if (oldState === 'active') {
        const before = await probeBeforeRollback()
        if (before === 'active') return markConfirmed()
        if (before === 'ambiguous') return { status: 'pending', phase: 'confirming', reason: 'new-unverified' }
        rollbackJournalLocal(ctx, journal)
        return { status: 'rolled-back' }
      }
      if (oldState === 'revoked') {
        const before = await probeBeforeRollback()
        if (before === 'active') return markConfirmed()
        if (before === 'ambiguous') return { status: 'pending', phase: 'confirming', reason: 'new-unverified' }
        // Both registrations are definitively inactive. Drop only the staged
        // transaction and keep existing live profiles intact so re-pairing is
        // possible without deleting local data.
        rollbackJournalLocal(ctx, journal)
        return { status: 'rolled-back', reason: 'both-inactive' }
      }
      return { status: 'pending', phase: 'confirming', reason: 'old-unverified' }
    }
    const before = await probeBeforeRollback()
    if (before === 'active') return markConfirmed()
    if (before === 'ambiguous') return { status: 'pending', phase: 'confirming', reason: 'new-unverified' }
    rollbackJournalLocal(ctx, journal)
    return { status: 'rolled-back' }
  }
  throw new SyncError('CONNECT_JOURNAL_INVALID', 'A connect transaction record has an unknown phase')
}

// ---------------------------------------------------------------- connect lock

function releaseConnectLockHandle(lockPath, token) {
  if (!lockPath || !token) return
  try {
    const cur = parseLock(fs.readFileSync(lockPath, 'utf8'))
    if (cur && cur.token === token) fs.unlinkSync(lockPath)
  } catch { /* missing or not ours: leave it */ }
  fsyncDirBestEffort(path.dirname(lockPath))
}

async function evaluateConnectLock(ctx, lockPath) {
  let text
  let stat
  try {
    text = fs.readFileSync(lockPath, 'utf8')
    stat = fs.statSync(lockPath)
  } catch (e) {
    if (e && e.code === 'ENOENT') return { state: 'missing' }
    return { state: 'unreadable' }
  }
  const old = Number(ctx.now()) - stat.mtimeMs > LOCK_STALE_MS
  if (text.trim().length === 0) return old ? { state: 'stale' } : { state: 'unreadable' }
  const lock = parseLock(text)
  if (!lock) return old ? { state: 'stale' } : { state: 'unreadable' }
  const held = await lockHeldBy(ctx, lock)
  return { state: held ? 'held' : 'stale', lock }
}

async function acquireConnectLockCtx(ctx) {
  mkdirPrivate(ctx.home)
  const lockPath = connectLockPath(ctx.home)
  const guardPath = `${lockPath}.takeover`
  const ownStart = await ownStartTime(ctx)
  for (let attempt = 0; attempt < 100; attempt++) {
    const token = randHex(8)
    const content = JSON.stringify({ v: 1, pid: ctx.pid, startTime: ownStart, token, at: ctx.now() }) + '\n'
    const created = createExclusiveFile(ctx.home, lockPath, 'connect-lock-', content)
    if (created === 'created') {
      return trackConnectLock(lockPath, {
        path: lockPath,
        token,
        release() { releaseConnectLockHandle(lockPath, token) },
      })
    }
    const cur = await evaluateConnectLock(ctx, lockPath)
    if (cur.state === 'missing') continue
    if (cur.state === 'held') throw new SyncError('ALREADY_CONNECTING', 'Another connect is already running')
    if (cur.state === 'unreadable') {
      throw new SyncError('CONNECT_LOCK_UNREADABLE', 'The connect lock is unreadable; remove it only if no connect is running')
    }
    let guard = null
    try {
      guard = await acquireGuard(ctx, guardPath)
      if (!guardIsOurs(guard)) continue
      const again = await evaluateConnectLock(ctx, lockPath)
      if (again.state === 'missing') continue
      if (again.state === 'held') throw new SyncError('ALREADY_CONNECTING', 'Another connect is already running')
      if (again.state === 'unreadable') {
        throw new SyncError('CONNECT_LOCK_UNREADABLE', 'The connect lock is unreadable; remove it only if no connect is running')
      }
      if (!guardIsOurs(guard)) continue
      try {
        fs.unlinkSync(lockPath)
      } catch (e) {
        if (e && e.code === 'ENOENT') continue
        throw new SyncError('LOCK_FAILED', 'The stale connect lock could not be removed')
      }
      fsyncDirBestEffort(ctx.home)
    } finally {
      releaseGuard(guard)
    }
  }
  throw new SyncError('ALREADY_CONNECTING', 'Another connect is already running')
}

function tryAcquireConnectLockSync(ctx) {
  let own
  try { own = ctx.processStartTime(ctx.pid) } catch { return null }
  if (own && typeof own.then === 'function') return null
  if (own === null || own === undefined) return null
  const ownStart = String(own)
  if (!fs.existsSync(ctx.home)) return null
  const lockPath = connectLockPath(ctx.home)
  const guardPath = `${lockPath}.takeover`
  for (let attempt = 0; attempt < 50; attempt++) {
    const token = randHex(8)
    const content = JSON.stringify({ v: 1, pid: ctx.pid, startTime: ownStart, token, at: ctx.now() }) + '\n'
    const created = createExclusiveFile(ctx.home, lockPath, 'connect-lock-', content)
    if (created === 'created') {
      return trackConnectLock(lockPath, {
        path: lockPath,
        token,
        release() { releaseConnectLockHandle(lockPath, token) },
      })
    }
    let stat
    let text
    try {
      stat = fs.statSync(lockPath)
      text = fs.readFileSync(lockPath, 'utf8')
    } catch (e) {
      if (e && e.code === 'ENOENT') continue
      return null
    }
    const lock = parseLock(text)
    const old = Number(ctx.now()) - stat.mtimeMs > LOCK_STALE_MS
    let live = false
    if (lock) {
      let remote
      try { remote = ctx.processStartTime(lock.pid) } catch { return null }
      if (remote && typeof remote.then === 'function') return null
      if (remote !== null && remote !== undefined && String(remote) === lock.startTime) live = true
    } else if (!old) {
      return null
    }
    if (live) return null
    const gTok = randHex(8)
    const gContent = JSON.stringify({ v: 1, token: gTok, pid: ctx.pid, at: ctx.now() }) + '\n'
    const g = createExclusiveFile(ctx.home, guardPath, 'connect-guard-', gContent)
    if (g !== 'created') {
      try {
        const gst = fs.statSync(guardPath)
        if (Number(ctx.now()) - gst.mtimeMs > LOCK_STALE_MS) {
          const claimed = `${guardPath}.stale-${randHex(6)}`
          fs.renameSync(guardPath, claimed)
          try { fs.unlinkSync(claimed) } catch { /* ignore */ }
        }
      } catch { /* ignore */ }
      continue
    }
    try {
      let againText
      let againStat
      try {
        againText = fs.readFileSync(lockPath, 'utf8')
        againStat = fs.statSync(lockPath)
      } catch (e) {
        if (e && e.code === 'ENOENT') continue
        return null
      }
      if (againText === text) {
        const again = parseLock(againText)
        const againOld = Number(ctx.now()) - againStat.mtimeMs > LOCK_STALE_MS
        let alive = false
        if (again) {
          let r
          try { r = ctx.processStartTime(again.pid) } catch { r = undefined }
          if (r && typeof r.then === 'function') alive = true
          else if (r !== null && r !== undefined && String(r) === again.startTime) alive = true
        }
        if (!alive && (again || againOld)) {
          try { fs.unlinkSync(lockPath) } catch { /* ignore */ }
          fsyncDirBestEffort(ctx.home)
        }
      }
    } finally {
      try {
        const gNow = parseGuard(fs.readFileSync(guardPath, 'utf8'))
        if (gNow && gNow.token === gTok) fs.unlinkSync(guardPath)
      } catch { /* ignore */ }
    }
  }
  return null
}

// Locks held by this process, keyed by resolved lock path. Sync mutations can
// re-enter while connect holds the home lock; other processes are excluded.
const heldHomeLocks = new Map()

function lockKey(lockPath) {
  const resolved = path.resolve(lockPath)
  return hostIsWin() ? resolved.toLowerCase() : resolved
}

function trackConnectLock(lockPath, lock) {
  const key = lockKey(lockPath)
  heldHomeLocks.set(key, lock.token)
  const baseRelease = lock.release
  let released = false
  lock.release = () => {
    if (released) return
    released = true
    if (heldHomeLocks.get(key) === lock.token) heldHomeLocks.delete(key)
    baseRelease()
  }
  return lock
}

function sleepSync(ms) {
  try {
    Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms)
  } catch {
    const end = Date.now() + ms
    while (Date.now() < end) { /* short fallback wait */ }
  }
}

function acquireHomeLockSyncOrThrow(ctx) {
  if (!fs.existsSync(ctx.home)) mkdirPrivate(ctx.home)
  const deadline = Date.now() + 150
  for (;;) {
    const lock = tryAcquireConnectLockSync(ctx)
    if (lock) return lock
    if (Date.now() >= deadline) {
      throw new SyncError('ALREADY_CONNECTING', 'Another launcher operation is already running; try again')
    }
    sleepSync(10)
  }
}

/** Run a transaction-owned write under the home lock without touching its journal. */
function withTrackedHomeLock(ctx, fn) {
  const key = lockKey(connectLockPath(ctx.home))
  if (heldHomeLocks.has(key)) return fn()
  assertSafeHomeLocation(ctx)
  const lock = acquireHomeLockSyncOrThrow(ctx)
  try {
    return fn()
  } finally {
    lock.release()
  }
}

function reconcileConnectJournalWhileHeld(ctx) {
  const journal = readConnectJournal(ctx.home)
  if (!journal) return false
  if (journal.phase === 'staged') {
    rollbackJournalLocal(ctx, journal)
  } else if (journal.phase === 'confirmed') {
    completeJournalLocal(ctx, journal)
  }
  return true
}

/** Serialize a home-level mutation with connect/journal recovery and other mutations. */
function withHomeMutationLock(ctx, fn, extraAppPath = null) {
  const key = lockKey(connectLockPath(ctx.home))
  if (heldHomeLocks.has(key)) return fn()
  assertSafeHomeLocation(ctx, extraAppPath)
  const lock = acquireHomeLockSyncOrThrow(ctx)
  try {
    assertSafeHomeLocation(ctx, extraAppPath)
    reconcileConnectJournalWhileHeld(ctx)
    return fn()
  } finally {
    lock.release()
  }
}

/** Acquire the home-wide connect lock (exported for connect and tests). */
export async function acquireConnectLock(deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  mkdirPrivate(ctx.home)
  return acquireConnectLockCtx(ctx)
}

/** Recover the connect journal while the caller already holds the connect lock. */
export async function recoverConnectJournalHeld(deps = {}, options = {}) {
  const ctx = makeCtx(deps)
  return recoverConnectJournalLocked(ctx, options)
}

async function recoverConnectJournalBestEffort(ctx, options = {}) {
  const initial = readConnectJournal(ctx.home)
  if (!initial) return { status: 'none' }
  let lock = null
  try {
    lock = await acquireConnectLockCtx(ctx)
  } catch (e) {
    if (e instanceof SyncError && (e.code === 'ALREADY_CONNECTING' || e.code === 'CONNECT_LOCK_UNREADABLE')) {
      return { status: 'busy' }
    }
    throw e
  }
  try {
    const journal = readConnectJournal(ctx.home)
    if (!journal) return { status: 'none' }
    try {
      return await recoverConnectJournalLocked(ctx, options)
    } catch (e) {
      if (e instanceof SyncError && (e.code === 'CONNECT_JOURNAL_INVALID' || e.code === 'UNSAFE_PATH')) throw e
      return { status: 'pending', reason: e && e.code ? e.code : 'error' }
    }
  } finally {
    lock.release()
  }
}

/**
 * Local-only reconciliation run from assertSafeHome under the home connect
 * lock when no live connect holds it. Confirming/revoking phases need network
 * and are left for async recovery; normal offline profile use can continue.
 */
function reconcileConnectJournal(ctx) {
  let initial
  try { initial = readConnectJournal(ctx.home) } catch (e) {
    if (e instanceof SyncError) throw e
    throw new SyncError('CONNECT_JOURNAL_INVALID', 'A connect transaction record could not be read')
  }
  if (!initial) return false
  const lock = tryAcquireConnectLockSync(ctx)
  if (!lock) return false // a live connect owns the transaction; do not touch it
  try {
    reconcileConnectJournalWhileHeld(ctx)
    return true
  } finally {
    lock.release()
  }
}

/** Existing launcher config (including the current server entry) for the device connect flow. */
export function getConnectState(deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  const config = readConfigIfExists(ctx.home)
  return { config }
}

function certRaw(pem) {
  try { return Buffer.from(new X509Certificate(pem).raw) } catch { return null }
}

function sameCert(a, b) {
  const ra = certRaw(a)
  const rb = certRaw(b)
  return Boolean(ra && rb && ra.length === rb.length && ra.equals(rb))
}

/**
 * Validate and stage a connect plan (server config + profiles from the device
 * bundle). Nothing visible changes until commit(). The durable journal records
 * the confirmation intent (session/poll secret and probe profile) before any
 * confirm request is sent. Existing profiles with the same ID and key are kept;
 * a different key for the same ID, a different server certificate and a bundle
 * missing an existing local profile are refused.
 */
export function stageDeviceSetup(plan, deps = {}, confirmation = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  return withHomeMutationLock(ctx, () => {
    if (readConnectJournal(ctx.home)) {
      throw new SyncError('CONNECT_PENDING', 'A device setup is still pending; finish or recover it first')
    }
    return stageDeviceSetupLocked(ctx, plan, confirmation)
  })
}

function stageDeviceSetupLocked(ctx, plan, confirmation) {
  if (!isObject(plan) || !isObject(plan.server) || typeof plan.server.url !== 'string' ||
      typeof plan.server.cert !== 'string' || typeof plan.server.token !== 'string' ||
      !Array.isArray(plan.profiles) || plan.profiles.length === 0 || plan.profiles.length > 64) {
    throw new SyncError('BAD_BUNDLE', 'The pairing bundle is invalid')
  }
  try { createClient({ url: plan.server.url, cert: plan.server.cert, token: plan.server.token }) } catch {
    throw new SyncError('BAD_BUNDLE', 'The pairing bundle server details are invalid')
  }
  if (!certRaw(plan.server.cert)) throw new SyncError('BAD_BUNDLE', 'The pairing bundle certificate is invalid')
  const wanted = []
  const seenIds = new Set()
  const seenNames = new Set()
  for (const p of plan.profiles) {
    if (!isObject(p) || typeof p.id !== 'string' || !ID_RE.test(p.id) ||
        typeof p.name !== 'string' || typeof p.key !== 'string') {
      throw new SyncError('BAD_BUNDLE', 'A profile in the pairing bundle is invalid')
    }
    let name
    try { name = validateName(p.name, 'BAD_BUNDLE') } catch { throw new SyncError('BAD_BUNDLE', 'A profile name in the pairing bundle is invalid') }
    let key
    try { key = normalizeProfileKey(p.key).toString('base64url') } catch {
      throw new SyncError('BAD_BUNDLE', 'A profile key in the pairing bundle is invalid')
    }
    if (seenIds.has(p.id) || seenNames.has(name)) throw new SyncError('BAD_BUNDLE', 'The pairing bundle has duplicate profiles')
    seenIds.add(p.id)
    seenNames.add(name)
    wanted.push({ id: p.id, name, key })
  }
  const info = isObject(confirmation) ? confirmation : {}
  let sessionId = null
  let pollSecret = null
  if (info.sessionId !== undefined && info.sessionId !== null) {
    if (typeof info.sessionId !== 'string' || !CONNECT_SESSION_RE.test(info.sessionId)) {
      throw new SyncError('BAD_ARGS', 'Invalid pairing session')
    }
    sessionId = info.sessionId
  }
  if (info.pollSecret !== undefined && info.pollSecret !== null) {
    if (typeof info.pollSecret !== 'string' || !CONNECT_TOKEN_RE.test(info.pollSecret)) {
      throw new SyncError('BAD_ARGS', 'Invalid pairing poll secret')
    }
    pollSecret = info.pollSecret
  }
  let newProbeProfileId = wanted[0].id
  if (info.newProbeProfileId !== undefined && info.newProbeProfileId !== null) {
    if (typeof info.newProbeProfileId !== 'string' || !ID_RE.test(info.newProbeProfileId) ||
        !seenIds.has(info.newProbeProfileId)) {
      throw new SyncError('BAD_ARGS', 'Invalid new device probe profile')
    }
    newProbeProfileId = info.newProbeProfileId
  }
  const inheritedProfileIds = new Set()
  if (info.inheritedProfileIds !== undefined && info.inheritedProfileIds !== null) {
    if (!Array.isArray(info.inheritedProfileIds) || info.inheritedProfileIds.length > 64 ||
        info.inheritedProfileIds.some((id) => typeof id !== 'string' || !ID_RE.test(id))) {
      throw new SyncError('BAD_ARGS', 'Invalid inherited profiles')
    }
    for (const id of info.inheritedProfileIds) inheritedProfileIds.add(id)
  }
  const existingConfig = readConfigIfExists(ctx.home)
  if (existingConfig && existingConfig.server && !sameCert(existingConfig.server.cert, plan.server.cert)) {
    throw new SyncError('SERVER_MISMATCH', 'This computer is already paired with a different server')
  }
  const metas = scanProfiles(ctx)
  const byId = new Map(metas.map((m) => [m.id, m]))
  const byName = new Map(metas.map((m) => [m.name, m]))
  const kept = []
  const toAdd = []
  for (const p of wanted) {
    const cur = byId.get(p.id)
    if (cur) {
      if (cur.key !== p.key) {
        throw new SyncError('PROFILE_KEY_MISMATCH', 'A profile with this ID already exists on this computer with a different key')
      }
      kept.push({ id: cur.id, name: cur.name })
      continue
    }
    if (byName.has(p.name)) throw new SyncError('PROFILE_EXISTS', 'A profile with that name already exists on this computer')
    toAdd.push(p)
  }
  // Refuse before replacing the token if an existing local profile grant is
  // missing from the approved bundle: the device must keep every local profile.
  for (const m of metas) {
    if (!seenIds.has(m.id) && !inheritedProfileIds.has(m.id)) {
      throw new SyncError('PROFILE_GRANT_MISSING', 'The approved device bundle is missing an existing profile on this computer')
    }
  }
  const synthetic = [...metas]
  for (const p of toAdd) {
    const port = allocatePort(synthetic)
    p.port = port
    synthetic.push({ id: p.id, name: p.name, port })
  }
  const nextConfig = existingConfig
    ? { ...existingConfig, server: { url: plan.server.url, cert: plan.server.cert, token: plan.server.token } }
    : { v: 1, app: null, server: { url: plan.server.url, cert: plan.server.cert, token: plan.server.token }, exclusive: true }
  validateConfig(nextConfig)
  let oldConfigRaw = null
  if (existingConfig) {
    try { oldConfigRaw = fs.readFileSync(configFile(ctx.home)) } catch {
      throw new SyncError('CONFIG_INVALID', 'Launcher config could not be read')
    }
  }
  const oldToken = existingConfig && existingConfig.server ? existingConfig.server.token : null
  const oldProbeProfileId = oldToken ? (metas[0]?.id ?? wanted[0].id) : null
  mkdirPrivate(ctx.home)
  assertSafeHome(ctx)
  const profilesRoot = path.join(ctx.home, 'profiles')
  mkdirPrivate(profilesRoot)
  const stageName = `.connect-stage-${randHex(8)}`
  const stageRoot = path.join(ctx.home, stageName)
  const newConfigText = JSON.stringify(nextConfig, null, 2) + '\n'
  let journal = {
    v: 1, phase: 'staged', stage: stageName,
    newProfiles: toAdd.map((p) => p.id),
    oldConfig: oldConfigRaw !== null ? oldConfigRaw.toString('utf8') : null,
    newConfig: newConfigText,
    sessionId, pollSecret, newProbeProfileId,
    oldToken: oldToken !== null && CONNECT_OLD_TOKEN_RE.test(oldToken) ? oldToken : null,
    oldProbeProfileId,
  }
  writeConnectJournal(ctx.home, journal)
  let committed = false
  let rolledBack = false
  try {
    mkdirPrivate(stageRoot)
    for (const p of toAdd) {
      const stageDir = path.join(stageRoot, p.id)
      mkdirPrivate(stageDir)
      mkdirPrivate(path.join(stageDir, 'data'))
      mkdirPrivate(path.join(stageDir, 'downloads'))
      mkdirPrivate(path.join(stageDir, 'state'))
      mkdirPrivate(path.join(stageDir, 'backups'))
      const meta = { v: 1, id: p.id, name: p.name, key: p.key, port: p.port }
      writeFileAtomicSync(path.join(stageDir, 'meta.json'), JSON.stringify(meta, null, 2) + '\n', 0o600)
    }
  } catch (e) {
    try { fs.rmSync(stageRoot, { recursive: true, force: true }) } catch { /* ignore */ }
    try { removeConnectJournal(ctx.home) } catch { /* ignore */ }
    if (e instanceof SyncError) throw e
    throw new SyncError('PROFILE_WRITE_FAILED', 'The device setup could not be prepared')
  }
  const beginConfirm = () => withTrackedHomeLock(ctx, () => {
    if (rolledBack) throw new SyncError('PROFILE_WRITE_FAILED', 'The device setup was cancelled')
    if (committed) throw new SyncError('BAD_STATE', 'The device setup is already committed')
    if (!journal.sessionId || !journal.pollSecret || !journal.newProbeProfileId) {
      throw new SyncError('BAD_STATE', 'The pairing confirmation details are missing')
    }
    journal = { ...journal, phase: 'confirming' }
    writeConnectJournal(ctx.home, journal)
  })
  const markConfirmed = () => withTrackedHomeLock(ctx, () => {
    if (rolledBack) throw new SyncError('PROFILE_WRITE_FAILED', 'The device setup was cancelled')
    if (committed) return
    journal = { ...journal, phase: 'confirmed', sessionId: null, pollSecret: null }
    writeConnectJournal(ctx.home, journal)
  })
  const rollback = () => withTrackedHomeLock(ctx, () => {
    if (rolledBack) return
    if (committed) throw new SyncError('BAD_STATE', 'The device setup is already committed')
    rollbackJournalLocal(ctx, journal)
    rolledBack = true
  })
  const commit = () => withTrackedHomeLock(ctx, () => {
    if (rolledBack) throw new SyncError('PROFILE_WRITE_FAILED', 'The device setup was cancelled')
    if (committed) {
      return { oldToken: journal ? journalOldToken(journal) : null, oldProbeProfileId: journal ? journal.oldProbeProfileId : null }
    }
    try {
      if (journal.phase !== 'confirmed') markConfirmed()
      const result = completeJournalLocal(ctx, journal)
      journal = result.journal
      committed = true
      return {
        oldToken: journal ? journalOldToken(journal) : null,
        oldProbeProfileId: journal ? journal.oldProbeProfileId : null,
      }
    } catch (e) {
      // The server may already have confirmed the new device: keep the durable
      // journal and staged data for recovery instead of rolling back.
      if (e instanceof SyncError && (e.code === 'UNSAFE_PATH' || e.code === 'CONNECT_JOURNAL_INVALID')) throw e
      throw new SyncError('PROFILE_WRITE_FAILED', 'The device setup could not be saved')
    }
  })
  const finishRevoke = () => withTrackedHomeLock(ctx, () => {
    removeConnectJournal(ctx.home)
    journal = null
  })
  return {
    beginConfirm,
    markConfirmed,
    commit,
    rollback,
    finishRevoke,
    summary: {
      server: { url: nextConfig.server.url },
      addedProfiles: toAdd.map((p) => ({ id: p.id, name: p.name })),
      keptProfiles: kept,
    },
  }
}

// ---------------------------------------------------------------- lock

function parseLock(text) {
  let o
  try { o = JSON.parse(text) } catch { return null }
  if (!isObject(o) || o.v !== 1 || !Number.isInteger(o.pid) || o.pid <= 0 ||
      typeof o.startTime !== 'string' || typeof o.token !== 'string') return null
  return o
}

function parseGuard(text) {
  let o
  try { o = JSON.parse(text) } catch { return null }
  if (!isObject(o) || o.v !== 1 || typeof o.token !== 'string') return null
  return o
}

async function lockHeldBy(ctx, lock) {
  let st
  try { st = await ctx.processStartTime(lock.pid) } catch { return true } // cannot verify: fail closed
  if (st === null || st === undefined) return false
  return String(st) === lock.startTime
}

async function ownStartTime(ctx) {
  let st
  try { st = await ctx.processStartTime(ctx.pid) } catch {
    throw new SyncError('LOCK_FAILED', 'The launcher process could not be identified')
  }
  if (st === null || st === undefined) throw new SyncError('LOCK_FAILED', 'The launcher process could not be identified')
  return String(st)
}

function writeTempFile(dir, prefix, content) {
  const tmp = path.join(dir, `${prefix}${randHex(8)}.tmp`)
  const fd = fs.openSync(tmp, 'wx', 0o600)
  try { fs.writeFileSync(fd, content); fs.fsyncSync(fd) } finally { fs.closeSync(fd) }
  chmodBestEffort(tmp, 0o600)
  return tmp
}

/**
 * Create dest atomically with its complete content: write and fsync a unique
 * temp file, hard-link it to dest (EEXIST means it already exists), then remove
 * the temp. Falls back to 'wx' only where hard links are unsupported.
 */
function createExclusiveFile(dir, dest, prefix, content) {
  let tmp = null
  try {
    tmp = writeTempFile(dir, prefix, content)
    try {
      fs.linkSync(tmp, dest)
      chmodBestEffort(dest, 0o600)
      fsyncDirBestEffort(dir)
      return 'created'
    } catch (e) {
      if (e && e.code === 'EEXIST') return 'exists'
      const unsupported = e && ['EPERM', 'ENOSYS', 'EOPNOTSUPP', 'ENOTSUP', 'EXDEV', 'EINVAL'].includes(e.code)
      if (!unsupported) throw new SyncError('LOCK_FAILED', 'The profile lock could not be created')
      let fd = null
      try {
        fd = fs.openSync(dest, 'wx', 0o600)
        try { fs.writeFileSync(fd, content); fs.fsyncSync(fd) } finally { fs.closeSync(fd) }
        fd = null
        chmodBestEffort(dest, 0o600)
        fsyncDirBestEffort(dir)
        return 'created'
      } catch (e2) {
        if (fd !== null) { try { fs.closeSync(fd) } catch { /* ignore */ } try { fs.unlinkSync(dest) } catch { /* ignore */ } }
        if (e2 && e2.code === 'EEXIST') return 'exists'
        throw new SyncError('LOCK_FAILED', 'The profile lock could not be created')
      }
    }
  } catch (e) {
    if (e instanceof SyncError) throw e
    throw new SyncError('LOCK_FAILED', 'The profile lock could not be created')
  } finally {
    if (tmp !== null) { try { fs.unlinkSync(tmp) } catch { /* ignore */ } }
  }
}

/** Current lock file state: missing, held (live), unreadable (fresh) or stale. */
async function evaluateLock(ctx, lockPath) {
  let text
  let stat
  try {
    text = fs.readFileSync(lockPath, 'utf8')
    stat = fs.statSync(lockPath)
  } catch (e) {
    if (e && e.code === 'ENOENT') return { state: 'missing' }
    return { state: 'unreadable' }
  }
  const old = Number(ctx.now()) - stat.mtimeMs > LOCK_STALE_MS
  if (text.trim().length === 0) return old ? { state: 'stale' } : { state: 'held' }
  const lock = parseLock(text)
  if (!lock) return old ? { state: 'stale' } : { state: 'unreadable' }
  const held = await lockHeldBy(ctx, lock)
  return { state: held ? 'held' : 'stale', lock }
}

function guardIsOurs(guard) {
  if (!guard) return false
  try {
    const o = parseGuard(fs.readFileSync(guard.path, 'utf8'))
    return Boolean(o && o.token === guard.token)
  } catch { return false }
}

function releaseGuard(guard) {
  if (!guard) return
  try {
    const o = parseGuard(fs.readFileSync(guard.path, 'utf8'))
    if (o && o.token === guard.token) fs.unlinkSync(guard.path)
  } catch { /* missing or not ours */ }
}

/**
 * Takeover guard. A fresh guard makes other launchers wait; a guard older than
 * 60 s is stale and is claimed by an atomic rename before being discarded.
 * Ownership is re-verified before any destructive step, so two launchers racing
 * for a stale guard cannot both act on a newer launcher's lock.
 */
async function acquireGuard(ctx, guardPath) {
  const dir = path.dirname(guardPath)
  for (let attempt = 0; attempt < 200; attempt++) {
    const token = randHex(8)
    const content = JSON.stringify({ v: 1, token, pid: ctx.pid, at: ctx.now() }) + '\n'
    const res = createExclusiveFile(dir, guardPath, 'guard-', content)
    if (res === 'created') {
      const guard = { path: guardPath, token }
      if (guardIsOurs(guard)) return guard
      throw new SyncError('LOCK_FAILED', 'The profile lock could not be taken over')
    }
    let stat
    let text
    try {
      stat = fs.statSync(guardPath)
      text = fs.readFileSync(guardPath, 'utf8')
    } catch (e) {
      if (e && e.code === 'ENOENT') continue
      throw new SyncError('LOCK_FAILED', 'The profile lock could not be taken over')
    }
    const old = Number(ctx.now()) - stat.mtimeMs > LOCK_STALE_MS
    if (!old) { await ctx.sleep(25); continue }
    const claimed = `${guardPath}.stale-${randHex(6)}`
    try {
      fs.renameSync(guardPath, claimed)
    } catch (e) {
      if (e && e.code === 'ENOENT') continue
      throw new SyncError('LOCK_FAILED', 'The profile lock could not be taken over')
    }
    let movedText = null
    try { movedText = fs.readFileSync(claimed, 'utf8') } catch { /* ignore */ }
    if (movedText === text) {
      try { fs.unlinkSync(claimed) } catch { /* ignore */ }
      continue
    }
    // A fresh guard replaced the stale one between inspection and rename: put it back.
    try { fs.linkSync(claimed, guardPath) } catch { /* EEXIST or links unsupported */ }
    try { fs.unlinkSync(claimed) } catch { /* ignore */ }
    await ctx.sleep(25)
  }
  throw new SyncError('ALREADY_OPEN', 'This profile is already open')
}

/** While holding the lock, remove old lock/guard temps and old .tmp-* backup folders. */
function cleanupStaleLockArtifacts(ctx, profile) {
  const now = Number(ctx.now())
  const oldEnough = (full) => {
    try {
      const st = fs.lstatSync(full)
      if (st.isSymbolicLink()) return false
      return now - st.mtimeMs > LOCK_STALE_MS
    } catch { return false }
  }
  let names
  try { names = fs.readdirSync(profile.paths.dir) } catch { names = [] }
  for (const name of names) {
    const isTemp = /^(lock|guard)-[0-9a-f]+\.tmp$/.test(name) || /^lock\.takeover\.stale-[0-9a-f]+$/.test(name)
    if (!isTemp) continue
    const full = path.join(profile.paths.dir, name)
    if (!oldEnough(full)) continue
    try { fs.rmSync(full, { recursive: true, force: true }) } catch { /* ignore */ }
  }
  let backups
  try { backups = fs.readdirSync(profile.paths.backups) } catch { backups = [] }
  for (const name of backups) {
    if (!name.startsWith('.tmp-')) continue
    const full = path.join(profile.paths.backups, name)
    if (!oldEnough(full)) continue
    try { fs.rmSync(full, { recursive: true, force: true }) } catch { /* ignore */ }
  }
}

async function acquireLock(ctx, profile) {
  const dir = profile.paths.dir
  const lockPath = profile.paths.lock
  const guardPath = `${lockPath}.takeover`
  const ownStart = await ownStartTime(ctx)
  for (let attempt = 0; attempt < 100; attempt++) {
    const token = randHex(8)
    const content = JSON.stringify({ v: 1, pid: ctx.pid, startTime: ownStart, token, at: ctx.now() }) + '\n'
    const created = createExclusiveFile(dir, lockPath, 'lock-', content)
    if (created === 'created') {
      const lock = { path: lockPath, token, pid: ctx.pid, startTime: ownStart }
      cleanupStaleLockArtifacts(ctx, profile)
      return lock
    }
    const cur = await evaluateLock(ctx, lockPath)
    if (cur.state === 'missing') continue
    if (cur.state === 'held') throw new SyncError('ALREADY_OPEN', 'This profile is already open')
    if (cur.state === 'unreadable') {
      throw new SyncError('LOCK_UNREADABLE', 'The profile lock is unreadable; remove it only if no launcher is running')
    }
    // Stale lock (process gone, reused pid, or an old empty/unparsable file): take over under a guard.
    let guard = null
    try {
      guard = await acquireGuard(ctx, guardPath)
      if (!guardIsOurs(guard)) continue
      const again = await evaluateLock(ctx, lockPath)
      if (again.state === 'missing') continue
      if (again.state === 'held') throw new SyncError('ALREADY_OPEN', 'This profile is already open')
      if (again.state === 'unreadable') {
        throw new SyncError('LOCK_UNREADABLE', 'The profile lock is unreadable; remove it only if no launcher is running')
      }
      if (!guardIsOurs(guard)) continue
      try {
        fs.unlinkSync(lockPath)
      } catch (e) {
        if (e && e.code === 'ENOENT') continue
        throw new SyncError('LOCK_FAILED', 'The stale profile lock could not be removed')
      }
      fsyncDirBestEffort(dir)
    } finally {
      releaseGuard(guard)
    }
  }
  throw new SyncError('ALREADY_OPEN', 'This profile is already open')
}

function releaseLock(lock) {
  if (!lock) return
  try {
    const cur = parseLock(fs.readFileSync(lock.path, 'utf8'))
    if (cur && cur.token === lock.token) fs.unlinkSync(lock.path)
  } catch { /* missing or not ours: leave it */ }
}

/** Acquire/release one profile's lock (exported for tests and tooling). */
export async function acquireProfileLock(name, deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  const profile = loadProfile(ctx, name)
  return acquireLock(ctx, profile)
}

export function releaseProfileLock(lock) {
  releaseLock(lock)
}

// ---------------------------------------------------------------- running checks

async function checkRunning(ctx, profile, config, phase) {
  const busy = Boolean(await ctx.portInUse(profile.meta.port))
  if (busy) {
    throw new SyncError('PORT_IN_USE', `The port for this profile (${profile.meta.port}) is already in use. Close CloudStream and try again.`)
  }
  if (config && config.exclusive) {
    let procs
    try { procs = await ctx.listProcesses() } catch (e) {
      if (e instanceof SyncError) throw e
      throw new SyncError('PROCESS_LIST_FAILED', 'Running programs could not be checked')
    }
    if (!Array.isArray(procs)) throw new SyncError('PROCESS_LIST_FAILED', 'Running programs could not be checked')
    if (procs.some((p) => p && Number(p.pid) !== ctx.pid && isCloudStreamProcess(p))) {
      throw new SyncError('APP_RUNNING', 'CloudStream is already running. Close it and try again.')
    }
  }
}

function ensureProfileDirs(ctx, profile) {
  for (const dir of [profile.paths.dir, profile.paths.data, profile.paths.downloads, profile.paths.state, profile.paths.backups]) {
    mkdirPrivate(dir)
  }
}

// ---------------------------------------------------------------- tree hashing and copies

function treeLine(lstat, readdir, readFile, full, rel, lines) {
  const st = lstat(full)
  if (!st) return
  if (st.isSymbolicLink()) throw new SyncError('UNSAFE_PATH', 'A launcher folder is a link or junction')
  if (st.isDirectory()) {
    lines.push(`D ${rel}`)
    const names = readdir(full).sort()
    for (const name of names) treeLine(lstat, readdir, readFile, path.join(full, name), `${rel}/${name}`, lines)
  } else if (st.isFile()) {
    const data = readFile(full)
    lines.push(`F ${rel} ${data.length} ${createHash('sha256').update(data).digest('hex')}`)
  } else {
    lines.push(`O ${rel}`)
  }
}

/**
 * Hash tree of a folder (paths, contents, empty folders; links are refused).
 * With relPaths, only those relative entries below root are included, which lets
 * a backup folder be compared with the five source folders inside a data folder.
 */
export function hashTree(root, relPaths = null) {
  const rootAbs = path.resolve(root)
  const lines = []
  const visit = (full, rel) => treeLine(lstatOrNull, fs.readdirSync, fs.readFileSync, full, rel, lines)
  if (relPaths) {
    for (const rel of [...relPaths].sort()) visit(path.join(rootAbs, ...rel.split('/')), rel)
  } else {
    const st = lstatOrNull(rootAbs)
    if (!st) return createHash('sha256').update('').digest('hex')
    if (st.isSymbolicLink()) throw new SyncError('UNSAFE_PATH', 'A launcher folder is a link or junction')
    if (!st.isDirectory()) throw new SyncError('UNSAFE_PATH', 'A launcher path is not a folder')
    for (const name of fs.readdirSync(rootAbs).sort()) visit(path.join(rootAbs, name), name)
  }
  return createHash('sha256').update(lines.join('\n')).digest('hex')
}

function copyTreeFsync(src, dest) {
  const st = lstatOrNull(src)
  if (!st) return
  if (st.isSymbolicLink()) throw new SyncError('UNSAFE_PATH', 'A launcher folder is a link or junction')
  if (st.isDirectory()) {
    mkdirPrivate(dest)
    for (const name of fs.readdirSync(src).sort()) copyTreeFsync(path.join(src, name), path.join(dest, name))
    fsyncDirBestEffort(dest)
  } else if (st.isFile()) {
    mkdirPrivate(path.dirname(dest))
    const data = fs.readFileSync(src)
    const fd = fs.openSync(dest, 'wx', 0o600)
    try { fs.writeFileSync(fd, data); fs.fsyncSync(fd) } finally { fs.closeSync(fd) }
    chmodBestEffort(dest, 0o600)
  } else {
    throw new SyncError('UNSAFE_PATH', 'A launcher folder holds an unsupported entry')
  }
}

// ---------------------------------------------------------------- backups

function listBackupNames(ctx, profile) {
  let names
  try { names = fs.readdirSync(profile.paths.backups) } catch (e) {
    if (e && e.code === 'ENOENT') return []
    throw new SyncError('BACKUP_UNREADABLE', 'The backups folder could not be read')
  }
  const out = []
  for (const name of names.sort()) {
    if (name.startsWith('.')) continue
    const st = lstatOrNull(path.join(profile.paths.backups, name))
    if (!st || st.isSymbolicLink() || !st.isDirectory()) {
      throw new SyncError('BACKUP_UNREADABLE', 'A backup folder is unreadable or invalid')
    }
    out.push(name)
  }
  return out
}

function uniqueStamp(ctx, backupsDir) {
  let ms = Number(ctx.now())
  if (!Number.isFinite(ms)) throw new SyncError('BACKUP_FAILED', 'The backup time could not be read')
  let base
  try { base = new Date(ms).toISOString().replace(/[:.]/g, '-') } catch {
    throw new SyncError('BACKUP_FAILED', 'The backup time could not be read')
  }
  for (let n = 0; n < 1000; n++) {
    const name = n === 0 ? base : `${base}-${String(n).padStart(2, '0')}`
    if (!lstatOrNull(path.join(backupsDir, name))) return name
  }
  throw new SyncError('BACKUP_FAILED', 'A backup name could not be chosen')
}

async function createBackupLocked(ctx, profile) {
  const dataDir = profile.paths.data
  const backupsDir = profile.paths.backups
  mkdirPrivate(backupsDir)
  let sourceHash
  try { sourceHash = hashTree(dataDir, BACKUP_ITEMS) } catch (e) {
    if (e instanceof SyncError && e.code === 'UNSAFE_PATH') throw e
    throw new SyncError('BACKUP_FAILED', 'The profile could not be read for a backup')
  }
  const existing = listBackupNames(ctx, profile)
  if (existing.length > 0) {
    const newest = existing[existing.length - 1]
    let newestHash
    try { newestHash = hashTree(path.join(backupsDir, newest), BACKUP_ITEMS) } catch (e) {
      if (e instanceof SyncError && e.code === 'UNSAFE_PATH') throw e
      throw new SyncError('BACKUP_UNREADABLE', 'The newest backup could not be read')
    }
    if (newestHash === sourceHash) return { skipped: true, timestamp: newest, path: path.join(backupsDir, newest) }
  }
  const stamp = uniqueStamp(ctx, backupsDir)
  const tmp = path.join(backupsDir, `.tmp-${stamp}-${randHex(4)}`)
  mkdirPrivate(tmp)
  try {
    for (const rel of BACKUP_ITEMS) {
      copyTreeFsync(path.join(dataDir, ...rel.split('/')), path.join(tmp, ...rel.split('/')))
    }
    fsyncDirBestEffort(tmp)
    fs.renameSync(tmp, path.join(backupsDir, stamp))
    fsyncDirBestEffort(backupsDir)
  } catch (e) {
    try { fs.rmSync(tmp, { recursive: true, force: true }) } catch { /* ignore */ }
    if (e instanceof SyncError && e.code === 'UNSAFE_PATH') throw e
    throw new SyncError('BACKUP_FAILED', 'A backup could not be created')
  }
  const names = listBackupNames(ctx, profile)
  while (names.length > KEEP_BACKUPS) {
    const oldest = names.shift()
    try { fs.rmSync(path.join(backupsDir, oldest), { recursive: true, force: true }) } catch {
      throw new SyncError('BACKUP_FAILED', 'An old backup could not be removed')
    }
  }
  return { skipped: false, timestamp: stamp, path: path.join(backupsDir, stamp) }
}

// ---------------------------------------------------------------- restore journal

function writeJournal(profile, journal) {
  writeFileAtomicSync(profile.paths.journal, JSON.stringify(journal, null, 2) + '\n', 0o600)
}

function validateJournal(j) {
  const ok = isObject(j) && j.v === 1 && typeof j.timestamp === 'string' &&
    typeof j.staging === 'string' && /^\.restore-new-[a-z0-9]+$/.test(j.staging) &&
    typeof j.old === 'string' && /^\.restore-old-[a-z0-9]+$/.test(j.old) &&
    (j.phase === 'swapping' || j.phase === 'done') && Array.isArray(j.rels) &&
    j.rels.length === BACKUP_ITEMS.length &&
    j.rels.every((e, i) => isObject(e) && e.rel === BACKUP_ITEMS[i] && typeof e.hasNew === 'boolean')
  if (!ok) throw new SyncError('RESTORE_JOURNAL_INVALID', 'An interrupted restore record is invalid; backups are still available')
  return j
}

function readJournal(profile) {
  let text
  try { text = fs.readFileSync(profile.paths.journal, 'utf8') } catch (e) {
    if (e && e.code === 'ENOENT') return null
    throw new SyncError('RESTORE_JOURNAL_INVALID', 'An interrupted restore record could not be read')
  }
  let j
  try { j = JSON.parse(text) } catch { throw new SyncError('RESTORE_JOURNAL_INVALID', 'An interrupted restore record is invalid') }
  return validateJournal(j)
}

async function restoreStep(ctx, info) {
  if (ctx.onRestoreStep) await ctx.onRestoreStep(info)
}

async function moveToOld(ctx, profile, journal, state, rel, target, oldPath) {
  await restoreStep(ctx, { kind: 'rename', index: state.index++, rel, from: target, to: oldPath })
  let dest = oldPath
  for (let n = 1; lstatOrNull(dest); n++) dest = `${oldPath}.${n}`
  mkdirPrivate(path.dirname(dest))
  fs.renameSync(target, dest)
}

async function moveFromStage(ctx, profile, journal, state, rel, staged, target) {
  await restoreStep(ctx, { kind: 'rename', index: state.index++, rel, from: staged, to: target })
  if (lstatOrNull(target)) throw new SyncError('RESTORE_FAILED', 'A restored folder conflicts with an existing folder')
  mkdirPrivate(path.dirname(target))
  fs.renameSync(staged, target)
}

async function finishRestoreLocked(ctx, profile, journal) {
  const dir = profile.paths.dir
  const dataDir = profile.paths.data
  const stagingDir = path.join(dir, journal.staging)
  const oldDir = path.join(dir, journal.old)
  if (journal.phase !== 'done') {
    const state = { index: 0 }
    for (const entry of journal.rels) {
      const parts = entry.rel.split('/')
      const staged = path.join(stagingDir, ...parts)
      const target = path.join(dataDir, ...parts)
      const old = path.join(oldDir, ...parts)
      if (entry.hasNew) {
        const st = lstatOrNull(staged)
        if (st) {
          if (st.isSymbolicLink()) throw new SyncError('UNSAFE_PATH', 'A backup folder is a link or junction')
          if (lstatOrNull(target)) await moveToOld(ctx, profile, journal, state, entry.rel, target, old)
          await moveFromStage(ctx, profile, journal, state, entry.rel, staged, target)
        } else if (!lstatOrNull(target)) {
          throw new SyncError('RESTORE_FAILED', 'A restored folder is missing; the backup is still available')
        }
      } else if (lstatOrNull(target)) {
        await moveToOld(ctx, profile, journal, state, entry.rel, target, old)
      }
    }
    await restoreStep(ctx, { kind: 'commit', timestamp: journal.timestamp })
    journal.phase = 'done'
    writeJournal(profile, journal)
  }
  try { fs.rmSync(oldDir, { recursive: true, force: true }) } catch { /* leftover is cleaned on next recovery */ }
  try { fs.rmSync(stagingDir, { recursive: true, force: true }) } catch { /* leftover is cleaned on next recovery */ }
  try { fs.unlinkSync(profile.paths.journal) } catch (e) {
    if (!e || e.code !== 'ENOENT') throw new SyncError('RESTORE_FAILED', 'The restore record could not be removed')
  }
  fsyncDirBestEffort(dataDir)
  fsyncDirBestEffort(dir)
}

function cleanupStaleRestoreDirs(profile) {
  let names
  try { names = fs.readdirSync(profile.paths.dir) } catch { return }
  for (const name of names) {
    const stale = /^\.restore-(new|old)-[a-z0-9]+$/.test(name) ||
      (/^restore\.json\.[a-z0-9]+\.tmp$/.test(name))
    if (!stale) continue
    const full = path.join(profile.paths.dir, name)
    const st = lstatOrNull(full)
    if (!st) continue
    if (st.isSymbolicLink()) throw new SyncError('UNSAFE_PATH', 'A launcher folder is a link or junction')
    try { fs.rmSync(full, { recursive: true, force: true }) } catch { /* ignore */ }
  }
}

async function recoverRestoreLocked(ctx, profile) {
  const journal = readJournal(profile)
  if (!journal) {
    cleanupStaleRestoreDirs(profile)
    return { recovered: false }
  }
  const wasSwapping = journal.phase === 'swapping'
  await finishRestoreLocked(ctx, profile, journal)
  return { recovered: true, completed: wasSwapping, timestamp: journal.timestamp }
}

// ---------------------------------------------------------------- sync wiring (rule 12)

function normalizeSyncError(e) {
  if (e instanceof SyncError) return e
  return new SyncError('SYNC_FAILED', 'Sync failed unexpectedly')
}

function stateFile(profile) { return path.join(profile.paths.state, `${profile.meta.id}.state`) }

function stateExists(profile) {
  try { return fs.statSync(stateFile(profile)).isFile() } catch { return false }
}

/** Sync wired exactly as in test/integration.test.mjs, plus a running check before apply. */
const MAIN_PREF_STORE = 'rebuild_preference'
const SETUP_DONE_KEY = 'HAS_DONE_SETUP'

function setupPendingFile(profile) {
  return path.join(profile.paths.state, 'setup-done.pending')
}

function hasSetupPending(profile) {
  try { return fs.statSync(setupPendingFile(profile)).isFile() } catch { return false }
}

function ensureSetupPending(profile) {
  if (hasSetupPending(profile)) return
  writeFileAtomicSync(setupPendingFile(profile), JSON.stringify({ v: 1 }) + '\n', 0o600)
}

function clearSetupPending(profile) {
  try {
    fs.rmSync(setupPendingFile(profile), { force: true })
    fsyncDirBestEffort(profile.paths.state)
  } catch { /* the key is set; a stale marker is harmless and ignored */ }
}

function snapshotHasContent(dataDir, platform) {
  try {
    const snap = exportSnapshot(dataDir, platform)
    return Object.keys(snap.items).length > 0 || Object.keys(snap.files).length > 0
  } catch {
    return false
  }
}

function snapshotObjectHasContent(snap) {
  return isObject(snap) &&
    ((isObject(snap.items) && Object.keys(snap.items).length > 0) ||
     (isObject(snap.files) && Object.keys(snap.files).length > 0))
}

/** Set HAS_DONE_SETUP only when the key is absent; returns 'present'|'written'. */
function markSetupDoneIfAbsent(dataDir) {
  const map = readStore(dataDir, MAIN_PREF_STORE)
  if (map.has(SETUP_DONE_KEY)) return 'present'
  map.set(SETUP_DONE_KEY, { t: 'string', v: 'true' })
  writeStore(dataDir, MAIN_PREF_STORE, map)
  return 'written'
}

/**
 * Retry a durable pending setup mark after any successful sync (including an
 * unchanged sync) until the write succeeds or the key is already present.
 */
function settleSetupDone(ctx, profile, dataDir) {
  if (!hasSetupPending(profile)) return
  if (!snapshotHasContent(dataDir, ctx.platform)) return
  try {
    markSetupDoneIfAbsent(dataDir)
    clearSetupPending(profile)
  } catch {
    // Keep the marker: the next successful sync retries the write.
  }
}

async function runSync(ctx, profile, config) {
  if (!config.server) throw new SyncError('NOT_PAIRED', 'This computer is not paired yet; run pair first')
  const client = createClient({ url: config.server.url, cert: config.server.cert, token: config.server.token })
  const dataDir = profile.paths.data
  let lastExported = null
  let appliedRemote = false
  const result = await syncProfile({
    client,
    profileId: profile.meta.id,
    profileKey: profile.meta.key,
    stateDir: profile.paths.state,
    exportLocal: () => {
      const snap = exportSnapshot(dataDir, ctx.platform)
      lastExported = snap
      return snap
    },
    readBlob: (h) => readFileBlob(dataDir, h),
    applyLocal: async (snapshot, getBlob) => {
      await checkRunning(ctx, profile, config, 'apply')
      const applied = await applySnapshot(dataDir, snapshot, getBlob, ctx.platform)
      appliedRemote = true
      return applied
    },
    validate: checkSnapshot,
    hooks: {
      // Persist the durable marker intent before applyLocal and before the
      // applied-base checkpoint, closing the crash gap where local content was
      // already applied but neither checkpoint nor marker was durable yet.
      beforeApplyLocal: async ({ snapshot } = {}) => {
        if (!snapshotObjectHasContent(snapshot)) return
        try { ensureSetupPending(profile) } catch { /* beforeSaveBase tries again */ }
      },
      // Before the sync state advances, persist a durable marker that this
      // profile received synced content, so a failed HAS_DONE_SETUP write or a
      // crash is retried on the next successful sync.
      beforeSaveBase: async () => {
        if (!appliedRemote) return
        try {
          if (snapshotHasContent(dataDir, ctx.platform)) ensureSetupPending(profile)
        } catch { /* post-sync settlement tries again */ }
      },
    },
  })
  const gotSyncedContent = appliedRemote || result.status === 'pulled' || result.status === 'merged'
  if (gotSyncedContent && snapshotHasContent(dataDir, ctx.platform)) {
    try {
      ensureSetupPending(profile)
    } catch {
      // If the durable marker cannot be written, still attempt the key write now.
      try { markSetupDoneIfAbsent(dataDir) } catch { /* nothing more can be done */ }
    }
  }
  settleSetupDone(ctx, profile, dataDir)
  let counts
  try {
    const snap = exportSnapshot(dataDir, ctx.platform)
    counts = { items: Object.keys(snap.items).length, files: Object.keys(snap.files).length }
  } catch {
    counts = lastExported
      ? { items: Object.keys(lastExported.items).length, files: Object.keys(lastExported.files).length }
      : { items: 0, files: 0 }
  }
  return { ...result, counts }
}

function summaryLine(result) {
  return `Sync: ${result.status}, ${plural(result.counts.items, 'item', 'items')}, ` +
    `${plural(result.counts.files, 'file', 'files')}, ${plural(result.conflicts.length, 'conflict', 'conflicts')}.`
}

async function runSyncWithSummary(ctx, profile, config) {
  const result = await runSync(ctx, profile, config)
  ctx.notify(summaryLine(result), { dialog: false, kind: 'summary' })
  return { status: result.status, rev: result.rev, conflicts: result.conflicts.length, counts: result.counts }
}

// ---------------------------------------------------------------- wait for the session

/**
 * Wait until the child has exited and the port has not answered for freeMs.
 * Only asks whether the app answers (portAnswers connects and destroys); it
 * never binds the port, so the app can bind it on start and after an in-app
 * restart. A child that exits non-zero within failMs while the port never
 * answered is APP_FAILED. onTick, when given, is called synchronously each
 * poll (for scheduling live uploads) and never awaited, so it cannot delay
 * detecting that the app closed.
 */
export async function waitForSession({
  child, port, portAnswers, now, sleep, pollMs = POLL_MS, freeMs = FREE_WAIT_MS, failMs = FAIL_WAIT_MS,
  onTick = null,
}) {
  const startedAt = now()
  let exitInfo = null
  Promise.resolve(child && child.exited).then(
    (x) => { exitInfo = { code: x && typeof x === 'object' ? x.code : 0, at: now() } },
    () => { exitInfo = { code: -1, at: now() } },
  )
  await Promise.resolve()
  let portEverAnswered = false
  let freeSince = null
  for (;;) {
    const answering = Boolean(await portAnswers(port))
    const t = now()
    if (answering) {
      portEverAnswered = true
      freeSince = null
    }
    if (typeof onTick === 'function') {
      onTick({ t, answering, portEverAnswered, exited: Boolean(exitInfo) })
    }
    if (exitInfo) {
      const code = exitInfo.code
      if (!portEverAnswered && !answering && (code === null || code === undefined || code !== 0) &&
          exitInfo.at - startedAt <= failMs) {
        return { outcome: 'APP_FAILED', code, pid: child.pid }
      }
      if (!answering) {
        if (freeSince === null) freeSince = t
        if (t - freeSince >= freeMs) return { outcome: 'closed', pid: child.pid }
      } else {
        freeSince = null
      }
    }
    await sleep(pollMs)
  }
}

// ---------------------------------------------------------------- open and sync commands

async function preLaunchSync(ctx, profile, config, hadState) {
  try {
    const result = await runSyncWithSummary(ctx, profile, config)
    return { ok: true, status: result.status, counts: result.counts, conflicts: result.conflicts }
  } catch (e) {
    const err = normalizeSyncError(e)
    if (err.code === 'PORT_IN_USE' || err.code === 'APP_RUNNING') throw err
    if (err.code === 'OFFLINE') {
      if (!hadState) {
        ctx.notify('Could not reach the sync server. Opening the local profile without syncing; it may be empty.',
          { level: 'warn', kind: 'sync' })
        return { ok: false, code: 'OFFLINE', neverSynced: true }
      }
      return { ok: false, code: 'OFFLINE', neverSynced: false }
    }
    if (Object.hasOwn(REFUSAL_TEXT, err.code)) {
      ctx.notify(`${REFUSAL_TEXT[err.code]} Nothing was opened.`, { level: 'error', kind: 'refusal' })
      err.openNotified = true
      throw err
    }
    ctx.notify(`Sync is paused (${err.code}). Opening the local copy.`, { level: 'warn', kind: 'sync' })
    return { ok: false, code: err.code, paused: true }
  }
}

function historyItemsOf(snapshot) {
  const items = {}
  for (const key of Object.keys(snapshot.items).sort()) {
    if (isHistoryItemKey(key)) items[key] = snapshot.items[key]
  }
  return { format: snapshot.format, items, files: {} }
}

/**
 * Live upload scheduler for one open session. Runs beside the wait loop only
 * after the profile's port answered and while it answers; pushes history-only
 * snapshots with the live client (10 s timeout, abortable), never two rounds at
 * once, never delays close detection, backs off silently on failures, and is
 * stopped (abort + await) before the final sync.
 */
function createLiveUploader(ctx, profile, config) {
  const liveMs = Number(ctx.liveMs)
  if (!(liveMs > 0)) return null
  const pushImpl = ctx.livePush ?? ((args) => pushLive(args))
  const MAX_BACKOFF_MS = 600_000
  let stopped = false
  let paused = false
  let answeredAt = null
  let nextAt = null
  let failures = 0
  let active = null
  let lastHistoryJson = null

  const scheduleNext = (delay) => { nextAt = Number(ctx.now()) + delay }
  const delayAfterFailure = () =>
    Math.min(liveMs * (2 ** Math.min(Math.max(failures - 1, 0), 10)), MAX_BACKOFF_MS)
  const abortActive = () => {
    if (active) { try { active.controller.abort() } catch { /* ignore */ } }
  }

  const runRound = () => {
    let base = null
    try {
      base = loadBaseSnapshot({ stateDir: profile.paths.state, profileId: profile.meta.id, profileKey: profile.meta.key })
    } catch { base = null }
    if (!base) { failures = 0; scheduleNext(liveMs); return }
    let history = null
    try { history = exportHistorySnapshot(profile.paths.data, ctx.platform) } catch { history = null }
    if (!history) { failures = 0; scheduleNext(liveMs); return }
    const baseHistory = historyItemsOf(base)
    if (Object.keys(history.items).length === 0 && Object.keys(baseHistory.items).length > 0) {
      failures = 0
      scheduleNext(liveMs)
      return
    }
    const historyJson = canonicalJson(history)
    const reference = lastHistoryJson === null ? canonicalJson(baseHistory) : lastHistoryJson
    if (historyJson === reference) { failures = 0; scheduleNext(liveMs); return }
    let liveLocal
    try { liveLocal = composeLiveLocal(base, history) } catch { failures = 0; scheduleNext(liveMs); return }
    const controller = new AbortController()
    let client
    try {
      client = createClient({
        url: config.server.url, cert: config.server.cert, token: config.server.token,
        timeoutMs: ctx.liveTimeoutMs, signal: controller.signal,
      })
    } catch { failures = 0; scheduleNext(liveMs); return }
    const entry = { controller, promise: null }
    active = entry
    let p
    try {
      p = Promise.resolve(pushImpl({
        client, profileId: profile.meta.id, profileKey: profile.meta.key, stateDir: profile.paths.state,
        liveLocal, validate: checkSnapshot, signal: controller.signal,
      }))
    } catch (e) { p = Promise.reject(e) }
    entry.promise = p.then(
      () => {
        if (active === entry) active = null
        if (stopped) return
        lastHistoryJson = historyJson
        failures = 0
        scheduleNext(liveMs)
      },
      (err) => {
        if (active === entry) active = null
        if (stopped) return
        if (err && err.code === 'ABORTED') return
        failures += 1
        scheduleNext(delayAfterFailure())
      },
    )
  }

  return {
    tick({ t, answering, portEverAnswered }) {
      if (stopped || !portEverAnswered) return
      if (!answering) {
        // App closed, closing or in a restart gap: abort any round and pause scheduling.
        paused = true
        abortActive()
        return
      }
      if (answeredAt === null) {
        answeredAt = t
        paused = false
        nextAt = t + liveMs
        return
      }
      if (paused) {
        paused = false
        failures = 0
        scheduleNext(liveMs)
        return
      }
      if (!active && t >= nextAt) runRound()
    },
    async stop() {
      stopped = true
      abortActive()
      const current = active
      if (current) { try { await current.promise } catch { /* ignore */ } }
    },
  }
}

/** Spawn options for the app: no shell, detached, visible window. */
function appSpawnOptions(childEnv, profile) {
  return {
    env: childEnv, cwd: profile.paths.data, shell: false, stdio: 'ignore', detached: true, windowsHide: false,
  }
}

async function spawnApp(ctx, app, args, childEnv, profile) {
  let child
  try {
    child = await ctx.spawn(app, args, appSpawnOptions(childEnv, profile))
  } catch (e) {
    if (e instanceof SyncError) throw e
    throw new SyncError('APP_FAILED', 'The app could not be started')
  }
  if (!child || typeof child !== 'object') throw new SyncError('APP_FAILED', 'The app could not be started')
  return child
}

async function inspectOpenTarget(ctx, selector, tv) {
  assertSafeHome(ctx)
  await recoverConnectJournalBestEffort(ctx)
  const config = loadConfigCtx(ctx)
  if (!config.server) throw new SyncError('NOT_PAIRED', 'This computer is not paired yet; run pair first')
  const profile = resolveOpenProfile(ctx, selector)
  const app = validateApp(config.app, ctx)
  const childEnv = buildChildEnv({
    baseEnv: ctx.env,
    dataDir: profile.paths.data,
    downloadsDir: profile.paths.downloads,
    port: profile.meta.port,
    tv: Boolean(tv),
    platform: ctx.platform,
    profileId: profile.meta.id,
    supervisorPid: ctx.pid,
  })
  return { config, profile, app, childEnv }
}

/**
 * open <name> [--tv] / open-id <id> [--tv]: validate, lock, running check,
 * backup, sync, running check, launch, wait, sync, unlock (rule 6). With --tv, a
 * second press while the profile is open and its port answers forwards to the
 * running window instead. Every refusal (whether notified inside or thrown
 * here) goes through the user-message channel (terminal plus dialog) exactly
 * once.
 */
async function openSelector(selector, options = {}) {
  const { tv = false, allowTvFocus = true, ...deps } = options
  const ctx = makeCtx(deps)
  try {
    // 1. Validate (nothing written).
    const { config, profile, app, childEnv } = await inspectOpenTarget(ctx, selector, tv)
    // 2. Lock.
    let lock
    try {
      lock = await acquireLock(ctx, profile)
    } catch (e) {
      // TV tile pressed again while the profile is open and its port answers:
      // let the app forward to the running window once; no lock, backup, sync or wait.
      if (allowTvFocus && tv && e instanceof SyncError && e.code === 'ALREADY_OPEN' &&
          await ctx.portAnswers(profile.meta.port)) {
        const child = await spawnApp(ctx, app, ['--tv'], childEnv, profile)
        void child
        return { focused: true, profile: { id: profile.meta.id, name: profile.meta.name, port: profile.meta.port } }
      }
      throw e
    }
    try {
      ensureProfileDirs(ctx, profile)
      // 3. Running check before backup.
      await checkRunning(ctx, profile, config, 'backup')
      await recoverRestoreLocked(ctx, profile)
      // 4. Backup.
      const backup = await createBackupLocked(ctx, profile)
      // 5. Sync before launch (rule 8).
      const hadState = stateExists(profile)
      const preSync = await preLaunchSync(ctx, profile, config, hadState)
      // 6. Running check before launch.
      await checkRunning(ctx, profile, config, 'launch')
      // Live upload is skipped when disabled, paused by anything other than
      // OFFLINE, or when there is no synced base yet.
      let liveUploader = null
      if (Number(ctx.liveMs) > 0 && !preSync.paused) {
        let baseAtStart = null
        try {
          baseAtStart = loadBaseSnapshot({ stateDir: profile.paths.state, profileId: profile.meta.id, profileKey: profile.meta.key })
        } catch { baseAtStart = null }
        if (baseAtStart) liveUploader = createLiveUploader(ctx, profile, config)
      }
      let liveStopped = false
      const stopLive = async () => {
        if (liveUploader && !liveStopped) {
          liveStopped = true
          await liveUploader.stop()
        }
      }
      try {
        // 7. Launch (no shell, visible window).
        const child = await spawnApp(ctx, app, [tv ? '--tv' : '--no-tv'], childEnv, profile)
        // 8. Wait for the session: only ask whether the port answers; never bind it.
        let session
        try {
          session = await waitForSession({
            child,
            port: profile.meta.port,
            portAnswers: ctx.portAnswers,
            now: ctx.now,
            sleep: ctx.sleep,
            pollMs: ctx.pollMs,
            freeMs: ctx.freeMs,
            failMs: ctx.failMs,
            onTick: liveUploader ? (info) => liveUploader.tick(info) : null,
          })
        } finally {
          await stopLive()
        }
        if (session.outcome === 'APP_FAILED') {
          ctx.notify('The app closed with an error right after starting. Nothing was synced.', { level: 'error', kind: 'app' })
          const err = new SyncError('APP_FAILED', 'The app closed with an error right after starting')
          err.openNotified = true
          throw err
        }
        // 9. Sync after closing (rule 9).
        let postSync
        try {
          postSync = await runSyncWithSummary(ctx, profile, config)
        } catch (e) {
          const err = normalizeSyncError(e)
          postSync = { ok: false, code: err.code }
          if (err.code !== 'OFFLINE') {
            ctx.notify(`Sync after closing did not finish (${err.code}). Your data is safe and it will try again next time.`,
              { level: 'warn', kind: 'sync' })
          }
        }
        return {
          profile: { id: profile.meta.id, name: profile.meta.name, port: profile.meta.port },
          backup,
          preSync,
          session,
          postSync,
        }
      } finally {
        await stopLive()
      }
    } finally {
      releaseLock(lock)
    }
  } catch (e) {
    const err = e instanceof SyncError ? e : new SyncError('ERROR', 'Something went wrong.')
    if (!err.openNotified) {
      err.openNotified = true
      ctx.notify(err.message, { level: 'error', kind: 'refusal' })
    }
    throw err
  }
}

export async function open(name, options = {}) {
  return openSelector({ kind: 'name', name }, options)
}

/** Open a managed profile by its strict profile ID, never by name. */
export async function openById(id, options = {}) {
  return openSelector({ kind: 'id', id }, options)
}

/** sync <name>: only while the profile is closed. */
export async function syncNow(name, deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  await recoverConnectJournalBestEffort(ctx)
  const config = loadConfigCtx(ctx)
  if (!config.server) throw new SyncError('NOT_PAIRED', 'This computer is not paired yet; run pair first')
  const profile = loadProfile(ctx, name)
  const lock = await acquireLock(ctx, profile)
  try {
    ensureProfileDirs(ctx, profile)
    await checkRunning(ctx, profile, config, 'apply')
    await recoverRestoreLocked(ctx, profile)
    try {
      return await runSyncWithSummary(ctx, profile, config)
    } catch (e) {
      const err = normalizeSyncError(e)
      if (err.code === 'OFFLINE') {
        ctx.notify('Sync is offline. Nothing was changed.', { level: 'warn', kind: 'sync' })
        return { status: 'offline' }
      }
      throw err
    }
  } finally {
    releaseLock(lock)
  }
}

// ---------------------------------------------------------------- backup commands

/** Make a backup of the closed profile (skips when unchanged since the newest one). */
export async function backupProfile(name, deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  await recoverConnectJournalBestEffort(ctx)
  const config = loadConfigCtx(ctx)
  const profile = loadProfile(ctx, name)
  const lock = await acquireLock(ctx, profile)
  try {
    ensureProfileDirs(ctx, profile)
    await checkRunning(ctx, profile, config, 'backup')
    await recoverRestoreLocked(ctx, profile)
    return await createBackupLocked(ctx, profile)
  } finally {
    releaseLock(lock)
  }
}

/** Backup timestamps, newest first. */
export function backups(name, deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  const profile = loadProfile(ctx, name)
  return listBackupNames(ctx, profile).reverse()
}

/** Finish an interrupted restore, if one is pending. */
export async function recoverProfile(name, deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  await recoverConnectJournalBestEffort(ctx)
  const config = loadConfigCtx(ctx)
  const profile = loadProfile(ctx, name)
  const lock = await acquireLock(ctx, profile)
  try {
    ensureProfileDirs(ctx, profile)
    await checkRunning(ctx, profile, config, 'restore')
    return await recoverRestoreLocked(ctx, profile)
  } finally {
    releaseLock(lock)
  }
}

/**
 * Restore a backup. Current state is backed up first (unless unchanged since the
 * newest backup), the backup is staged and copied into place with a journaled
 * rename sequence (recoverable by open/sync/restore/recoverProfile), and the
 * sync state folder is kept so the restored content merges as an edit.
 */
export async function restoreProfile(name, timestamp, deps = {}) {
  const ctx = makeCtx(deps)
  assertSafeHome(ctx)
  await recoverConnectJournalBestEffort(ctx)
  const config = loadConfigCtx(ctx)
  const profile = loadProfile(ctx, name)
  if (typeof timestamp !== 'string' || timestamp.length === 0 || timestamp.startsWith('.') ||
      /[\\/\0]/.test(timestamp) || timestamp === '.' || timestamp === '..') {
    throw new SyncError('BACKUP_NOT_FOUND', 'Backup was not found')
  }
  const lock = await acquireLock(ctx, profile)
  try {
    ensureProfileDirs(ctx, profile)
    await checkRunning(ctx, profile, config, 'restore')
    await recoverRestoreLocked(ctx, profile)
    if (!listBackupNames(ctx, profile).includes(timestamp)) {
      throw new SyncError('BACKUP_NOT_FOUND', 'Backup was not found')
    }
    const sourceDir = path.join(profile.paths.backups, timestamp)
    const token = randHex(6)
    const stagingName = `.restore-new-${token}`
    const oldName = `.restore-old-${token}`
    const stagingDir = path.join(profile.paths.dir, stagingName)
    // Stage a complete copy of the chosen backup before the pre-restore backup
    // may rotate the oldest backup (which could be the one being restored).
    try {
      mkdirPrivate(stagingDir)
      copyTreeFsync(sourceDir, stagingDir)
      fsyncDirBestEffort(stagingDir)
    } catch (e) {
      try { fs.rmSync(stagingDir, { recursive: true, force: true }) } catch { /* ignore */ }
      if (e instanceof SyncError && e.code === 'UNSAFE_PATH') throw e
      throw new SyncError('RESTORE_FAILED', 'The backup could not be read')
    }
    let preBackup
    try {
      preBackup = await createBackupLocked(ctx, profile)
    } catch (e) {
      try { fs.rmSync(stagingDir, { recursive: true, force: true }) } catch { /* ignore */ }
      throw e
    }
    const rels = BACKUP_ITEMS.map((rel) => ({
      rel, hasNew: lstatOrNull(path.join(stagingDir, ...rel.split('/'))) !== null,
    }))
    const journal = { v: 1, timestamp, staging: stagingName, old: oldName, rels, phase: 'swapping' }
    writeJournal(profile, journal)
    await finishRestoreLocked(ctx, profile, journal)
    return { restored: true, from: timestamp, preBackup }
  } finally {
    releaseLock(lock)
  }
}

// ---------------------------------------------------------------- CLI

const OPEN_USAGE = 'Usage: open <name> [--tv] | open <name> --after-exit <pid> --json [--tv] | ' +
  'open-id <id> [--tv] | open-id <id> --after-exit <pid> --json [--tv]'
let brokenPipeGuardInstalled = false

function installBrokenPipeGuard() {
  if (brokenPipeGuardInstalled) return
  brokenPipeGuardInstalled = true
  for (const stream of [process.stdout, process.stderr]) {
    try {
      if (stream && typeof stream.on === 'function') stream.on('error', () => {})
    } catch { /* best effort */ }
  }
}

function makeSafeIo(io) {
  const base = io ?? console
  return {
    log: (...args) => { try { base.log(...args) } catch { /* broken pipe after caller exit */ } },
    error: (...args) => { try { base.error(...args) } catch { /* broken pipe after caller exit */ } },
  }
}

function emitJsonLine(io, obj) {
  try { io.log(JSON.stringify(obj)) } catch { /* broken pipe after caller exit */ }
}

function parsePidText(raw) {
  if (typeof raw !== 'string' || !/^[1-9][0-9]{0,9}$/.test(raw)) return null
  const pid = Number(raw)
  return Number.isSafeInteger(pid) && pid > 0 && pid <= 0xffffffff ? pid : null
}

function parseOpenArgs(tokens, { byId = false } = {}) {
  const words = []
  let tv = false
  let json = false
  let afterExitPid = null
  for (let i = 0; i < tokens.length; i++) {
    const t = tokens[i]
    if (t === '--tv') {
      if (tv) throw new SyncError('BAD_ARGS', OPEN_USAGE)
      tv = true
    } else if (t === '--json') {
      if (json) throw new SyncError('BAD_ARGS', OPEN_USAGE)
      json = true
    } else if (t === '--after-exit') {
      if (afterExitPid !== null) throw new SyncError('BAD_ARGS', OPEN_USAGE)
      const raw = tokens[++i]
      const pid = raw === undefined || raw.startsWith('--') ? null : parsePidText(raw)
      if (pid === null) throw new SyncError('BAD_ARGS', OPEN_USAGE)
      afterExitPid = pid
    } else if (t.startsWith('--')) {
      throw new SyncError('BAD_ARGS', OPEN_USAGE)
    } else {
      words.push(t)
    }
  }
  let selector
  if (byId) {
    if (words.length !== 1 || !ID_RE.test(words[0])) throw new SyncError('BAD_ARGS', OPEN_USAGE)
    selector = { kind: 'id', id: words[0] }
  } else {
    const name = words.join(' ')
    if (name.length === 0) throw new SyncError('BAD_ARGS', OPEN_USAGE)
    selector = { kind: 'name', name }
  }
  if ((json || afterExitPid !== null) && !(json && afterExitPid !== null)) {
    throw new SyncError('BAD_ARGS', `--after-exit and --json must be used together; ${OPEN_USAGE}`)
  }
  return { selector, tv, json, afterExitPid }
}

async function callerStartTime(ctx, pid) {
  let st
  try { st = await ctx.processStartTime(pid) } catch {
    throw new SyncError('CALLER_NOT_RUNNING', 'The after-exit caller process could not be verified')
  }
  if (st === null || st === undefined || String(st).length === 0) {
    throw new SyncError('CALLER_NOT_RUNNING', 'The after-exit caller process is not running')
  }
  return String(st)
}

function waitForProceedStream(stream) {
  return new Promise((resolve) => {
    let buffer = ''
    let settled = false
    const cleanup = () => {
      try {
        stream.removeListener('data', onData)
        stream.removeListener('end', onEnd)
        stream.removeListener('error', onError)
        stream.removeListener('close', onClose)
      } catch { /* ignore */ }
      try { stream.pause?.() } catch { /* ignore */ }
      try { stream.unref?.() } catch { /* ignore */ }
    }
    const finish = (ok) => {
      if (settled) return
      settled = true
      cleanup()
      resolve(ok)
    }
    const handleLine = (line) => {
      if (line === 'proceed') finish(true)
    }
    const onData = (chunk) => {
      if (settled) return
      buffer += Buffer.isBuffer(chunk) ? chunk.toString('utf8') : String(chunk)
      let idx
      while ((idx = buffer.indexOf('\n')) >= 0) {
        let line = buffer.slice(0, idx)
        buffer = buffer.slice(idx + 1)
        if (line.endsWith('\r')) line = line.slice(0, -1)
        handleLine(line)
        if (settled) return
      }
      if (buffer.length > 65536) buffer = buffer.slice(-1024)
    }
    const onEnd = () => {
      if (settled) return
      if (buffer.length > 0) {
        let line = buffer
        buffer = ''
        if (line.endsWith('\r')) line = line.slice(0, -1)
        if (line === 'proceed') { finish(true); return }
      }
      finish(false)
    }
    const onError = () => finish(false)
    const onClose = () => onEnd()
    try {
      stream.on('data', onData)
      stream.once('end', onEnd)
      stream.once('error', onError)
      stream.once('close', onClose)
      stream.resume?.()
      if (stream.readableEnded || stream.destroyed) queueMicrotask(() => { if (!settled) onEnd() })
    } catch {
      finish(false)
    }
  })
}

async function waitForProceedLine(ctx) {
  if (ctx.customReadStdin) {
    const raw = await ctx.customReadStdin()
    const text = String(raw ?? '')
    const lines = text.split(/\r?\n/)
    for (let line of lines) {
      if (line.endsWith('\r')) line = line.slice(0, -1)
      if (line === 'proceed') return true
    }
    return false
  }
  return waitForProceedStream(ctx.stdin ?? process.stdin)
}

function envMarker(ctx, name) {
  const env = ctx.env ?? {}
  const win = isWinPlatform(ctx.platform)
  let key = null
  if (win) {
    key = Object.keys(env).find((k) => k === name) ??
      Object.keys(env).find((k) => k.toLowerCase() === name.toLowerCase()) ?? null
  } else if (Object.hasOwn(env, name)) {
    key = name
  }
  return key === null ? { present: false, value: '' } : { present: true, value: String(env[key] ?? '') }
}

/**
 * Resolve and verify the previous (source) session from the markers inherited
 * by the handoff. The source lock must be held by the marker's supervisor PID
 * (a different process from the caller). Missing markers or the reserved
 * Default value fall back to waiting for every live managed profile lock,
 * never bypassing them. Ambiguous or mismatched markers fail closed.
 */
async function resolveAfterExitSource(ctx, callerPid) {
  // One marker pair is used as a whole: the current names when either is present, else the legacy pair.
  const useCurrent = envMarker(ctx, MARKER_ACTIVE_PROFILE).present || envMarker(ctx, MARKER_SUPERVISOR).present
  const active = envMarker(ctx, useCurrent ? MARKER_ACTIVE_PROFILE : LEGACY_MARKER_ACTIVE_PROFILE)
  const supervisor = envMarker(ctx, useCurrent ? MARKER_SUPERVISOR : LEGACY_MARKER_SUPERVISOR)
  if (!active.present && !supervisor.present) {
    return { mode: 'scan', profiles: scanProfiles(ctx) }
  }
  if (active.present && active.value.trim().toLowerCase() === 'default') {
    // Default is not a managed profile and has no launcher lock; still wait for
    // the caller and every live managed lock instead of bypassing them.
    return { mode: 'scan', profiles: scanProfiles(ctx) }
  }
  if (!active.present || !supervisor.present) {
    throw new SyncError('SOURCE_SESSION_INVALID', 'The previous E-Cloudstream Sync session could not be verified')
  }
  if (!ID_RE.test(active.value)) {
    throw new SyncError('SOURCE_SESSION_INVALID', 'The previous E-Cloudstream Sync session could not be verified')
  }
  const supervisorPid = parsePidText(supervisor.value)
  if (supervisorPid === null || supervisorPid === callerPid) {
    throw new SyncError('SOURCE_SESSION_INVALID', 'The previous E-Cloudstream Sync session could not be verified')
  }
  let profile
  try {
    profile = loadProfileById(ctx, active.value)
  } catch {
    throw new SyncError('SOURCE_SESSION_INVALID', 'The previous E-Cloudstream Sync session profile could not be verified')
  }
  const cur = await evaluateLock(ctx, profile.paths.lock)
  if (cur.state === 'unreadable') {
    throw new SyncError('LOCK_UNREADABLE', 'The profile lock is unreadable; remove it only if no launcher is running')
  }
  if (cur.state !== 'held' || !cur.lock || cur.lock.pid !== supervisorPid) {
    throw new SyncError('SOURCE_SESSION_INVALID', 'The previous E-Cloudstream Sync session lock does not match this window')
  }
  return {
    mode: 'profile', profile, supervisorPid,
    lock: { pid: cur.lock.pid, startTime: cur.lock.startTime, token: cur.lock.token },
  }
}

async function waitForAfterExit(ctx, profile, callerPid, callerStart, source = null) {
  const shortTimeoutMs = ctx.afterExitTimeoutMs
  const finalSyncTimeoutMs = ctx.afterExitFinalSyncTimeoutMs ?? shortTimeoutMs
  const started = Number(ctx.now())
  const shortDeadline = started + shortTimeoutMs
  const pollMs = Math.max(1, Math.min(Number(ctx.pollMs) || 100, 100))
  const previousLauncherTimeout = () => new SyncError('AFTER_EXIT_TIMEOUT',
    'Timed out waiting for the previous launcher to finish and release the profile lock')
  let callerGone = false
  let callerGoneAt = null
  const verifiedSource = Boolean(source && source.mode === 'profile')
  const scanProfilesList = source && source.mode === 'scan' ? (source.profiles ?? []) : []
  const targetIsSourceLock = verifiedSource &&
    comparePath(source.profile.paths.lock, ctx.platform) === comparePath(profile.paths.lock, ctx.platform)
  for (;;) {
    if (!callerGone) {
      let st
      try { st = await ctx.processStartTime(callerPid) } catch { st = callerStart }
      if (st === null || st === undefined || String(st) !== callerStart) {
        callerGone = true
        callerGoneAt = Number(ctx.now())
      }
    }
    let targetHeld = false
    {
      const cur = await evaluateLock(ctx, profile.paths.lock)
      if (cur.state === 'held') targetHeld = true
      else if (cur.state === 'unreadable') {
        throw new SyncError('LOCK_UNREADABLE', 'The profile lock is unreadable; remove it only if no launcher is running')
      }
    }
    let sourceHeld = false
    if (verifiedSource) {
      const cur = await evaluateLock(ctx, source.profile.paths.lock)
      if (cur.state === 'unreadable') {
        throw new SyncError('LOCK_UNREADABLE', 'The profile lock is unreadable; remove it only if no launcher is running')
      }
      if (cur.state === 'held') {
        const expected = source.lock
        if (!expected || !cur.lock || cur.lock.pid !== expected.pid ||
            cur.lock.startTime !== expected.startTime || cur.lock.token !== expected.token) {
          throw new SyncError('SOURCE_SESSION_INVALID',
            'The previous E-Cloudstream Sync session lock changed or was replaced while waiting')
        }
        sourceHeld = true
      }
    } else if (scanProfilesList.length > 0) {
      for (const meta of scanProfilesList) {
        if (profile && meta.id === profile.meta.id) continue
        const cur = await evaluateLock(ctx, profilePathsFor(ctx, meta.id).lock)
        if (cur.state === 'unreadable') {
          throw new SyncError('LOCK_UNREADABLE', 'The profile lock is unreadable; remove it only if no launcher is running')
        }
        if (cur.state === 'held') { sourceHeld = true; break }
      }
    }
    const targetFree = !targetHeld || (targetIsSourceLock && !sourceHeld)
    if (callerGone && targetFree && !sourceHeld) return
    const now = Number(ctx.now())
    if (!callerGone) {
      if (!(now < shortDeadline)) {
        throw new SyncError('AFTER_EXIT_TIMEOUT', 'Timed out waiting for the caller process to exit')
      }
    } else if (!verifiedSource) {
      // No verified source session: preserve the short target-only refusal limit.
      if (targetHeld || sourceHeld) {
        if (!(now < shortDeadline)) throw previousLauncherTimeout()
      }
    } else {
      // A separate target lock keeps the short target-only limit.
      if (targetHeld && !targetIsSourceLock && !(now < shortDeadline)) throw previousLauncherTimeout()
      if (sourceHeld) {
        const sourceDeadline = (callerGoneAt ?? started) + finalSyncTimeoutMs
        if (!(now < sourceDeadline)) throw previousLauncherTimeout()
      }
    }
    let sleepMs = pollMs
    if (!callerGone) {
      sleepMs = Math.min(sleepMs, Math.max(1, shortDeadline - now))
    } else if (!verifiedSource) {
      if (targetHeld || sourceHeld) sleepMs = Math.min(sleepMs, Math.max(1, shortDeadline - now))
    } else {
      if (targetHeld && !targetIsSourceLock) sleepMs = Math.min(sleepMs, Math.max(1, shortDeadline - now))
      if (sourceHeld) {
        const sourceDeadline = (callerGoneAt ?? started) + finalSyncTimeoutMs
        sleepMs = Math.min(sleepMs, Math.max(1, sourceDeadline - now))
      }
    }
    await ctx.sleep(Math.max(1, sleepMs))
  }
}

function parseNameArgs(tokens, { allowTv = false } = {}) {
  const words = []
  let tv = false
  for (const t of tokens) {
    if (allowTv && t === '--tv') {
      if (tv) throw new SyncError('BAD_ARGS', 'Usage: open <name> [--tv]')
      tv = true
    } else if (t.startsWith('--')) {
      throw new SyncError('BAD_ARGS', `Unknown option; ${USAGE}`)
    } else {
      words.push(t)
    }
  }
  const name = words.join(' ')
  if (name.length === 0) throw new SyncError('BAD_ARGS', USAGE)
  return { name, tv }
}

/**
 * CLI wrapper. Never throws: returns 0 for a normal session (even offline) and
 * non-zero for refusals. All messages are plain and contain no secrets.
 */
export async function runCli(argv, options = {}) {
  const { io = console, ...deps } = options
  const args = Array.isArray(argv) ? argv.map(String) : []
  const ctxDeps = { ...deps, io }
  try {
    const [cmd, ...rest] = args
    if (cmd === 'config') {
      if (rest.length !== 2 || rest[0] !== '--app' || !rest[1]) throw new SyncError('BAD_ARGS', `Usage: config --app <path>`)
      configureApp(rest[1], ctxDeps)
      io.log('App path saved.')
      return 0
    }
    if (cmd === 'pair') {
      if (rest.length !== 0) throw new SyncError('BAD_ARGS', 'pair reads the pairing string from standard input, not arguments')
      const text = await makeCtx(ctxDeps).readStdin()
      pairDevice(String(text), ctxDeps)
      io.log('Paired with the sync server.')
      return 0
    }
    if (cmd === 'connect') {
      let target = null
      let json = false
      for (const token of rest) {
        if (token === '--json') {
          if (json) throw new SyncError('BAD_ARGS', 'Usage: connect <host[:port]> [--json]')
          json = true
        } else if (token.startsWith('--')) {
          throw new SyncError('BAD_ARGS', 'Usage: connect <host[:port]> [--json]')
        } else if (target === null) {
          target = token
        } else {
          throw new SyncError('BAD_ARGS', 'Usage: connect <host[:port]> [--json]')
        }
      }
      if (!target) throw new SyncError('BAD_ARGS', 'Usage: connect <host[:port]> [--json]')
      const { connectDevice } = await import('./connect.mjs')
      try {
        await connectDevice({ target, json, deps: ctxDeps, io })
        return 0
      } catch (e) {
        if (json) {
          const code = e instanceof SyncError ? e.code : 'ERROR'
          io.log(JSON.stringify({ event: 'error', code }))
          return 1
        }
        throw e
      }
    }
    if (cmd === 'profile') {
      const [sub, ...subRest] = rest
      if (sub === 'add') {
        if (subRest.length < 2) throw new SyncError('BAD_ARGS', 'Usage: profile add <id> <name>')
        const id = subRest[0]
        const name = subRest.slice(1).join(' ')
        const r = addProfile(id, name, ctxDeps)
        io.log(`Profile ${r.name} added on port ${r.port}.`)
        return 0
      }
      if (sub === 'export') {
        if (subRest.length < 1) throw new SyncError('BAD_ARGS', 'Usage: profile export <name>')
        const name = subRest.join(' ')
        if (name.startsWith('--')) throw new SyncError('BAD_ARGS', 'Usage: profile export <name>')
        io.log(exportJoinString(name, ctxDeps))
        return 0
      }
      if (sub === 'join') {
        if (subRest.length !== 0) throw new SyncError('BAD_ARGS', 'profile join reads the join string from standard input, not arguments')
        const text = await makeCtx(ctxDeps).readStdin()
        const r = joinProfile(String(text), ctxDeps)
        io.log(`Profile ${r.name} joined on port ${r.port}.`)
        return 0
      }
      if (sub === 'list') {
        if (subRest.length !== 0) throw new SyncError('BAD_ARGS', 'Usage: profile list')
        const list = listProfiles(ctxDeps)
        if (list.length === 0) io.log('No profiles yet.')
        else for (const p of list) io.log(`${p.name}  ${p.id}  port ${p.port}`)
        return 0
      }
      throw new SyncError('BAD_ARGS', USAGE)
    }
    if (cmd === 'open' || cmd === 'open-id') {
      const byId = cmd === 'open-id'
      const afterExitRequested = rest.includes('--after-exit') || rest.includes('--json')
      if (afterExitRequested) installBrokenPipeGuard()
      const jsonIo = makeSafeIo(io)
      let parsed
      try {
        parsed = parseOpenArgs(rest, { byId })
      } catch (e) {
        if (afterExitRequested) {
          const code = e instanceof SyncError ? e.code : 'BAD_ARGS'
          emitJsonLine(jsonIo, { event: 'error', code })
          return 1
        }
        // Even an open command with bad arguments reaches the desktop dialog once.
        if (e instanceof SyncError) {
          try { makeCtx(ctxDeps).notify(e.message, { level: 'error', kind: 'refusal' }) } catch { /* best effort */ }
        }
        throw e
      }
      if (parsed.afterExitPid === null) {
        await openSelector(parsed.selector, { ...ctxDeps, tv: parsed.tv })
        return 0
      }
      const modeDeps = { ...ctxDeps, io: jsonIo }
      const ctx = makeCtx(modeDeps)
      let ready = false
      let openCalled = false
      try {
        const target = await inspectOpenTarget(ctx, parsed.selector, parsed.tv)
        const callerStart = await callerStartTime(ctx, parsed.afterExitPid)
        const source = await resolveAfterExitSource(ctx, parsed.afterExitPid)
        emitJsonLine(jsonIo, { event: 'ready' })
        ready = true
        const proceed = await waitForProceedLine(ctx)
        if (!proceed) throw new SyncError('ABORTED', 'Opening was aborted before proceed')
        await waitForAfterExit(ctx, target.profile, parsed.afterExitPid, callerStart, source)
        openCalled = true
        await openSelector(parsed.selector, { ...modeDeps, tv: parsed.tv, allowTvFocus: false })
        return 0
      } catch (e) {
        const err = e instanceof SyncError ? e : new SyncError('ERROR', 'Something went wrong.')
        if (ready && !openCalled && err.code !== 'ABORTED') {
          try { ctx.notify(err.message, { level: 'error', kind: 'refusal' }) } catch { /* best effort */ }
          err.openNotified = true
        }
        emitJsonLine(jsonIo, { event: 'error', code: err.code })
        return 1
      }
    }
    if (cmd === 'sync') {
      const { name } = parseNameArgs(rest)
      await syncNow(name, ctxDeps)
      return 0
    }
    if (cmd === 'backups') {
      const { name } = parseNameArgs(rest)
      const list = backups(name, ctxDeps)
      if (list.length === 0) io.log('No backups.')
      else for (const ts of list) io.log(ts)
      return 0
    }
    if (cmd === 'restore') {
      if (rest.length < 2) throw new SyncError('BAD_ARGS', 'Usage: restore <name> <timestamp>')
      const timestamp = rest[rest.length - 1]
      const nameTokens = rest.slice(0, -1)
      if (nameTokens.some((t) => t.startsWith('--'))) throw new SyncError('BAD_ARGS', 'Usage: restore <name> <timestamp>')
      const name = nameTokens.join(' ')
      if (name.length === 0) throw new SyncError('BAD_ARGS', 'Usage: restore <name> <timestamp>')
      await restoreProfile(name, timestamp, ctxDeps)
      makeCtx(ctxDeps).notify(`Restored backup ${timestamp}.`)
      return 0
    }
    throw new SyncError('BAD_ARGS', USAGE)
  } catch (e) {
    const code = e instanceof SyncError ? e.code : 'ERROR'
    const message = e instanceof SyncError ? e.message : 'Something went wrong.'
    io.error(`Error (${code}): ${message}`)
    return 1
  }
}

const invokedDirectly = (() => {
  try {
    return Boolean(process.argv[1]) && pathToFileURL(fs.realpathSync(process.argv[1])).href === import.meta.url
  } catch { return false }
})()

if (invokedDirectly) {
  runCli(process.argv.slice(2)).then((code) => { process.exitCode = code })
}
