import https from 'node:https'
import fs from 'node:fs'
import path from 'node:path'
import { randomBytes, timingSafeEqual, X509Certificate } from 'node:crypto'
import { FORMAT, SyncError, canonicalJson } from './types.mjs'
import {
  MAX_SNAPSHOT_BODY, MAX_BLOB_BODY, blobName, checkProfileId, checkRev, decryptBlob, decryptConflicts,
  decryptSnapshot, decryptState, encryptBlob, encryptConflicts, encryptSnapshot, encryptState,
  normalizeProfileKey, sha256Hex,
} from './crypto.mjs'
import { guardDeletions, itemBlobRefs, merge } from './merge.mjs'
import { isHistoryItemKey } from './profile.mjs'

// On 409 the client may fetch and merge again at most 5 times (6 push attempts in total).
const MAX_CAS_RETRIES = 5
const REV_RE = /^(0|[1-9][0-9]{0,12})$/

function isObject(v) {
  return v !== null && typeof v === 'object' && !Array.isArray(v)
}

function isPosix() {
  return process.platform !== 'win32'
}

function chmodQuiet(file, mode) {
  if (!isPosix()) return
  try { fs.chmodSync(file, mode) } catch { /* ignore */ }
}

function syncDir(dir) {
  if (!isPosix()) return
  try {
    const fd = fs.openSync(dir, 'r')
    try { fs.fsyncSync(fd) } finally { fs.closeSync(fd) }
  } catch { /* not all filesystems allow opening a directory */ }
}

/** Write temp file in the same folder, fsync, rename. */
export function writeFileAtomicSync(file, data, mode = 0o600) {
  fs.mkdirSync(path.dirname(file), { recursive: true, mode: 0o700 })
  const tmp = `${file}.${randomBytes(6).toString('hex')}.tmp`
  const buf = typeof data === 'string' ? Buffer.from(data, 'utf8') : data
  const fd = fs.openSync(tmp, 'wx', mode)
  try {
    fs.writeFileSync(fd, buf) // writeFileSync loops on short writes, unlike a single writeSync
    fs.fsyncSync(fd)
  } catch (e) {
    fs.closeSync(fd)
    try { fs.unlinkSync(tmp) } catch { /* ignore */ }
    throw e
  }
  fs.closeSync(fd)
  chmodQuiet(tmp, mode)
  fs.renameSync(tmp, file)
  chmodQuiet(file, mode)
  syncDir(path.dirname(file))
}

function emptySnapshot() {
  return { format: FORMAT, items: {}, files: {} }
}

function checkSnapshotShape(snap, label = 'snapshot') {
  if (!isObject(snap)) throw new SyncError('SNAPSHOT_INVALID', `${label} is not an object`)
  if (snap.format !== FORMAT) {
    throw new SyncError('FORMAT', `${label} has an unsupported format`, { expected: FORMAT })
  }
  if (!isObject(snap.items) || !isObject(snap.files)) {
    throw new SyncError('SNAPSHOT_INVALID', `${label} is malformed`)
  }
  return snap
}

function snapshotsEqual(a, b) {
  return canonicalJson({ format: FORMAT, items: a.items, files: a.files }) ===
    canonicalJson({ format: FORMAT, items: b.items, files: b.files })
}

// ---------------------------------------------------------------- transport

function mapNetError(err) {
  if (err instanceof SyncError) return err
  const code = String(err?.code ?? '')
  const message = String(err?.message ?? '')
  if (err?.name === 'AbortError' || code === 'ABORT_ERR' || code === 'ABORTED') {
    return new SyncError('ABORTED', 'Request aborted')
  }
  if (code === 'CERT_MISMATCH' || /CERT|SELF_SIGNED|UNABLE_TO_VERIFY|ALTNAME|SIGNATURE/i.test(code) ||
      /certificate|CERT_MISMATCH/i.test(message)) {
    return new SyncError('CERT_MISMATCH', 'Server certificate does not match the pinned certificate')
  }
  if (/^(ERR_SSL_|ERR_TLS_)/.test(code) && code !== 'ERR_TLS_HANDSHAKE_TIMEOUT') {
    return new SyncError('CERT_MISMATCH', 'TLS handshake failed')
  }
  return new SyncError('OFFLINE', 'Server is unreachable')
}

