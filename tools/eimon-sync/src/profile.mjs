// Profile export/apply (Module A).
//
// Allowlisted data, derived from the desktop app source:
//
// | Snapshot item                                  | Stored as                              | App source |
// |------------------------------------------------|----------------------------------------|------------|
// | pref/rebuild_preference/0/video_pos_dur/<id>   | JSON PosDur {position,duration}        | DataStoreHelper.kt:49 VIDEO_POS_DUR, :764-768 setViewPos, :836-839 getViewPos |
// | pref/rebuild_preference/0/video_watch_state/<id> | JSON VideoWatchState enum            | DataStoreHelper.kt:50 VIDEO_WATCH_STATE, :845-858 |
// | pref/rebuild_preference/0/result_watch_state/<id> | JSON int WatchType                  | DataStoreHelper.kt:51 RESULT_WATCH_STATE, :869-886 |
// | pref/rebuild_preference/0/result_watch_state_data/<id> | JSON BookmarkedData            | DataStoreHelper.kt:52 RESULT_WATCH_STATE_DATA, :681-690 |
// | pref/rebuild_preference/0/result_favorites_state_data/<id> | JSON FavoritesData          | DataStoreHelper.kt:54 RESULT_FAVORITES_STATE_DATA, :744-762 |
// | pref/rebuild_preference/0/result_subscribed_state_data/<id> | JSON SubscribedData        | DataStoreHelper.kt:53 RESULT_SUBSCRIBED_STATE_DATA, :712-742 |
// | pref/rebuild_preference/0/result_resume_watching_2/<id> | JSON ResumeWatching (parentId=id)  | DataStoreHelper.kt:55 RESULT_RESUME_WATCHING, :632-670 |
// | pref/rebuild_preference/0/result_season/<id>   | JSON int                               | DataStoreHelper.kt:59 RESULT_SEASON, :888-894 |
// | pref/rebuild_preference/0/result_episode/<id>  | JSON int                               | DataStoreHelper.kt:58 RESULT_EPISODE, :896-902 |
// | pref/rebuild_preference/0/result_dub/<id>      | JSON int DubStatus ordinal             | DataStoreHelper.kt:60 RESULT_DUB, :860-867 |
// | pref/rebuild_preference/download_header_cache/<id> | JSON DownloadHeaderCached; only for IDs referenced by an exported resume entry; exported from main key, else BACKUP_download_header_cache/<id>; never deleted on apply | DataStore.kt:17-18; HomeViewModel.kt:82-98; DownloadManager.kt / DownloadViewModel.kt use the same keys |
// | repo/<url>                                     | RepositoryData object from REPOSITORIES_KEY | ExtensionsViewModel.kt:22-27,43; RepositoryManager.kt:356-374 |
// | plugin/<tail>                                  | { meta: PluginData without filePath, sha256 } | PluginManager.kt:75-76 PLUGINS_KEY, :84-90 PluginData, :252-260 rebasing, :1182-1190 path below files/Extensions |
// | iptv/<id>                                      | IptvPlaylist object minus volatile fields; exactly one of url (remote/Xtream) or fileSha256 (local M3U file, blob in files) | Iptv.kt:99-153, :316 desktop_iptv_playlists, toJson :124-131, local file loading :803-815 |
// | livetv-off/<tail>/<encodeURIComponent(name)>   | true                                   | ExtensionLiveTv.kt:48,59,70-77; PluginLoadState.kt:218-219 normalizePath |
//
// Account scoping: DataStoreHelper.kt:69 realKey "${currentAccount}/$key", :201 currentAccount = selectedKeyIndex (0 = default account).
// Stores: SharedPreferencesImpl.kt:107-113 host stores live in shared_prefs_host/, sidecars in shared_prefs_runtime/; DataStore.kt:26
// rebuild_preference is the app preference store; default prefs (PreferenceManager) are com.lagradost.cloudstream3_preferences.
// Never exported: auth_*, cookies, trust decisions, download queue, caches, desktop_look_*, update info, device settings, other accounts,
// PLUGINS_KEY_LOCAL, and every key not named above. Exported snapshots also carry non-enumerable warnings, unknown and storesPresent.
import fs from 'node:fs'
import path from 'node:path'
import { createHash } from 'node:crypto'
import { fileURLToPath } from 'node:url'
import { FORMAT, SyncError } from './types.mjs'
import { readStore, writeStore } from './prefs.mjs'

const MAIN_STORE = 'rebuild_preference'
const APP_STORE = 'com.lagradost.cloudstream3_preferences'

const RESUME_PREFIX = '0/result_resume_watching_2/'
const OWNED_PREF_PREFIXES = [
  RESUME_PREFIX,
  '0/video_pos_dur/',
  '0/video_watch_state/',
  '0/result_watch_state/',
  '0/result_watch_state_data/',
  '0/result_favorites_state_data/',
  '0/result_subscribed_state_data/',
  '0/result_season/',
  '0/result_episode/',
  '0/result_dub/',
]
const HEADER_PREFIX = 'download_header_cache/'
const BACKUP_HEADER_PREFIX = 'BACKUP_download_header_cache/'
const VOLATILE_PLAYLIST_FIELDS = ['account', 'live', 'movies', 'series']
// Blob sources seen by the last exportSnapshot per data directory, so readFileBlob can tell a changed file from an absent blob.
const exportedBlobSources = new Map()
const HEX64 = /^[0-9a-f]{64}$/
const INT_MIN = -2147483648
const INT_MAX = 2147483647
const LONG_MIN = -(1n << 63n)
const LONG_MAX = (1n << 63n) - 1n
const SPECIAL_FLOATS = new Set(['NaN', 'Infinity', '-Infinity'])

const badSnapshot = (message = 'invalid snapshot') => new SyncError('SNAPSHOT_INVALID', message)
const badSettings = () => new SyncError('SETTINGS_INVALID', 'profile settings are invalid')

function sha256Hex(buf) {
  return createHash('sha256').update(buf).digest('hex')
}

