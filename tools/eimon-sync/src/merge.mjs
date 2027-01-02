import { FORMAT, SyncError, canonicalJson } from './types.mjs'

// Item key layout in the app (DataStoreHelper.kt, DataStore.kt):
//   pref/rebuild_preference/0/result_resume_watching_2/<parentId>  -> {t:'string', v:'{"parentId":..,"episodeId":..,"updateTime":..}'}
//   pref/rebuild_preference/0/video_pos_dur/<episodeId>            -> {t:'string', v:'{"position":..,"duration":..}'}
//   pref/rebuild_preference/0/video_watch_state/<episodeId>        -> watched state
//   pref/rebuild_preference/0/result_season|result_episode|result_dub/<titleId> -> selection
//   pref/rebuild_preference/download_header_cache/<parentId>       -> header of the title's resume entry
//     (DataStore.setKey(DOWNLOAD_HEADER_CACHE, id, ...) is not account-prefixed; the
//      account-prefixed spelling is accepted too in case an exporter normalizes it)
const RESUME = 'result_resume_watching_2'
const POSITION = 'video_pos_dur'
const WATCHED = 'video_watch_state'
const HEADER = 'download_header_cache'
const SELECTION = new Set(['result_season', 'result_episode', 'result_dub'])
const KNOWN_FOLDERS = new Set([
  RESUME, POSITION, WATCHED, HEADER, ...SELECTION,
  'result_watch_state', 'result_watch_state_data',
  'result_favorites_state_data', 'result_subscribed_state_data',
])

const MIN_MASS_DELETE = 25
const HASH_RE = /^[0-9a-f]{64}$/

function isObject(v) {
  return v !== null && typeof v === 'object' && !Array.isArray(v)
}

function parsePrefKey(key) {
  if (typeof key !== 'string' || !key.startsWith('pref/')) return null
  const parts = key.split('/')
  if (!parts[1]) return null
  if (parts.length === 5 && parts[2] === '0' && parts[4] && KNOWN_FOLDERS.has(parts[3])) {
    return { folder: parts[3], id: parts[4] }
  }
  if (parts.length === 4 && parts[2] === HEADER && parts[3]) {
    return { folder: HEADER, id: parts[3] }
  }
  return null
}

// livetv-off/<tail>/<encoded api name>; the tail itself may contain slashes.
function parseLiveTvOffKey(key) {
  if (typeof key !== 'string' || !key.startsWith('livetv-off/')) return null
  const rest = key.slice('livetv-off/'.length)
  const slash = rest.lastIndexOf('/')
  if (slash <= 0 || slash === rest.length - 1) return { tail: null }
  return { tail: rest.slice(0, slash) }
}

function validateSnapshot(s, label) {
  if (!isObject(s)) throw new SyncError('SNAPSHOT_INVALID', `${label} snapshot is not an object`)
  if (s.format !== FORMAT) {
    throw new SyncError('FORMAT', `${label} snapshot has an unsupported format`, { expected: FORMAT })
  }
  if (!isObject(s.items) || !isObject(s.files)) {
    throw new SyncError('SNAPSHOT_INVALID', `${label} snapshot is malformed`)
  }
  for (const value of Object.values(s.items)) {
    if (value === undefined || canonicalJson(value) === undefined) {
      throw new SyncError('SNAPSHOT_INVALID', `${label} snapshot has a non-JSON item`)
    }
  }
  for (const [sha, len] of Object.entries(s.files)) {
    if (!HASH_RE.test(sha) || !Number.isSafeInteger(len) || len < 0) {
      throw new SyncError('SNAPSHOT_INVALID', `${label} snapshot has an invalid file entry`)
    }
  }
  return s
}