export function createClient({ url, cert, token, timeoutMs = 30_000, signal = null } = {}) {
  if (typeof url !== 'string') throw new SyncError('BAD_ARGS', 'url is required')
  let base
  try { base = new URL(url) } catch { throw new SyncError('BAD_ARGS', 'url is invalid') }
  if (base.protocol !== 'https:') throw new SyncError('BAD_ARGS', 'Only https URLs are supported')
  if (base.username || base.password) throw new SyncError('BAD_ARGS', 'Credentials in the URL are not allowed')
  if (base.pathname !== '/' && base.pathname !== '') throw new SyncError('BAD_ARGS', 'url must not contain a path')
  let certPem = Buffer.isBuffer(cert) ? cert.toString('utf8') : cert
  if (typeof certPem === 'string' && !certPem.includes('BEGIN CERTIFICATE')) {
    // Also accept a path to a PEM file.
    try {
      const fromFile = fs.readFileSync(certPem, 'utf8')
      if (fromFile.includes('BEGIN CERTIFICATE')) certPem = fromFile
    } catch { /* fall through to BAD_CERT */ }
  }
  if (typeof certPem !== 'string' || !certPem.includes('BEGIN CERTIFICATE')) {
    throw new SyncError('BAD_CERT', 'A certificate PEM is required for pinning')
  }
  let pinnedRaw
  try { pinnedRaw = Buffer.from(new X509Certificate(certPem).raw) } catch {
    throw new SyncError('BAD_CERT', 'Certificate PEM is invalid')
  }
  if (typeof token !== 'string' || !/^\S{1,512}$/.test(token)) {
    throw new SyncError('BAD_ARGS', 'A device token is required')
  }
  const hostname = base.hostname.replace(/^\[|\]$/g, '')
  const port = base.port ? Number(base.port) : 443
  // No keep-alive and no cached TLS sessions: every request re-verifies the pinned cert.
  const agent = new https.Agent({ keepAlive: false, maxCachedSessions: 0 })

  function checkServerIdentity(_host, peer) {
    const raw = peer && peer.raw ? Buffer.from(peer.raw) : null
    if (!raw || raw.length !== pinnedRaw.length || !timingSafeEqual(raw, pinnedRaw)) {
      const err = new Error('CERT_MISMATCH')
      err.code = 'CERT_MISMATCH'
      return err
    }
    return undefined
  }

  function request(method, reqPath, { headers = {}, body = null, auth = true, maxBytes = 64 * 1024 } = {}) {
    return new Promise((resolve, reject) => {
      let settled = false
      const finish = (err, value) => {
        if (settled) return
        settled = true
        if (err) reject(err)
        else resolve(value)
      }
      if (signal && signal.aborted) {
        finish(new SyncError('ABORTED', 'Request aborted'))
        return
      }
      const reqHeaders = { ...headers }
      if (auth) reqHeaders.authorization = `Bearer ${token}`
      if (body !== null) reqHeaders['content-length'] = String(body.length)
      let req
      try {
        req = https.request({
          hostname,
          port,
          path: reqPath,
          method,
          headers: reqHeaders,
          ca: [certPem],
          rejectUnauthorized: true,
          checkServerIdentity,
          minVersion: 'TLSv1.2',
          agent,
          timeout: timeoutMs,
          ...(signal ? { signal } : {}),
        }, (res) => {
          const chunks = []
          let total = 0
          res.on('data', (chunk) => {
            total += chunk.length
            if (total > maxBytes) {
              req.destroy()
              finish(new SyncError('TOO_LARGE', 'Server response exceeds the size limit'))
              return
            }
            chunks.push(chunk)
          })
          res.on('end', () => finish(null, {
            status: res.statusCode,
            headers: res.headers,
            body: Buffer.concat(chunks, total),
          }))
          res.on('error', (e) => finish(mapNetError(e)))
          res.on('aborted', () => finish(new SyncError('OFFLINE', 'Server closed the connection')))
        })
      } catch (e) {
        finish(mapNetError(e))
        return
      }
      req.on('error', (e) => finish(mapNetError(e)))
      req.on('timeout', () => {
        req.destroy(Object.assign(new Error('request timed out'), { code: 'ETIMEDOUT' }))
      })
      if (body !== null) req.end(body)
      else req.end()
    })
  }

  function parseJsonBody(res) {
    try { return JSON.parse(res.body.toString('utf8')) } catch {
      throw new SyncError('SERVER_ERROR', 'Server returned malformed JSON')
    }
  }

  function failStatus(status) {
    if (status === 401) return new SyncError('UNAUTHORIZED', 'Server rejected the device token')
    if (status === 403) return new SyncError('FORBIDDEN', 'Server denied access to this profile')
    if (status === 404) return new SyncError('NOT_FOUND', 'Profile was not found or not granted to this device')
    if (status === 413) return new SyncError('TOO_LARGE', 'Request body exceeds the server limit')
    if (status === 400) return new SyncError('BAD_REQUEST', 'Server rejected the request')
    return new SyncError('SERVER_ERROR', `Server returned HTTP ${status}`)
  }

  const profilePath = (profileId) => `/v1/profiles/${checkProfileId(profileId)}`

  async function getRev(profileId) {
    const res = await request('GET', profilePath(profileId), { maxBytes: 4096 })
    if (res.status !== 200) throw failStatus(res.status)
    const obj = parseJsonBody(res)
    if (!obj || !Number.isSafeInteger(obj.rev) || obj.rev < 0) {
      throw new SyncError('SERVER_ERROR', 'Server returned an invalid revision')
    }
    return obj.rev
  }

  async function getSnapshot(profileId) {
    const res = await request('GET', `${profilePath(profileId)}/snapshot`, {
      maxBytes: MAX_SNAPSHOT_BODY + 4096,
    })
    if (res.status === 404) throw new SyncError('NOT_FOUND', 'Snapshot was not found')
    if (res.status !== 200) throw failStatus(res.status)
    const header = res.headers['x-rev']
    if (typeof header !== 'string' || !REV_RE.test(header)) {
      throw new SyncError('SERVER_ERROR', 'Server returned a snapshot without a valid revision')
    }
    return { rev: Number(header), bytes: res.body }
  }

  async function putSnapshot(profileId, rev, bytes) {
    checkRev(rev)
    if (!Buffer.isBuffer(bytes)) throw new SyncError('BAD_ARGS', 'Snapshot bytes must be a Buffer')
    const res = await request('PUT', `${profilePath(profileId)}/snapshot`, {
      headers: { 'if-match': String(rev), 'content-type': 'application/octet-stream' },
      body: bytes,
      maxBytes: 4096,
    })
    if (res.status === 409) {
      let cur
      try { cur = JSON.parse(res.body.toString('utf8')).rev } catch { cur = undefined }
      throw new SyncError('CONFLICT', 'Snapshot revision changed', Number.isSafeInteger(cur) ? { rev: cur } : undefined)
    }
    if (res.status !== 200) throw failStatus(res.status)
    const obj = parseJsonBody(res)
    if (!obj || obj.rev !== rev + 1) throw new SyncError('SERVER_ERROR', 'Server returned an unexpected revision')
    return { rev: obj.rev }
  }

  async function headBlob(profileId, name) {
    const res = await request('HEAD', `${profilePath(profileId)}/blobs/${name}`, { maxBytes: 0 })
    if (res.status === 404) return { exists: false }
    if (res.status !== 200) throw failStatus(res.status)
    const len = Number(res.headers['content-length'])
    return { exists: true, size: Number.isSafeInteger(len) ? len : undefined }
  }

  async function getBlob(profileId, name) {
    const res = await request('GET', `${profilePath(profileId)}/blobs/${name}`, {
      maxBytes: MAX_BLOB_BODY + 4096,
    })
    if (res.status === 404) throw new SyncError('BLOB_MISSING', 'Blob is missing on the server')
    if (res.status !== 200) throw failStatus(res.status)
    return res.body
  }

  async function putBlob(profileId, name, bytes) {
    if (!Buffer.isBuffer(bytes)) throw new SyncError('BAD_ARGS', 'Blob bytes must be a Buffer')
    const res = await request('PUT', `${profilePath(profileId)}/blobs/${name}`, {
      headers: { 'content-type': 'application/octet-stream' },
      body: bytes,
      maxBytes: 4096,
    })
    if (res.status !== 200) throw failStatus(res.status)
    return { size: bytes.length }
  }

  async function health() {
    const res = await request('GET', '/v1/health', { auth: false, maxBytes: 1024 })
    if (res.status !== 200) throw failStatus(res.status)
    return parseJsonBody(res)
  }

  return Object.freeze({
    url: base.href, getRev, getSnapshot, putSnapshot, headBlob, getBlob, putBlob, health,
  })
}