function isObject(v) {
  return v !== null && typeof v === 'object' && !Array.isArray(v)
}

function itemKeyCompare(a, b) {
  return a < b ? -1 : a > b ? 1 : 0
}

function ownedPrefix(name) {
  for (const prefix of OWNED_PREF_PREFIXES) {
    if (name.startsWith(prefix) && name.length > prefix.length) return prefix
  }
  return null
}

function isValidTail(tail) {
  if (typeof tail !== 'string' || tail.length === 0 || tail.includes('\\') || tail.includes('\0')) return false
  const segs = tail.split('/')
  for (const seg of segs) {
    if (seg.length === 0 || seg === '.' || seg === '..' || /^[A-Za-z]:/.test(seg)) return false
  }
  const last = segs[segs.length - 1]
  return last.endsWith('.cs3') && last.length > '.cs3'.length
}

function tailFromFilePath(filePath) {
  if (typeof filePath !== 'string') return null
  const marker = '/files/Extensions/'
  const norm = filePath.replaceAll('\\', '/')
  const at = norm.lastIndexOf(marker)
  if (at < 0) return null
  const tail = norm.slice(at + marker.length)
  return tail.length > 0 ? tail : null
}

function pluginHostPath(baseDir, tail) {
  return path.join(baseDir, 'files', 'Extensions', ...tail.split('/'))
}

function isLocalFilePlaylist(playlist) {
  return isObject(playlist) &&
    playlist.user == null && playlist.pass == null &&
    typeof playlist.url === 'string' && !/^http/i.test(playlist.url)
}

function localPlaylistFilePath(url) {
  if (typeof url !== 'string') return null
  if (!/^file:/i.test(url)) return url
  try {
    return fileURLToPath(url)
  } catch {
    // Tolerate non-standard file: spellings that Java URI(path) would resolve.
    let rest = url.replace(/^file:/i, '')
    if (rest.startsWith('//')) rest = rest.replace(/^\/\/[^/]*/, '')
    try {
      return decodeURIComponent(rest)
    } catch {
      return null
    }
  }
}

function resolvePlaylistFilePath(url) {
  let filePath = localPlaylistFilePath(url)
  if (filePath === null || filePath.length === 0) return null
  // A Windows-formatted simulated path on a POSIX host ("\tmp\...") still names the host file.
  if (path.sep === '/' && filePath.startsWith('\\')) filePath = filePath.replaceAll('\\', '/')
  return path.resolve(filePath)
}

function tryReadRegular(filePath) {
  if (typeof filePath !== 'string') return null
  try {
    if (!fs.statSync(filePath).isFile()) return null
    return fs.readFileSync(filePath)
  } catch {
    return null
  }
}

function hostStoreXmlPath(baseDir, storeName) {
  return path.join(baseDir, 'shared_prefs_host', `${storeName}.xml`)
}

function hostStoreExists(baseDir, storeName) {
  try {
    return fs.statSync(hostStoreXmlPath(baseDir, storeName)).isFile()
  } catch {
    return false
  }
}

function managedPlaylistsDir(baseDir) {
  return path.join(baseDir, 'eimon-sync', 'playlists')
}

function managedPlaylistHostPath(baseDir, id) {
  return path.join(managedPlaylistsDir(baseDir), `${sha256Hex(Buffer.from(id, 'utf8'))}.m3u`)
}

function isInsideDir(dir, candidate) {
  const rel = path.relative(path.resolve(dir), path.resolve(candidate))
  return rel.length > 0 && rel !== '..' && !rel.startsWith(`..${path.sep}`) && !path.isAbsolute(rel)
}

function walkRegularFiles(dir, out) {
  let entries
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true })
  } catch {
    return
  }
  for (const entry of entries) {
    const full = path.join(dir, entry.name)
    if (entry.isDirectory()) walkRegularFiles(full, out)
    else if (entry.isFile()) out.push(full)
  }
}

function ownedPluginTail(entry) {
  if (!isObject(entry) || entry.isOnline !== true || typeof entry.filePath !== 'string') return null
  const tail = tailFromFilePath(entry.filePath)
  return tail && isValidTail(tail) ? tail : null
}

function formatFilePath(hostAbs, platform) {
  return platform === 'win32' ? hostAbs.replaceAll('/', '\\') : hostAbs.replaceAll('\\', '/')
}

// App rule: PluginLoadState.normalizePath(path) = File(path).absolutePath (absolute paths are returned unchanged).
function normalizePathFor(p, platform) {
  if (typeof p !== 'string') return p
  const rooted = p.startsWith('/') || p.startsWith('\\') || /^[A-Za-z]:[\\/]/.test(p)
  if (platform === 'win32') return rooted ? p : path.win32.resolve(p)
  // Rooted paths are also accepted unchanged when a POSIX profile is simulated on a Windows host (and vice versa).
  return rooted ? p : path.posix.resolve(p)
}

// Compare normalized owner paths across separator spelling (and case on Windows).
function canonicalOwnerPath(p, platform) {
  const norm = p.replaceAll('\\', '/')
  return platform === 'win32' ? norm.toLowerCase() : norm
}

function encodeLiveTvKey(ownerPath, apiName) {
  return Buffer.from(`${ownerPath}\0${apiName}`, 'utf8').toString('base64url')
}

function decodeLiveTvKey(member) {
  if (typeof member !== 'string' || !/^[A-Za-z0-9_-]+$/.test(member)) return null
  const buf = Buffer.from(member, 'base64url')
  if (buf.toString('base64url') !== member) return null
  const text = buf.toString('utf8')
  const nul = text.indexOf('\0')
  if (nul <= 0) return null
  return { path: text.slice(0, nul), apiName: text.slice(nul + 1) }
}

function assertNoSymlink(baseDir, relParts) {
  let cur = baseDir
  for (const part of relParts) {
    cur = path.join(cur, part)
    let st
    try {
      st = fs.lstatSync(cur)
    } catch (err) {
      if (err && (err.code === 'ENOENT' || err.code === 'ENOTDIR')) return
      throw new SyncError('PLUGIN_PATH_UNSAFE', 'plugin path cannot be inspected')
    }
    if (st.isSymbolicLink()) throw new SyncError('PLUGIN_PATH_UNSAFE', 'refusing to write through a symlink')
  }
}