/** Blob hashes referenced by one item: a plugin's sha256 or a local playlist's fileSha256. */
export function itemBlobRefs(key, value) {
  if (typeof key !== 'string') return []
  if (key.startsWith('plugin/')) {
    const sha = isObject(value) ? value.sha256 : undefined
    if (typeof sha !== 'string' || !HASH_RE.test(sha)) {
      throw new SyncError('SNAPSHOT_INVALID', 'Plugin item has no valid sha256')
    }
    return [sha]
  }
  if (key.startsWith('iptv/')) {
    if (!isObject(value) || !Object.hasOwn(value, 'fileSha256') || value.fileSha256 === undefined) return []
    const sha = value.fileSha256
    if (typeof sha !== 'string' || !HASH_RE.test(sha)) {
      throw new SyncError('SNAPSHOT_INVALID', 'Playlist item has an invalid fileSha256')
    }
    return [sha]
  }
  return []
}

function canonMap(items) {
  const out = new Map()
  for (const [k, v] of Object.entries(items)) out.set(k, canonicalJson(v))
  return out
}

/** The resume JSON sits in a pref wrapper as JSON text; parse it defensively. */
function prefPayload(value) {
  if (!isObject(value)) return null
  let raw = value.v
  if (typeof raw === 'string') {
    try { raw = JSON.parse(raw) } catch { return null }
  }
  return isObject(raw) ? raw : null
}

function resumeTime(value) {
  const obj = prefPayload(value)
  if (!obj) return -Infinity
  const t = typeof obj.updateTime === 'number' ? obj.updateTime : Number(obj.updateTime)
  return Number.isFinite(t) ? t : -Infinity
}

function idString(v) {
  if (typeof v === 'number' && Number.isFinite(v)) return String(v)
  if (typeof v === 'string' && v.length > 0) return v
  return null
}

/** Newest resume updateTime per title and per episode in one snapshot. */
function resumeIndex(snapshot) {
  const byTitle = new Map()
  const byEpisode = new Map()
  if (!snapshot) return { byTitle, byEpisode }
  for (const [key, value] of Object.entries(snapshot.items)) {
    const ctx = parsePrefKey(key)
    if (!ctx || ctx.folder !== RESUME) continue
    const t = resumeTime(value)
    const bump = (map, id) => {
      if (id !== null && t > (map.get(id) ?? -Infinity)) map.set(id, t)
    }
    bump(byTitle, ctx.id)
    const obj = prefPayload(value)
    if (obj) {
      bump(byTitle, idString(obj.parentId))
      bump(byEpisode, idString(obj.episodeId))
    }
  }
  return { byTitle, byEpisode }
}

function linkedSide(key, localValue, remoteValue, localResumes, remoteResumes) {
  const ctx = parsePrefKey(key)
  if (!ctx) return 'remote'
  if (ctx.folder === RESUME) {
    return resumeTime(localValue) > resumeTime(remoteValue) ? 'local' : 'remote'
  }
  if (ctx.folder === POSITION || ctx.folder === WATCHED) {
    const l = localResumes.byEpisode.get(ctx.id) ?? -Infinity
    const r = remoteResumes.byEpisode.get(ctx.id) ?? -Infinity
    return l > r ? 'local' : 'remote'
  }
  if (SELECTION.has(ctx.folder)) {
    const l = localResumes.byTitle.get(ctx.id) ?? -Infinity
    const r = remoteResumes.byTitle.get(ctx.id) ?? -Infinity
    return l > r ? 'local' : 'remote'
  }
  return 'remote'
}