// ---------------------------------------------------------------- sync state

function stateFilePath(stateDir, profileId) {
  return path.join(stateDir, `${profileId}.state`)
}

function pendingStateFilePath(stateDir, profileId) {
  return path.join(stateDir, `${profileId}.pending`)
}

function readStateFile(file, profileId, keyBuf) {
  let bytes
  try {
    bytes = fs.readFileSync(file)
  } catch (e) {
    if (e && e.code === 'ENOENT') return null
    throw new SyncError('BAD_STATE', 'Sync state could not be read')
  }
  let state
  try {
    state = decryptState(keyBuf, profileId, bytes)
  } catch {
    throw new SyncError('BAD_STATE', 'Sync state is unreadable with this profile key')
  }
  if (!isObject(state) || state.v !== 1 || state.profileId !== profileId ||
      !Number.isSafeInteger(state.lastRev) || state.lastRev < 0) {
    throw new SyncError('BAD_STATE', 'Sync state is invalid')
  }
  try {
    checkSnapshotShape(state.base, 'stored base')
    if (state.seen !== undefined) checkSnapshotShape(state.seen, 'stored seen snapshot')
  } catch (e) {
    if (e instanceof SyncError) throw new SyncError('BAD_STATE', 'Sync state holds an invalid snapshot')
    throw e
  }
  return state
}