function fsyncDirBestEffort(dir) {
  let fd
  try {
    fd = fs.openSync(dir, 'r')
    fs.fsyncSync(fd)
  } catch {
    // directories cannot be fsynced on Windows
  } finally {
    if (fd !== undefined) {
      try { fs.closeSync(fd) } catch {}
    }
  }
}

function writeFileAtomic(file, data, errorCode = 'PLUGIN_WRITE_FAILED') {
  const dir = path.dirname(file)
  fs.mkdirSync(dir, { recursive: true })
  const tmp = path.join(dir, `.${path.basename(file)}.tmp-${process.pid}-${Math.random().toString(36).slice(2)}`)
  try {
    const fd = fs.openSync(tmp, 'wx')
    try {
      fs.writeFileSync(fd, data)
      fs.fsyncSync(fd)
    } finally {
      fs.closeSync(fd)
    }
    fs.renameSync(tmp, file)
    fsyncDirBestEffort(dir)
  } catch (err) {
    try { fs.rmSync(tmp, { force: true }) } catch {}
    if (err instanceof SyncError) throw err
    throw new SyncError(errorCode, 'file could not be written')
  }
}

// ---------- settings parsing ----------

function readJsonArrayPref(prefs, key) {
  const entry = prefs.get(key)
  if (!entry) return { existed: false, list: [] }
  if (entry.t !== 'string') throw badSettings()
  let parsed
  try {
    parsed = JSON.parse(entry.v)
  } catch {
    throw badSettings()
  }
  if (!Array.isArray(parsed)) throw badSettings()
  return { existed: true, list: parsed }
}

function parseRepos(prefs) {
  const { existed, list } = readJsonArrayPref(prefs, 'REPOSITORIES_KEY')
  const byUrl = new Map()
  for (const repo of list) {
    if (!isObject(repo) || typeof repo.url !== 'string' || repo.url.length === 0) throw badSettings()
    if (byUrl.has(repo.url)) continue // duplicate URL: keep the first entry
    byUrl.set(repo.url, repo)
  }
  return { existed, byUrl }
}

function parsePlugins(prefs) {
  const { existed, list } = readJsonArrayPref(prefs, 'PLUGINS_KEY')
  for (const plugin of list) {
    if (!isObject(plugin)) throw badSettings()
  }
  return { existed, list }
}

function parseIptv(appPrefs) {
  const { existed, list } = readJsonArrayPref(appPrefs, 'desktop_iptv_playlists')
  const byId = new Map()
  for (const playlist of list) {
    if (!isObject(playlist) || typeof playlist.id !== 'string' || playlist.id.length === 0) throw badSettings()
    if (byId.has(playlist.id)) continue // duplicate playlist ID: keep the first entry
    if (typeof playlist.url !== 'string') throw badSettings()
    byId.set(playlist.id, playlist)
  }
  return { existed, byId }
}

function parseDisabled(appPrefs) {
  const entry = appPrefs.get('desktop_live_tv_disabled_providers')
  if (!entry) return { existed: false, members: [] }
  if (entry.t !== 'set' || !Array.isArray(entry.v) || !entry.v.every((x) => typeof x === 'string')) throw badSettings()
  return { existed: true, members: entry.v }
}

// ---------- snapshot validation ----------

function normalizeSnapshotPrefValue(value) {
  if (!isObject(value)) throw badSnapshot()
  const keys = Object.keys(value)
  if (keys.length !== 2 || !Object.prototype.hasOwnProperty.call(value, 't') || !Object.prototype.hasOwnProperty.call(value, 'v')) {
    throw badSnapshot()
  }
  const { t, v } = value
  if (t === 'string') {
    if (typeof v !== 'string') throw badSnapshot()
    return { t, v }
  }
  if (t === 'boolean') {
    if (typeof v !== 'boolean') throw badSnapshot()
    return { t, v }
  }
  if (t === 'int') {
    if (!Number.isInteger(v) || v < INT_MIN || v > INT_MAX) throw badSnapshot()
    return { t, v: v === 0 ? 0 : v }
  }
  if (t === 'long') {
    if (typeof v !== 'string' || !/^[+-]?\d+$/.test(v)) throw badSnapshot()
    const big = BigInt(v)
    if (big < LONG_MIN || big > LONG_MAX) throw badSnapshot()
    return { t, v: big.toString() }
  }
  if (t === 'float') {
    if (typeof v === 'string') {
      if (!SPECIAL_FLOATS.has(v)) throw badSnapshot()
      return { t, v }
    }
    if (typeof v !== 'number' || !Number.isFinite(v)) throw badSnapshot()
    return { t, v: v === 0 ? 0 : v }
  }
  if (t === 'set') {
    if (!Array.isArray(v) || !v.every((x) => typeof x === 'string')) throw badSnapshot()
    return { t, v: [...new Set(v)].sort() }
  }
  throw badSnapshot()
}

function validatePluginMeta(meta, makeError) {
  if (!isObject(meta) || Object.prototype.hasOwnProperty.call(meta, 'filePath')) throw makeError()
  if (typeof meta.internalName !== 'string' || meta.internalName.length === 0) throw makeError()
  if (meta.isOnline !== true) throw makeError()
  // kotlinx.serialization is configured with explicitNulls=false, so a null url may be omitted.
  if (!(meta.url === undefined || meta.url === null || typeof meta.url === 'string')) throw makeError()
  if (!Number.isInteger(meta.version)) throw makeError()
}