export function merge({ base = null, local, remote } = {}) {
  validateSnapshot(local, 'local')
  validateSnapshot(remote, 'remote')
  if (base !== null) validateSnapshot(base, 'base')

  const lItems = local.items
  const rItems = remote.items
  const bItems = base ? base.items : Object.create(null)
  const lCanon = canonMap(lItems)
  const rCanon = canonMap(rItems)
  const bCanon = base ? canonMap(bItems) : new Map()
  const localResumes = resumeIndex(local)
  const remoteResumes = resumeIndex(remote)

  const has = (obj, key) => Object.hasOwn(obj, key)
  const state = (canon, items, key) => {
    if (!has(bItems, key)) return has(items, key) ? 'add' : 'same'
    if (!has(items, key)) return 'del'
    return canon.get(key) === bCanon.get(key) ? 'same' : 'edit'
  }

  const keys = [...new Set([...Object.keys(bItems), ...Object.keys(lItems), ...Object.keys(rItems)])].sort()

  const mergedItems = Object.create(null)
  const conflicts = []
  const resumeOrigin = new Map() // titleId -> 'local' | 'remote' | 'both'
  const mergedResumeTitles = new Set()

  for (const key of keys) {
    const ctx = parsePrefKey(key)
    if (ctx && ctx.folder === HEADER) continue // handled below, after resume entries are known

    const changedL = state(lCanon, lItems, key) !== 'same'
    const changedR = state(rCanon, rItems, key) !== 'same'
    const inL = has(lItems, key)
    const inR = has(rItems, key)
    let origin = null // resume provenance when both sides hold the same resume

    if (!changedL && !changedR) {
      if (inL) mergedItems[key] = lItems[key]
      origin = 'both'
    } else if (changedL && !changedR) {
      if (inL) { mergedItems[key] = lItems[key]; origin = 'local' }
    } else if (!changedL && changedR) {
      if (inR) { mergedItems[key] = rItems[key]; origin = 'remote' }
    } else if (inL && inR && lCanon.get(key) === rCanon.get(key)) {
      mergedItems[key] = lItems[key] // same change on both sides
      origin = 'both'
    } else if (!inL && !inR) {
      // both deleted: no conflict
    } else if (inL && !inR) {
      mergedItems[key] = lItems[key] // an edit beats a deletion
      conflicts.push({ key, kept: 'local', discarded: null })
      origin = 'local'
    } else if (!inL && inR) {
      mergedItems[key] = rItems[key]
      conflicts.push({ key, kept: 'remote', discarded: null })
      origin = 'remote'
    } else {
      const side = linkedSide(key, lItems[key], rItems[key], localResumes, remoteResumes)
      const kept = side === 'local' ? 'local' : 'remote'
      mergedItems[key] = kept === 'local' ? lItems[key] : rItems[key]
      conflicts.push({ key, kept, discarded: kept === 'local' ? rItems[key] : lItems[key] })
      origin = kept
    }

    if (ctx && ctx.folder === RESUME && has(mergedItems, key)) {
      mergedResumeTitles.add(ctx.id)
      resumeOrigin.set(ctx.id, origin ?? 'both')
    }
  }

  // Headers follow the merged resume entry of their title; a header without a
  // merged resume entry is never produced (even when it was an orphan everywhere).
  for (const key of keys) {
    const ctx = parsePrefKey(key)
    if (!ctx || ctx.folder !== HEADER) continue
    if (!mergedResumeTitles.has(ctx.id)) continue
    const inL = has(lItems, key)
    const inR = has(rItems, key)
    const hChangedL = state(lCanon, lItems, key) !== 'same'
    const hChangedR = state(rCanon, rItems, key) !== 'same'
    const origin = resumeOrigin.get(ctx.id) ?? 'both'
    const differ = inL && inR && lCanon.get(key) !== rCanon.get(key)
    let side = null
    if (origin === 'local') {
      side = inL ? 'local' : inR ? 'remote' : null
    } else if (origin === 'remote') {
      side = inR ? 'remote' : inL ? 'local' : null
    } else if (inL && inR) {
      if (!differ) side = 'local'
      else if (hChangedL && !hChangedR) side = 'local'
      else if (hChangedR && !hChangedL) side = 'remote'
      else side = 'remote'
    } else if (inL) {
      side = 'local'
    } else if (inR) {
      side = 'remote'
    }
    if (side === null) continue
    mergedItems[key] = side === 'local' ? lItems[key] : rItems[key]
    // Only a header edited on the losing side (relative to base) is a discarded edit.
    const losingChanged = side === 'local' ? hChangedR : hChangedL
    const bothChanged = origin !== 'local' && origin !== 'remote' && hChangedL && hChangedR
    const isConflict = differ && (origin === 'local' || origin === 'remote' ? losingChanged : bothChanged)
    if (isConflict) {
      conflicts.push({
        key,
        kept: side,
        discarded: side === 'local' ? rItems[key] : lItems[key],
      })
    }
  }

  // A livetv-off toggle never survives without its plugin in the merged result.
  const prunedToggles = new Set()
  for (const key of Object.keys(mergedItems)) {
    const info = parseLiveTvOffKey(key)
    if (!info) continue
    if (info.tail !== null && has(mergedItems, `plugin/${info.tail}`)) continue
    delete mergedItems[key]
    prunedToggles.add(key)
  }
  if (prunedToggles.size > 0) {
    for (let i = conflicts.length - 1; i >= 0; i--) {
      if (prunedToggles.has(conflicts[i].key)) conflicts.splice(i, 1)
    }
  }

  // merged.files lists exactly the blobs referenced by merged plugins and playlists.
  const files = Object.create(null)
  for (const [key, value] of Object.entries(mergedItems)) {
    for (const sha of itemBlobRefs(key, value)) {
      const sizes = [local.files[sha], remote.files[sha], base?.files[sha]].filter((v) => v !== undefined)
      if (sizes.length === 0) {
        throw new SyncError('BLOB_MISSING', 'Item blob is not listed in any snapshot')
      }
      if (!sizes.every((v) => v === sizes[0])) {
        throw new SyncError('BLOB_MISMATCH', 'Item blob size differs between snapshots')
      }
      files[sha] = sizes[0]
    }
  }

  // Removing a header, or a livetv-off toggle whose plugin is not in the merged
  // result, is never counted as a mass deletion.
  const isHeaderKey = (key) => parsePrefKey(key)?.folder === HEADER
  const orphanedToggle = (key) => {
    const info = parseLiveTvOffKey(key)
    if (!info) return false
    return info.tail === null || !has(mergedItems, `plugin/${info.tail}`)
  }
  const loses = (items) => {
    let n = 0
    for (const key of Object.keys(items)) {
      if (has(mergedItems, key) || isHeaderKey(key) || orphanedToggle(key)) continue
      n++
    }
    return n
  }
  const deletions = { local: loses(lItems), remote: loses(rItems) }

  const merged = {
    format: FORMAT,
    items: Object.fromEntries(Object.entries(mergedItems)),
    files: Object.fromEntries(Object.entries(files)),
  }
  const mergedText = canonicalJson(merged)
  const changedLocal = mergedText !== canonicalJson({ format: FORMAT, items: lItems, files: local.files })
  const changedRemote = mergedText !== canonicalJson({ format: FORMAT, items: rItems, files: remote.files })

  return { merged, changedLocal, changedRemote, conflicts, deletions }
}

const losesTooMuch = (lost, total) =>
  lost >= MIN_MASS_DELETE && lost * 5 >= total * 2 // 40%, exact integer comparison

export function guardDeletions(result, { local, remote, allow = false } = {}) {
  if (!result || !result.deletions || !local || !remote) {
    throw new SyncError('SNAPSHOT_INVALID', 'guardDeletions needs a merge result and both snapshots')
  }
  const mergedItems = result.merged.items
  const ignored = (key) => {
    if (parsePrefKey(key)?.folder === HEADER) return true
    const info = parseLiveTvOffKey(key)
    if (!info) return false
    return info.tail === null || !Object.hasOwn(mergedItems, `plugin/${info.tail}`)
  }
  const countable = (items) => Object.keys(items).filter((k) => !ignored(k)).length
  const counts = {
    local: { lost: result.deletions.local, total: countable(local.items) },
    remote: { lost: result.deletions.remote, total: countable(remote.items) },
  }
  if (!allow && (losesTooMuch(counts.local.lost, counts.local.total) ||
                 losesTooMuch(counts.remote.lost, counts.remote.total))) {
    throw new SyncError('MASS_DELETE', 'Merge would delete too many items', counts)
  }
  return result
}