function loadState(stateDir, profileId, keyBuf) {
  const state = readStateFile(stateFilePath(stateDir, profileId), profileId, keyBuf)
  // A crash after local apply but before the state file was replaced leaves the
  // applied snapshot here; it is the correct base for local data that was changed
  // by that apply, so a later remote deletion is not mistaken for a local edit.
  const pending = readStateFile(pendingStateFilePath(stateDir, profileId), profileId, keyBuf)
  if (pending && (!state || pending.lastRev > state.lastRev)) {
    Object.defineProperty(pending, 'fromPending', { value: true, enumerable: false })
    return pending
  }
  return state
}

/** Snapshot at the stored revision as last seen on the server (live-pushed states keep it separately). */
function stateSeenSnapshot(state) {
  return state && state.seen !== undefined ? state.seen : state.base
}

/** Current three-way base snapshot for a profile, or null when it has never synced. */
export function loadBaseSnapshot({ stateDir, profileId, profileKey } = {}) {
  checkProfileId(profileId)
  const keyBuf = normalizeProfileKey(profileKey)
  if (typeof stateDir !== 'string' || stateDir.length === 0) throw new SyncError('BAD_ARGS', 'stateDir is required')
  const state = loadState(stateDir, profileId, keyBuf)
  return state ? state.base : null
}

function clearPendingState(stateDir, profileId) {
  try {
    fs.unlinkSync(pendingStateFilePath(stateDir, profileId))
  } catch (e) {
    if (!e || e.code !== 'ENOENT') throw new SyncError('BAD_STATE', 'Pending sync state could not be removed')
  }
}

function writePendingState(stateDir, profileId, keyBuf, state) {
  checkSnapshotShape(state.base, 'pending base snapshot')
  const bytes = encryptState(keyBuf, profileId, state)
  writeFileAtomicSync(pendingStateFilePath(stateDir, profileId), bytes, 0o600)
}

function saveState(stateDir, profileId, keyBuf, state) {
  const bytes = encryptState(keyBuf, profileId, state)
  writeFileAtomicSync(stateFilePath(stateDir, profileId), bytes, 0o600)
  clearPendingState(stateDir, profileId)
}

function writeConflicts(stateDir, profileId, keyBuf, rev, conflicts) {
  const payload = { v: 1, profileId, rev, conflicts, at: Date.now() }
  const bytes = encryptConflicts(keyBuf, profileId, payload)
  const name = `${profileId}-${Date.now()}-${randomBytes(4).toString('hex')}.conflicts`
  writeFileAtomicSync(path.join(stateDir, 'conflicts', name), bytes, 0o600)
}

// ---------------------------------------------------------------- sync

async function runValidate(validate, snapshot, label) {
  if (!validate) return
  try {
    await validate(snapshot)
  } catch (e) {
    if (e instanceof SyncError) throw e
    throw new SyncError('SNAPSHOT_INVALID', `${label} snapshot failed validation`)
  }
}

async function fetchRemote(client, profileId, keyBuf, ctx, validate) {
  let rev = await client.getRev(profileId)
  if (!Number.isSafeInteger(rev) || rev < 0) {
    throw new SyncError('SERVER_ERROR', 'Server returned an invalid revision')
  }
  if (rev === 0) {
    if (ctx.everSynced || ctx.seenRev > 0) {
      throw new SyncError('SERVER_RESET', 'Server profile is empty after this device had synced it')
    }
    return { rev: 0, snapshot: null }
  }
  if (rev < ctx.seenRev) throw new SyncError('ROLLBACK', 'Server revision went back below the last one seen')
  const got = await client.getSnapshot(profileId)
  const sRev = got.rev
  if (!Number.isSafeInteger(sRev) || sRev < 0) {
    throw new SyncError('SERVER_ERROR', 'Server returned an invalid snapshot revision')
  }
  if (sRev < rev) throw new SyncError('ROLLBACK', 'Server returned a snapshot older than announced')
  if (sRev < ctx.seenRev) throw new SyncError('ROLLBACK', 'Server returned a snapshot older than the last one seen')
  const { snapshot, baseRev } = decryptSnapshot(keyBuf, profileId, got.bytes)
  try {
    checkSnapshotShape(snapshot, 'remote snapshot')
  } catch (e) {
    if (e instanceof SyncError && e.code === 'FORMAT') throw e
    throw new SyncError('BAD_CIPHERTEXT', 'Decrypted snapshot is malformed')
  }
  await runValidate(validate, snapshot, 'remote')
  if (baseRev !== sRev - 1) {
    throw new SyncError('ROLLBACK', 'Snapshot does not claim the revision before the one it is served at')
  }
  if (sRev > ctx.seenRev && baseRev < ctx.seenRev) {
    throw new SyncError('ROLLBACK', 'Snapshot is based on a revision older than the last one seen')
  }
  if (sRev === ctx.seenRev) {
    if (!ctx.seenSnapshot || !snapshotsEqual(ctx.seenSnapshot, snapshot)) {
      throw new SyncError('ROLLBACK', 'Server snapshot at the already seen revision differs')
    }
  }
  ctx.seenRev = sRev
  ctx.seenSnapshot = snapshot
  return { rev: sRev, snapshot }
}