function validateSnapshot(snapshot) {
  if (!isObject(snapshot) || snapshot.format !== FORMAT) throw badSnapshot()
  if (!isObject(snapshot.items) || !isObject(snapshot.files)) throw badSnapshot()
  const files = new Map()
  for (const [sha, len] of Object.entries(snapshot.files)) {
    if (!HEX64.test(sha) || !Number.isSafeInteger(len) || len < 0) throw badSnapshot()
    files.set(sha, len)
  }
  const out = {
    prefs: new Map(),
    repos: new Map(),
    plugins: new Map(),
    iptv: new Map(),
    liveTv: [],
  }
  const resumeIds = new Set()
  const headers = []
  for (const key of Object.keys(snapshot.items)) {
    const value = snapshot.items[key]
    if (key.startsWith('pref/')) {
      const rest = key.slice('pref/'.length)
      const slash = rest.indexOf('/')
      if (slash <= 0) throw badSnapshot()
      const store = rest.slice(0, slash)
      const name = rest.slice(slash + 1)
      if (store !== MAIN_STORE || name.length === 0) throw badSnapshot()
      const prefValue = normalizeSnapshotPrefValue(value)
      if (ownedPrefix(name)) {
        if (name.startsWith(RESUME_PREFIX)) resumeIds.add(name.slice(RESUME_PREFIX.length))
        out.prefs.set(name, prefValue)
      } else if (name.startsWith(HEADER_PREFIX)) {
        const id = name.slice(HEADER_PREFIX.length)
        if (id.length === 0) throw badSnapshot()
        headers.push({ name, id, value: prefValue })
      } else {
        throw badSnapshot()
      }
    } else if (key.startsWith('repo/')) {
      const url = key.slice('repo/'.length)
      if (url.length === 0 || !isObject(value) || value.url !== url) throw badSnapshot()
      out.repos.set(url, value)
    } else if (key.startsWith('plugin/')) {
      const tail = key.slice('plugin/'.length)
      if (!isValidTail(tail) || !isObject(value)) throw badSnapshot()
      validatePluginMeta(value.meta, badSnapshot)
      if (typeof value.sha256 !== 'string' || !HEX64.test(value.sha256)) throw badSnapshot()
      if (out.plugins.has(tail)) throw badSnapshot()
      out.plugins.set(tail, { meta: value.meta, sha256: value.sha256 })
    } else if (key.startsWith('iptv/')) {
      const id = key.slice('iptv/'.length)
      if (id.length === 0 || !isObject(value) || value.id !== id) throw badSnapshot()
      const hasUrl = Object.prototype.hasOwnProperty.call(value, 'url')
      const hasFile = Object.prototype.hasOwnProperty.call(value, 'fileSha256')
      if (hasUrl === hasFile) throw badSnapshot()
      if (hasUrl) {
        if (typeof value.url !== 'string' || value.url.length === 0) throw badSnapshot()
      } else {
        if (typeof value.fileSha256 !== 'string' || !HEX64.test(value.fileSha256)) throw badSnapshot()
        if (!files.has(value.fileSha256)) throw badSnapshot()
      }
      out.iptv.set(id, value)
    } else if (key.startsWith('livetv-off/')) {
      const rest = key.slice('livetv-off/'.length)
      const slash = rest.lastIndexOf('/')
      if (slash <= 0) throw badSnapshot()
      const tail = rest.slice(0, slash)
      const encApi = rest.slice(slash + 1)
      if (!isValidTail(tail) || encApi.length === 0 || value !== true) throw badSnapshot()
      let apiName
      try {
        apiName = decodeURIComponent(encApi)
      } catch {
        throw badSnapshot()
      }
      if (apiName.length === 0) throw badSnapshot()
      out.liveTv.push({ tail, apiName })
    } else {
      throw badSnapshot()
    }
  }
  for (const header of headers) {
    if (!resumeIds.has(header.id)) throw badSnapshot()
    out.prefs.set(header.name, header.value)
  }
  const referenced = new Set()
  for (const [tail, item] of out.plugins) {
    if (!files.has(item.sha256)) throw badSnapshot()
    referenced.add(item.sha256)
  }
  for (const playlist of out.iptv.values()) {
    if (Object.prototype.hasOwnProperty.call(playlist, 'fileSha256')) {
      if (!files.has(playlist.fileSha256)) throw badSnapshot()
      referenced.add(playlist.fileSha256)
    }
  }
  if (referenced.size !== files.size) throw badSnapshot()
  const liveSeen = new Set()
  for (const entry of out.liveTv) {
    if (!out.plugins.has(entry.tail)) throw badSnapshot()
    const k = `${entry.tail}\0${entry.apiName}`
    if (liveSeen.has(k)) throw badSnapshot()
    liveSeen.add(k)
  }
  out.files = files
  return out
}

// Pure snapshot validation; applySnapshot uses the same function.
export function checkSnapshot(snapshot) {
  validateSnapshot(snapshot)
}

// ---------- export ----------

export function exportSnapshot(dataDir, platform = process.platform) {
  const baseDir = path.resolve(dataDir)
  const warnings = []
  const unknown = new Set()
  const items = {}
  const files = {}
  const blobSources = new Map()
  const recordSource = (sha, filePath) => {
    let paths = blobSources.get(sha)
    if (!paths) {
      paths = new Set()
      blobSources.set(sha, paths)
    }
    paths.add(filePath)
  }

  const prefs = readStore(baseDir, MAIN_STORE)
  const appPrefs = readStore(baseDir, APP_STORE)
  const storesPresent = {
    main: hostStoreExists(baseDir, MAIN_STORE),
    app: hostStoreExists(baseDir, APP_STORE),
  }
  const prefItem = (name, entry) => {
    items[`pref/${MAIN_STORE}/${name}`] = entry.t === 'set' ? { t: 'set', v: [...entry.v] } : { t: entry.t, v: entry.v }
  }

  const resumeIds = new Set()
  for (const [name, entry] of prefs) {
    if (entry.t === 'null') continue
    if (name.startsWith(RESUME_PREFIX) && name.length > RESUME_PREFIX.length) resumeIds.add(name.slice(RESUME_PREFIX.length))
    if (ownedPrefix(name)) prefItem(name, entry)
  }
  // Download headers: only for IDs referenced by an exported resume entry; main key first, else backup, under the main item key.
  const headerIds = new Set()
  for (const [name, entry] of prefs) {
    if (entry.t === 'null' || !name.startsWith(HEADER_PREFIX) || name.length <= HEADER_PREFIX.length) continue
    const id = name.slice(HEADER_PREFIX.length)
    if (!resumeIds.has(id)) continue
    headerIds.add(id)
    prefItem(`${HEADER_PREFIX}${id}`, entry)
  }
  for (const [name, entry] of prefs) {
    if (entry.t === 'null' || !name.startsWith(BACKUP_HEADER_PREFIX) || name.length <= BACKUP_HEADER_PREFIX.length) continue
    const id = name.slice(BACKUP_HEADER_PREFIX.length)
    if (!resumeIds.has(id) || headerIds.has(id)) continue
    prefItem(`${HEADER_PREFIX}${id}`, entry)
  }

  const repos = parseRepos(prefs)
  for (const [url, repo] of repos.byUrl) items[`repo/${url}`] = repo

  const pluginList = parsePlugins(prefs)
  const seenTails = new Set()
  const pluginInfos = []
  const missingPluginInfos = []
  for (const entry of pluginList.list) {
    if (entry.isOnline !== true) continue
    if (typeof entry.filePath !== 'string') {
      warnings.push({ code: 'PLUGIN_PATH_INVALID' })
      continue
    }
    const tail = tailFromFilePath(entry.filePath)
    if (!tail || !isValidTail(tail)) {
      warnings.push({ code: 'PLUGIN_PATH_INVALID' })
      continue
    }
    if (seenTails.has(tail)) continue // duplicate plugin tail: keep the first entry
    seenTails.add(tail)
    const hostPath = pluginHostPath(baseDir, tail)
    const buf = tryReadRegular(hostPath)
    if (buf === null) {
      warnings.push({ code: 'PLUGIN_FILE_MISSING', tail })
      unknown.add(`plugin/${tail}`)
      missingPluginInfos.push({ tail, hostPath })
      continue
    }
    const meta = { ...entry }
    delete meta.filePath
    validatePluginMeta(meta, badSettings)
    const sha = sha256Hex(buf)
    files[sha] = buf.length
    items[`plugin/${tail}`] = { meta, sha256: sha }
    pluginInfos.push({ tail, hostPath })
    recordSource(sha, hostPath)
  }

  const iptv = parseIptv(appPrefs)
  for (const playlist of iptv.byId.values()) {
    const id = playlist.id
    const clean = { ...playlist }
    for (const field of VOLATILE_PLAYLIST_FIELDS) delete clean[field]
    delete clean.fileSha256
    if (isLocalFilePlaylist(playlist)) {
      const filePath = resolvePlaylistFilePath(playlist.url)
      const buf = filePath ? tryReadRegular(filePath) : null
      if (buf === null) {
        unknown.add(`iptv/${id}`)
        continue
      }
      const sha = sha256Hex(buf)
      files[sha] = buf.length
      delete clean.url
      clean.fileSha256 = sha
      recordSource(sha, filePath)
    }
    items[`iptv/${id}`] = clean
  }

  const disabled = parseDisabled(appPrefs)
  const decodedMembers = []
  for (const member of disabled.members) {
    const dec = decodeLiveTvKey(member)
    if (dec && dec.apiName.length > 0) decodedMembers.push(dec)
  }
  const ownerKey = (hostPath) => canonicalOwnerPath(normalizePathFor(formatFilePath(hostPath, platform), platform), platform)
  for (const info of pluginInfos) {
    const owner = ownerKey(info.hostPath)
    for (const dec of decodedMembers) {
      if (canonicalOwnerPath(dec.path, platform) !== owner) continue
      items[`livetv-off/${info.tail}/${encodeURIComponent(dec.apiName)}`] = true
    }
  }
  for (const info of missingPluginInfos) {
    const owner = ownerKey(info.hostPath)
    for (const dec of decodedMembers) {
      if (canonicalOwnerPath(dec.path, platform) !== owner) continue
      unknown.add(`livetv-off/${info.tail}/${encodeURIComponent(dec.apiName)}`)
    }
  }

  const sortedItems = {}
  for (const key of Object.keys(items).sort()) sortedItems[key] = items[key]
  const sortedFiles = {}
  for (const sha of Object.keys(files).sort()) sortedFiles[sha] = files[sha]
  const snapshot = { format: FORMAT, items: sortedItems, files: sortedFiles }
  Object.defineProperty(snapshot, 'warnings', { value: warnings, enumerable: false })
  Object.defineProperty(snapshot, 'unknown', { value: [...unknown].sort(), enumerable: false })
  Object.defineProperty(snapshot, 'storesPresent', { value: storesPresent, enumerable: false })
  exportedBlobSources.set(baseDir, blobSources)
  return snapshot
}

// ---------- live history-only export (launcher live upload) ----------

/** True for snapshot items that belong to watch history (never repos/plugins/playlists/settings/livetv). */
export function isHistoryItemKey(key) {
  if (typeof key !== 'string') return false
  const prefix = `pref/${MAIN_STORE}/`
  if (!key.startsWith(prefix)) return false
  const name = key.slice(prefix.length)
  if (!name) return false
  if (ownedPrefix(name)) return true
  return name.startsWith(HEADER_PREFIX) && name.length > HEADER_PREFIX.length
}