async function uploadBlobs(merged, client, profileId, keyBuf, readBlob) {
  for (const [sha, size] of Object.entries(merged.files)) {
    const name = blobName(keyBuf, sha)
    const head = await client.headBlob(profileId, name)
    if (head && head.exists) continue
    let data
    try {
      data = await readBlob(sha)
    } catch {
      throw new SyncError('BLOB_MISSING', 'A blob needed by the merged snapshot is missing locally')
    }
    if (data === undefined || data === null) {
      throw new SyncError('BLOB_MISSING', 'A blob needed by the merged snapshot is missing locally')
    }
    if (!Buffer.isBuffer(data)) data = Buffer.from(data)
    // The file may have changed between exportSnapshot and readBlob: never push a bad reference.
    if (data.length !== size || sha256Hex(data) !== sha) {
      throw new SyncError('BLOB_HASH', 'Local blob does not match the snapshot hash')
    }
    const envelope = encryptBlob(keyBuf, profileId, sha, data)
    await client.putBlob(profileId, name, envelope)
  }
}

function isHeaderItemKey(key) {
  if (typeof key !== 'string' || !key.startsWith('pref/')) return false
  const parts = key.split('/')
  if (!parts[1]) return false
  return (parts.length === 4 && parts[2] === 'download_header_cache' && Boolean(parts[3])) ||
    (parts.length === 5 && parts[2] === '0' && parts[3] === 'download_header_cache' && Boolean(parts[4]))
}

function checkLocalEmpty(local, base, storesPresent, allowMassDelete, unknownKeys = []) {
  if (allowMassDelete || !base) return
  const baseKeys = Object.keys(base.items)
  if (baseKeys.length === 0) return
  // Removing the last items of a small profile is an ordinary edit. Only a
  // larger profile (>= 5 non-header base items) with no items and no unknown
  // keys is treated as a damaged local profile.
  const nonHeaderBase = baseKeys.filter((k) => !isHeaderItemKey(k)).length
  const localHasItems = Object.keys(local.items).length > 0
  if (!localHasItems && unknownKeys.length === 0 && nonHeaderBase >= 5) {
    throw new SyncError('LOCAL_EMPTY', 'Local snapshot is empty while the last synced snapshot has at least 5 non-header items')
  }
  // The missing-store rule always applies, regardless of profile size.
  if (storesPresent && typeof storesPresent === 'object') {
    if (storesPresent.main === false && baseKeys.some((k) =>
      k.startsWith('pref/rebuild_preference/') || k.startsWith('repo/') || k.startsWith('plugin/'))) {
      throw new SyncError('LOCAL_EMPTY', 'Main preferences store is missing while the last synced snapshot has items from it')
    }
    if (storesPresent.app === false && baseKeys.some((k) =>
      k.startsWith('iptv/') || k.startsWith('livetv-off/') ||
      k.startsWith('pref/com.lagradost.cloudstream3_preferences/'))) {
      throw new SyncError('LOCAL_EMPTY', 'App preferences store is missing while the last synced snapshot has items from it')
    }
  }
}

/**
 * Keys that exist in the local profile but could not be exported are restored
 * from base (else remote) before merging, so this device never deletes them.
 */
function fillUnknownKeys(local, unknownKeys, base, remoteSnap) {
  if (unknownKeys.length === 0) return { snapshot: local, missing: [] }
  const items = { ...local.items }
  const files = { ...local.files }
  const missing = []
  for (const key of unknownKeys) {
    if (Object.hasOwn(items, key)) continue
    let source = null
    if (base && Object.hasOwn(base.items, key)) source = base
    else if (remoteSnap && Object.hasOwn(remoteSnap.items, key)) source = remoteSnap
    if (!source) {
      missing.push(key)
      continue
    }
    const value = JSON.parse(JSON.stringify(source.items[key]))
    items[key] = value
    for (const sha of itemBlobRefs(key, value)) {
      if (Object.hasOwn(source.files, sha)) files[sha] = source.files[sha]
    }
  }
  return { snapshot: { format: FORMAT, items, files }, missing }
}