function historyItemsFromPrefs(prefs) {
  const items = {}
  const resumeIds = new Set()
  const prefItem = (name, entry) => {
    items[`pref/${MAIN_STORE}/${name}`] = entry.t === 'set' ? { t: 'set', v: [...entry.v] } : { t: entry.t, v: entry.v }
  }
  for (const [name, entry] of prefs) {
    if (entry.t === 'null') continue
    if (name.startsWith(RESUME_PREFIX) && name.length > RESUME_PREFIX.length) resumeIds.add(name.slice(RESUME_PREFIX.length))
    if (ownedPrefix(name)) prefItem(name, entry)
  }
  const headerIds = new Set()
  for (const [name, entry] of prefs) {
    if (entry.t === 'null' || !name.startsWith(HEADER_PREFIX) || name.length <= HEADER_PREFIX.length) continue
    const id = name.slice(HEADER_PREFIX.length)
    if (!resumeIds.has(id)) continue
    headerIds.add(id)
    prefItem(`${HEADER_PREFIX}${id}`, entry)
  }
  for (const [name, entry] of prefs) {
    if (entry.t === 'null' || !name.startsWith(BACKUP_HEADER_PREFIX) || name.length <= BACKUP_HEADER_PREFIX.length) continue
    const id = name.slice(BACKUP_HEADER_PREFIX.length)
    if (!resumeIds.has(id) || headerIds.has(id)) continue
    prefItem(`${HEADER_PREFIX}${id}`, entry)
  }
  const sorted = {}
  for (const key of Object.keys(items).sort()) sorted[key] = items[key]
  return sorted
}

function stampOfFile(file) {
  try {
    const st = fs.statSync(file, { bigint: true })
    if (!st.isFile()) return 'not-file'
    return `${st.mtimeNs}:${st.size}`
  } catch (e) {
    if (e && (e.code === 'ENOENT' || e.code === 'ENOTDIR')) return null
    throw e
  }
}

function historyStoreStamps(baseDir) {
  const xml = path.join(baseDir, 'shared_prefs_host', `${MAIN_STORE}.xml`)
  const wal = path.join(baseDir, 'shared_prefs_runtime', `${MAIN_STORE}.xml.wal`)
  return { xml: stampOfFile(xml), wal: stampOfFile(wal) }
}

/**
 * History-only snapshot for live upload: reads only the main preference store
 * (XML and its WAL), never hashes plugins/playlists and never writes anything.
 * XML/WAL stamps are compared before and after the read; if either file changed
 * the read is retried a few times, then null (skip this round) is returned.
 * A missing or unreadable store also returns null.
 * options.readStore / options.stamps / options.onChange are injectable for tests.
 */
export function exportHistorySnapshot(dataDir, platform = process.platform, options = {}) {
  void platform
  const baseDir = path.resolve(dataDir)
  const attempts = Number.isInteger(options.attempts) && options.attempts > 0 ? options.attempts : 5
  const readStoreFn = typeof options.readStore === 'function' ? options.readStore : readStore
  const stampsFn = typeof options.stamps === 'function' ? options.stamps : historyStoreStamps
  for (let attempt = 0; attempt < attempts; attempt++) {
    let before
    try { before = stampsFn(baseDir) } catch { return null }
    if (!before || before.xml === null) return null
    let prefs
    try { prefs = readStoreFn(baseDir, MAIN_STORE) } catch { return null }
    let after
    try { after = stampsFn(baseDir) } catch { return null }
    if (before.xml !== after.xml || before.wal !== after.wal) {
      if (typeof options.onChange === 'function') options.onChange(attempt)
      continue
    }
    return { format: FORMAT, items: historyItemsFromPrefs(prefs), files: {} }
  }
  return null
}

// ---------- local blob lookup ----------

function collectCandidateBlobFiles(baseDir) {
  const raw = []
  walkRegularFiles(path.join(baseDir, 'files', 'Extensions'), raw)
  walkRegularFiles(managedPlaylistsDir(baseDir), raw)
  try {
    const appPrefs = readStore(baseDir, APP_STORE)
    const iptv = parseIptv(appPrefs)
    for (const playlist of iptv.byId.values()) {
      if (!isLocalFilePlaylist(playlist)) continue
      const filePath = resolvePlaylistFilePath(playlist.url)
      if (filePath) raw.push(filePath)
    }
  } catch {
    // Unreadable playlist settings only remove that blob source; plugin and managed copies are still checked.
  }
  return [...new Set(raw.map((p) => path.resolve(p)))]
}

export function readFileBlob(dataDir, sha256) {
  if (typeof sha256 !== 'string' || !HEX64.test(sha256)) throw new SyncError('BLOB_INVALID', 'invalid blob hash')
  const baseDir = path.resolve(dataDir)
  const trySource = (filePath) => {
    const buf = tryReadRegular(filePath)
    return buf !== null && sha256Hex(buf) === sha256 ? buf : null
  }
  const sources = exportedBlobSources.get(baseDir)
  const recorded = sources ? sources.get(sha256) : null
  if (recorded) {
    for (const filePath of recorded) {
      const buf = trySource(filePath)
      if (buf !== null) return buf
    }
  }
  for (const filePath of collectCandidateBlobFiles(baseDir)) {
    const buf = trySource(filePath)
    if (buf !== null) return buf
  }
  if (recorded) throw new SyncError('BLOB_HASH', 'local blob changed since the snapshot was exported')
  throw new SyncError('BLOB_MISSING', 'blob is not present in this profile')
}

// ---------- apply ----------

function prefEntryEqual(a, b) {
  if (!a || !b || a.t !== b.t) return false
  if (a.t === 'null') return true
  if (a.t === 'set') {
    return Array.isArray(a.v) && Array.isArray(b.v) && a.v.length === b.v.length && a.v.every((x, i) => x === b.v[i])
  }
  return a.v === b.v
}

function prefMapsEqual(a, b) {
  if (a.size !== b.size) return false
  for (const [k, v] of a) {
    if (!b.has(k) || !prefEntryEqual(v, b.get(k))) return false
  }
  return true
}

function clonePrefMap(map) {
  const out = new Map()
  for (const [k, v] of map) out.set(k, v.t === 'set' ? { t: 'set', v: [...v.v] } : { t: v.t, v: v.v })
  return out
}