export async function syncProfile({
  client, profileId, profileKey, stateDir, exportLocal, readBlob, applyLocal,
  allowMassDelete = false, validate = undefined, hooks = {},
} = {}) {
  if (!client || typeof client.getRev !== 'function' || typeof client.getSnapshot !== 'function' ||
      typeof client.putSnapshot !== 'function' || typeof client.headBlob !== 'function' ||
      typeof client.getBlob !== 'function' || typeof client.putBlob !== 'function') {
    throw new SyncError('BAD_ARGS', 'A client from createClient is required')
  }
  checkProfileId(profileId)
  const keyBuf = normalizeProfileKey(profileKey)
  if (typeof stateDir !== 'string' || stateDir.length === 0) throw new SyncError('BAD_ARGS', 'stateDir is required')
  if (typeof exportLocal !== 'function' || typeof readBlob !== 'function' || typeof applyLocal !== 'function') {
    throw new SyncError('BAD_ARGS', 'exportLocal, readBlob and applyLocal callbacks are required')
  }
  if (validate != null && typeof validate !== 'function') {
    throw new SyncError('BAD_ARGS', 'validate must be a function when provided')
  }
  const hook = async (name, info) => {
    if (typeof hooks[name] === 'function') await hooks[name](info)
  }

  const state = loadState(stateDir, profileId, keyBuf)
  const ctx = {
    everSynced: Boolean(state && state.lastRev > 0),
    seenRev: state ? state.lastRev : 0,
    seenSnapshot: state ? stateSeenSnapshot(state) : null,
  }

  let local
  try {
    local = await exportLocal()
  } catch (e) {
    if (e instanceof SyncError) throw e
    throw new SyncError('EXPORT_FAILED', 'Could not export the local profile')
  }
  checkSnapshotShape(local, 'local snapshot')
  if (local.unknown !== undefined && !Array.isArray(local.unknown)) {
    throw new SyncError('SNAPSHOT_INVALID', 'local snapshot unknown must be an array')
  }
  const unknownKeys = (local.unknown ?? []).filter((k) => typeof k === 'string')
  const storesPresent = local.storesPresent
  const base = state ? state.base : null
  checkLocalEmpty(local, base, storesPresent, allowMassDelete, unknownKeys)

  let remote = await fetchRemote(client, profileId, keyBuf, ctx, validate)

  let merged = null
  let conflicts = []
  let localNeedsApply = false
  let remoteNeedsUpdate = false
  let missingUnknown = []
  let rev = remote.rev

  for (let retry = 0; retry <= MAX_CAS_RETRIES; retry++) {
    const remoteSnap = remote.snapshot ?? emptySnapshot()
    const filled = fillUnknownKeys(local, unknownKeys, base, remote.snapshot ?? null)
    const mergeLocal = filled.snapshot
    missingUnknown = filled.missing
    const result = merge({ base, local: mergeLocal, remote: remoteSnap })
    guardDeletions(result, { local: mergeLocal, remote: remoteSnap, allow: Boolean(allowMassDelete) })
    // Validate before any blob or snapshot upload (and before applying).
    await runValidate(validate, result.merged, 'merged')
    merged = result.merged
    conflicts = result.conflicts
    // Compare against the exported local snapshot: a filled unknown key must
    // still trigger applyLocal so the missing file is restored.
    const localChanged = !snapshotsEqual(merged, local)
    const remoteChanged = !snapshotsEqual(merged, remoteSnap) || (!state && remote.rev === 0)

    if (!remoteChanged) {
      localNeedsApply = localChanged
      remoteNeedsUpdate = false
      rev = remote.rev
      if (conflicts.length > 0) writeConflicts(stateDir, profileId, keyBuf, rev, conflicts)
      break
    }

    await uploadBlobs(merged, client, profileId, keyBuf, readBlob)
    await hook('afterBlobUpload', { attempt: retry + 1, rev: remote.rev })

    const envelope = encryptSnapshot(keyBuf, profileId, remote.rev, merged)
    let putResult
    try {
      putResult = await client.putSnapshot(profileId, remote.rev, envelope)
    } catch (e) {
      if (e instanceof SyncError && e.code === 'CONFLICT') {
        if (retry === MAX_CAS_RETRIES) {
          throw new SyncError('CONFLICT', 'Too many concurrent updates to this profile')
        }
        remote = await fetchRemote(client, profileId, keyBuf, ctx, validate)
        continue
      }
      throw e
    }
    if (!putResult || putResult.rev !== remote.rev + 1) {
      throw new SyncError('SERVER_ERROR', 'Server returned an unexpected revision after push')
    }
    rev = putResult.rev
    remoteNeedsUpdate = true
    localNeedsApply = localChanged
    if (conflicts.length > 0) writeConflicts(stateDir, profileId, keyBuf, rev, conflicts)
    await hook('afterPush', { rev })
    break
  }

  if (localNeedsApply) {
    // Persist hook-owned intent (for example a durable HAS_DONE_SETUP retry
    // marker) before local data changes and before the applied-base pending
    // state checkpoint, so a crash between apply and checkpoint cannot lose it.
    await hook('beforeApplyLocal', { rev, snapshot: merged })
    const getBlob = async (sha) => {
      if (typeof sha !== 'string' || !Object.hasOwn(merged.files, sha)) {
        throw new SyncError('BLOB_MISSING', 'Blob is not part of the merged snapshot')
      }
      let localData = null
      try { localData = await readBlob(sha) } catch { localData = null }
      if (localData !== null && localData !== undefined) {
        const buf = Buffer.isBuffer(localData) ? localData : Buffer.from(localData)
        if (sha256Hex(buf) !== sha) throw new SyncError('BLOB_CORRUPT', 'Local blob does not match its hash')
        return buf
      }
      const envelope = await client.getBlob(profileId, blobName(keyBuf, sha))
      return decryptBlob(keyBuf, profileId, sha, envelope)
    }
    try {
      await applyLocal(merged, getBlob)
    } catch (e) {
      if (e instanceof SyncError) throw e
      throw new SyncError('APPLY_FAILED', 'Could not apply the merged snapshot locally')
    }
    // Local data now equals merged at rev; remember that applied base before any
    // crash point, so the next run never mistakes applied remote changes for edits.
    writePendingState(stateDir, profileId, keyBuf, { v: 1, profileId, lastRev: rev, base: merged })
  }

  await hook('beforeSaveBase', { rev })

  // A live push advances lastRev while its per-key live base can still differ
  // from the remote snapshot (remote-only changes are not applied locally).
  // When a cold sync converges at that same revision, save the merged base
  // whenever it differs from the stored live base; otherwise a later local
  // revert to the stale base value would look unchanged and be overwritten.
  const storedBaseDiffers = state != null && !snapshotsEqual(state.base, merged)
  const mustSave = !state || state.fromPending || remoteNeedsUpdate || localNeedsApply ||
    state.lastRev !== rev || storedBaseDiffers
  if (mustSave) {
    saveState(stateDir, profileId, keyBuf, { v: 1, profileId, lastRev: rev, base: merged })
  }

  const status = remoteNeedsUpdate && localNeedsApply ? 'merged'
    : remoteNeedsUpdate ? 'pushed'
      : localNeedsApply ? 'pulled' : 'unchanged'
  const out = { status, rev, conflicts }
  if (missingUnknown.length > 0) {
    out.unknown = missingUnknown
    Object.defineProperty(out, 'warnings', { value: missingUnknown, enumerable: false })
  }
  return out
}