function cleanupManagedPlaylists(baseDir, playlistList) {
  const dir = managedPlaylistsDir(baseDir)
  let st
  try {
    st = fs.lstatSync(dir)
  } catch {
    return
  }
  if (!st.isDirectory() || st.isSymbolicLink()) return
  const used = new Set()
  for (const playlist of playlistList) {
    if (!isLocalFilePlaylist(playlist)) continue
    const filePath = resolvePlaylistFilePath(playlist.url)
    if (filePath && isInsideDir(dir, filePath)) used.add(path.resolve(filePath))
  }
  const files = []
  walkRegularFiles(dir, files)
  for (const file of files) {
    if (used.has(path.resolve(file))) continue
    try {
      fs.unlinkSync(file)
    } catch (err) {
      if (err && err.code === 'ENOENT') continue
      throw new SyncError('PLAYLIST_WRITE_FAILED', 'unused managed playlist file could not be deleted')
    }
  }
}

export async function applySnapshot(dataDir, snapshot, getBlob, platform = process.platform) {
  const baseDir = path.resolve(dataDir)
  const s = validateSnapshot(snapshot)

  // Read and validate all existing local state before touching anything.
  const prefs = readStore(baseDir, MAIN_STORE)
  const appPrefs = readStore(baseDir, APP_STORE)
  const localRepos = parseRepos(prefs)
  const localPlugins = parsePlugins(prefs)
  const localIptv = parseIptv(appPrefs)
  const localDisabled = parseDisabled(appPrefs)
  const pluginPresent = (tail) => {
    try {
      return fs.statSync(pluginHostPath(baseDir, tail)).isFile()
    } catch {
      return false
    }
  }

  // First distinct owned local plugin tails; unowned entries (offline, outside Extensions, invalid path) are kept.
  const localOwnedTails = []
  const localOwnedSeen = new Set()
  for (const entry of localPlugins.list) {
    const tail = ownedPluginTail(entry)
    if (!tail || localOwnedSeen.has(tail)) continue
    localOwnedSeen.add(tail)
    localOwnedTails.push(tail)
  }

  // Refuse symlinks on every plugin path we might write or delete.
  for (const tail of s.plugins.keys()) {
    assertNoSymlink(baseDir, ['files', 'Extensions', ...tail.split('/')])
  }
  const deleteTails = localOwnedTails.filter((tail) => !s.plugins.has(tail) && pluginPresent(tail))
  for (const tail of deleteTails) {
    assertNoSymlink(baseDir, ['files', 'Extensions', ...tail.split('/')])
  }

  // Fetch and verify every blob (plugins and local M3U playlists) before writing anything.
  const blobs = new Map()
  for (const sha of [...s.files.keys()].sort()) {
    let buf
    try {
      buf = await getBlob(sha)
    } catch (err) {
      if (err instanceof SyncError) throw err
      throw new SyncError('BLOB_MISSING', 'blob is missing')
    }
    if (!Buffer.isBuffer(buf)) throw new SyncError('BLOB_MISSING', 'blob is missing')
    if (buf.length !== s.files.get(sha) || sha256Hex(buf) !== sha) {
      throw new SyncError('BLOB_HASH', 'blob does not match its snapshot hash')
    }
    blobs.set(sha, buf)
  }

  // ----- rebuild both preference maps in memory -----
  const newPrefs = clonePrefMap(prefs)
  for (const name of [...newPrefs.keys()]) {
    if (ownedPrefix(name)) newPrefs.delete(name)
  }
  for (const [name, value] of s.prefs) {
    if (name.startsWith(HEADER_PREFIX)) {
      const id = name.slice(HEADER_PREFIX.length)
      const localMain = prefs.get(name)
      const localBackup = prefs.get(BACKUP_HEADER_PREFIX + id)
      let effective = null
      if (localMain && localMain.t !== 'null') effective = localMain
      else if (localBackup && localBackup.t !== 'null') effective = localBackup
      if (!effective || !prefEntryEqual(effective, value)) newPrefs.set(name, value)
    } else {
      newPrefs.set(name, value)
    }
  }

  // Repositories: keep local order for surviving entries, append new ones sorted by item key.
  const newRepoList = []
  const localRepoUrls = new Set()
  for (const repo of localRepos.byUrl.values()) {
    localRepoUrls.add(repo.url)
    if (s.repos.has(repo.url)) newRepoList.push(s.repos.get(repo.url))
  }
  const addedRepoUrls = [...s.repos.keys()].filter((url) => !localRepoUrls.has(url))
  addedRepoUrls.sort((a, b) => itemKeyCompare(`repo/${a}`, `repo/${b}`))
  for (const url of addedRepoUrls) newRepoList.push(s.repos.get(url))
  if (newRepoList.length > 0 || localRepos.existed) {
    newPrefs.set('REPOSITORIES_KEY', { t: 'string', v: JSON.stringify(newRepoList) })
  }

  // Plugins: unowned local entries and locally-missing unowned-file entries stay in their local position.
  const newPluginList = []
  const placedTails = new Set()
  const handledOwnedLocal = new Set()
  function pluginObject(tail) {
    const item = s.plugins.get(tail)
    const hostPath = pluginHostPath(baseDir, tail)
    return { ...item.meta, filePath: formatFilePath(hostPath, platform) }
  }
  for (const entry of localPlugins.list) {
    const tail = ownedPluginTail(entry)
    if (!tail) {
      newPluginList.push(entry)
      continue
    }
    if (handledOwnedLocal.has(tail)) continue // duplicate local plugin tail collapses to the first entry
    handledOwnedLocal.add(tail)
    if (s.plugins.has(tail)) {
      newPluginList.push(pluginObject(tail))
      placedTails.add(tail)
    } else if (!pluginPresent(tail)) {
      newPluginList.push(entry)
    }
  }
  const newTails = [...s.plugins.keys()].filter((tail) => !placedTails.has(tail))
  newTails.sort((a, b) => itemKeyCompare(`plugin/${a}`, `plugin/${b}`))
  for (const tail of newTails) {
    placedTails.add(tail)
    newPluginList.push(pluginObject(tail))
  }
  if (newPluginList.length > 0 || localPlugins.existed) {
    newPrefs.set('PLUGINS_KEY', { t: 'string', v: JSON.stringify(newPluginList) })
  }

  // IPTV playlists: rebuild, preserving unknown fields and local volatile fields; local M3U blobs go to the managed folder.
  const newAppPrefs = clonePrefMap(appPrefs)
  const newIptvList = []
  const localIptvIds = new Set()
  const managedWrites = new Map()
  function playlistMatchesLocalFile(localPlaylist, sha) {
    if (!isLocalFilePlaylist(localPlaylist)) return false
    const filePath = resolvePlaylistFilePath(localPlaylist.url)
    if (!filePath) return false
    const buf = tryReadRegular(filePath)
    return buf !== null && sha256Hex(buf) === sha
  }
  function playlistObject(snapshotPlaylist, localPlaylist) {
    const out = { ...snapshotPlaylist }
    const hasFile = Object.prototype.hasOwnProperty.call(snapshotPlaylist, 'fileSha256')
    delete out.fileSha256
    if (hasFile) {
      const sha = snapshotPlaylist.fileSha256
      if (localPlaylist && playlistMatchesLocalFile(localPlaylist, sha)) {
        out.url = localPlaylist.url
      } else {
        const hostPath = managedPlaylistHostPath(baseDir, snapshotPlaylist.id)
        out.url = formatFilePath(hostPath, platform)
        managedWrites.set(hostPath, { buf: blobs.get(sha), sha })
      }
    } else {
      out.url = snapshotPlaylist.url
    }
    for (const field of VOLATILE_PLAYLIST_FIELDS) {
      if (localPlaylist && Object.prototype.hasOwnProperty.call(localPlaylist, field)) out[field] = localPlaylist[field]
      else delete out[field]
    }
    return out
  }
  for (const localPlaylist of localIptv.byId.values()) {
    localIptvIds.add(localPlaylist.id)
    if (s.iptv.has(localPlaylist.id)) {
      newIptvList.push(playlistObject(s.iptv.get(localPlaylist.id), localPlaylist))
    }
  }
  const addedIptvIds = [...s.iptv.keys()].filter((id) => !localIptvIds.has(id))
  addedIptvIds.sort((a, b) => itemKeyCompare(`iptv/${a}`, `iptv/${b}`))
  for (const id of addedIptvIds) newIptvList.push(playlistObject(s.iptv.get(id), null))
  if (newIptvList.length > 0 || localIptv.existed) {
    newAppPrefs.set('desktop_iptv_playlists', { t: 'string', v: JSON.stringify(newIptvList) })
  }

  // Disabled Live TV providers: rebuild keys for known plugin tails, leave unknown-plugin keys untouched.
  const ownerPaths = new Set()
  for (const tail of s.plugins.keys()) {
    const formatted = formatFilePath(pluginHostPath(baseDir, tail), platform)
    ownerPaths.add(canonicalOwnerPath(normalizePathFor(formatted, platform), platform))
  }
  const disabledResult = new Set()
  for (const member of localDisabled.members) {
    const dec = decodeLiveTvKey(member)
    if (dec && ownerPaths.has(canonicalOwnerPath(dec.path, platform))) continue
    disabledResult.add(member)
  }
  for (const entry of s.liveTv) {
    const formatted = formatFilePath(pluginHostPath(baseDir, entry.tail), platform)
    const ownerPath = normalizePathFor(formatted, platform)
    disabledResult.add(encodeLiveTvKey(ownerPath, entry.apiName))
  }
  const newDisabledMembers = [...disabledResult].sort()
  if (newDisabledMembers.length > 0 || localDisabled.existed) {
    newAppPrefs.set('desktop_live_tv_disabled_providers', { t: 'set', v: newDisabledMembers })
  }

  // ----- writes: plugin and playlist files, rebuild_preference, app preferences, deletions last -----
  for (const tail of [...s.plugins.keys()].sort((a, b) => itemKeyCompare(`plugin/${a}`, `plugin/${b}`))) {
    const item = s.plugins.get(tail)
    const buf = blobs.get(item.sha256)
    const hostPath = pluginHostPath(baseDir, tail)
    let existing = null
    try {
      existing = fs.statSync(hostPath)
    } catch {
      existing = null
    }
    if (existing) {
      if (existing.isDirectory()) throw new SyncError('PLUGIN_WRITE_FAILED', 'plugin path is a directory')
      if (existing.isFile()) {
        try {
          if (existing.size === buf.length && sha256Hex(fs.readFileSync(hostPath)) === item.sha256) continue
        } catch {
          // fall through and replace
        }
      }
    }
    writeFileAtomic(hostPath, buf)
  }
  for (const hostPath of [...managedWrites.keys()].sort()) {
    const { buf, sha } = managedWrites.get(hostPath)
    if (buf === undefined) throw new SyncError('BLOB_MISSING', 'blob is missing')
    const existing = tryReadRegular(hostPath)
    if (existing !== null && existing.length === buf.length && sha256Hex(existing) === sha) continue
    writeFileAtomic(hostPath, buf, 'PLAYLIST_WRITE_FAILED')
  }

  if (!prefMapsEqual(prefs, newPrefs)) writeStore(baseDir, MAIN_STORE, newPrefs)
  if (!prefMapsEqual(appPrefs, newAppPrefs)) writeStore(baseDir, APP_STORE, newAppPrefs)

  for (const tail of deleteTails.sort()) {
    const hostPath = pluginHostPath(baseDir, tail)
    let st
    try {
      st = fs.lstatSync(hostPath)
    } catch (err) {
      if (err && (err.code === 'ENOENT' || err.code === 'ENOTDIR')) continue
      throw new SyncError('PLUGIN_WRITE_FAILED', 'removed plugin file could not be deleted')
    }
    if (st.isSymbolicLink()) throw new SyncError('PLUGIN_PATH_UNSAFE', 'refusing to write through a symlink')
    if (!st.isFile()) continue
    try {
      fs.unlinkSync(hostPath)
    } catch (err) {
      if (err && err.code === 'ENOENT') continue
      throw new SyncError('PLUGIN_WRITE_FAILED', 'removed plugin file could not be deleted')
    }
  }
  cleanupManagedPlaylists(baseDir, newIptvList)
}