// ---------------------------------------------------------------- live push (history only)

/**
 * Snapshot for a live round: start from the base snapshot and replace only the
 * history items with the live local ones; every non-history item and the file
 * list stay exactly as in base.
 */
export function composeLiveLocal(base, history) {
  checkSnapshotShape(base, 'base snapshot')
  checkSnapshotShape(history, 'history snapshot')
  if (!isObject(history.items) || Object.keys(history.files).length !== 0) {
    throw new SyncError('SNAPSHOT_INVALID', 'Live history snapshot is malformed')
  }
  const items = {}
  for (const key of Object.keys(base.items)) {
    if (!isHistoryItemKey(key)) items[key] = JSON.parse(JSON.stringify(base.items[key]))
  }
  for (const key of Object.keys(history.items)) {
    if (!isHistoryItemKey(key)) throw new SyncError('SNAPSHOT_INVALID', 'Live history contains a non-history item')
    items[key] = JSON.parse(JSON.stringify(history.items[key]))
  }
  const sortedItems = {}
  for (const key of Object.keys(items).sort()) sortedItems[key] = items[key]
  const files = {}
  for (const sha of Object.keys(base.files).sort()) files[sha] = base.files[sha]
  return { format: FORMAT, items: sortedItems, files }
}

/**
 * New base after a live round, per key: merged[k] === liveLocal[k] (including
 * both absent) takes the live value, otherwise the old base value is kept.
 * Files list exactly the blobs referenced by the resulting items (from base).
 */
function liveBaseFromMerge(base, liveLocal, merged) {
  const keys = new Set([
    ...Object.keys(base.items), ...Object.keys(liveLocal.items), ...Object.keys(merged.items),
  ])
  const items = {}
  for (const key of [...keys].sort()) {
    const hasMerged = Object.hasOwn(merged.items, key)
    const hasLive = Object.hasOwn(liveLocal.items, key)
    const same = hasMerged === hasLive &&
      (!hasMerged || canonicalJson(merged.items[key]) === canonicalJson(liveLocal.items[key]))
    const source = same ? liveLocal.items : base.items
    if (Object.hasOwn(source, key)) items[key] = JSON.parse(JSON.stringify(source[key]))
  }
  const files = {}
  for (const key of Object.keys(items)) {
    for (const sha of itemBlobRefs(key, items[key])) {
      if (!Object.hasOwn(base.files, sha)) throw new SyncError('BAD_STATE', 'Live base references a missing blob')
      files[sha] = base.files[sha]
    }
  }
  const sortedFiles = {}
  for (const sha of Object.keys(files).sort()) sortedFiles[sha] = files[sha]
  return { format: FORMAT, items, files: sortedFiles }
}

function saveLiveState(stateDir, profileId, keyBuf, state) {
  checkSnapshotShape(state.base, 'live base snapshot')
  checkSnapshotShape(state.seen, 'live seen snapshot')
  const bytes = encryptState(keyBuf, profileId, state)
  writeFileAtomicSync(stateFilePath(stateDir, profileId), bytes, 0o600)
  clearPendingState(stateDir, profileId)
}

function saveLiveStateIfChanged(stateDir, profileId, keyBuf, oldState, nextState) {
  const oldSeen = stateSeenSnapshot(oldState)
  if (!oldState.fromPending &&
      oldState.lastRev === nextState.lastRev &&
      snapshotsEqual(oldState.base, nextState.base) &&
      snapshotsEqual(oldSeen, nextState.seen)) {
    return false
  }
  saveLiveState(stateDir, profileId, keyBuf, nextState)
  return true
}

/**
 * Live upload while the app is open: fetch remote, three-way merge(base,
 * liveLocal, remote), validate, guard deletions, compare-and-swap push with
 * bounded retries. Never calls applyLocal and never uploads blobs. The new base
 * is computed per key and stored together with the revision and the remote
 * snapshot seen at that revision, so syncProfile's rollback/reset checks and
 * next full sync stay correct even when remote-only changes were not applied.
 */
export async function pushLive({
  client, profileId, profileKey, stateDir, liveLocal, validate = undefined,
  allowMassDelete = false, hooks = {},
} = {}) {
  if (!client || typeof client.getRev !== 'function' || typeof client.getSnapshot !== 'function' ||
      typeof client.putSnapshot !== 'function' || typeof client.headBlob !== 'function' ||
      typeof client.getBlob !== 'function' || typeof client.putBlob !== 'function') {
    throw new SyncError('BAD_ARGS', 'A client from createClient is required')
  }
  checkProfileId(profileId)
  const keyBuf = normalizeProfileKey(profileKey)
  if (typeof stateDir !== 'string' || stateDir.length === 0) throw new SyncError('BAD_ARGS', 'stateDir is required')
  if (validate != null && typeof validate !== 'function') {
    throw new SyncError('BAD_ARGS', 'validate must be a function when provided')
  }
  checkSnapshotShape(liveLocal, 'live snapshot')
  const hook = async (name, info) => {
    if (typeof hooks[name] === 'function') await hooks[name](info)
  }
  const state = loadState(stateDir, profileId, keyBuf)
  if (!state) throw new SyncError('NO_BASE', 'There is no synced base for a live push')
  const ctx = {
    everSynced: Boolean(state.lastRev > 0),
    seenRev: state.lastRev,
    seenSnapshot: stateSeenSnapshot(state),
  }
  const base = state.base
  let remote = await fetchRemote(client, profileId, keyBuf, ctx, validate)

  for (let retry = 0; retry <= MAX_CAS_RETRIES; retry++) {
    const remoteSnap = remote.snapshot ?? emptySnapshot()
    const result = merge({ base, local: liveLocal, remote: remoteSnap })
    guardDeletions(result, { local: liveLocal, remote: remoteSnap, allow: Boolean(allowMassDelete) })
    await runValidate(validate, result.merged, 'merged')
    const merged = result.merged
    const basePrime = liveBaseFromMerge(base, liveLocal, merged)
    await runValidate(validate, basePrime, 'live base')

    if (snapshotsEqual(merged, remoteSnap)) {
      const nextState = { v: 1, profileId, lastRev: remote.rev, base: basePrime, seen: remoteSnap }
      await hook('beforeLiveSaveBase', { rev: remote.rev, pushed: false })
      saveLiveStateIfChanged(stateDir, profileId, keyBuf, state, nextState)
      return { status: 'unchanged', rev: remote.rev, conflicts: result.conflicts, pushed: false }
    }

    const envelope = encryptSnapshot(keyBuf, profileId, remote.rev, merged)
    let putResult
    try {
      putResult = await client.putSnapshot(profileId, remote.rev, envelope)
    } catch (e) {
      if (e instanceof SyncError && e.code === 'CONFLICT') {
        if (retry === MAX_CAS_RETRIES) {
          throw new SyncError('CONFLICT', 'Too many concurrent updates to this profile')
        }
        remote = await fetchRemote(client, profileId, keyBuf, ctx, validate)
        continue
      }
      throw e
    }
    if (!putResult || putResult.rev !== remote.rev + 1) {
      throw new SyncError('SERVER_ERROR', 'Server returned an unexpected revision after push')
    }
    const rev = putResult.rev
    await hook('afterLivePush', { rev, attempt: retry + 1 })
    const nextState = { v: 1, profileId, lastRev: rev, base: basePrime, seen: merged }
    await hook('beforeLiveSaveBase', { rev, pushed: true })
    saveLiveStateIfChanged(stateDir, profileId, keyBuf, state, nextState)
    return { status: 'pushed', rev, conflicts: result.conflicts, pushed: true }
  }
  throw new SyncError('CONFLICT', 'Too many concurrent updates to this profile')
}

export { decryptConflicts }
