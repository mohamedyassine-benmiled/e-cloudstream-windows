export const FORMAT = 1

export const ID_RE = /^[A-Za-z0-9][A-Za-z0-9_-]{2,63}$/

/**
 * Environment prefixes. The current name is read first; the legacy EIMON_SYNC_
 * name is still read so existing .env files, scripts and installs keep working.
 */
export const ENV_PREFIX = 'E_CLOUDSTREAM_SYNC_'
export const LEGACY_ENV_PREFIX = 'EIMON_SYNC_'

/**
 * Value of setting `name` (the part after the prefix): E_CLOUDSTREAM_SYNC_<name>
 * if set, else EIMON_SYNC_<name>. An empty value counts as unset.
 */
export function readSetting(env, name) {
  for (const prefix of [ENV_PREFIX, LEGACY_ENV_PREFIX]) {
    const value = env?.[prefix + name]
    if (value !== undefined && value !== null && value !== '') return value
  }
  return undefined
}

export class SyncError extends Error {
  constructor(code, message = code, details = undefined) {
    super(message)
    this.name = 'SyncError'
    this.code = code
    this.details = details
  }
}

/** JSON with sorted object keys and no whitespace, so equal content gives equal text. */
export function canonicalJson(value) {
  return JSON.stringify(sorted(value))
}

function sorted(value) {
  if (Array.isArray(value)) return value.map(sorted)
  if (value === null || typeof value !== 'object') return value
  // No prototype: a key named "__proto__" must stay an ordinary key.
  const out = Object.create(null)
  for (const key of Object.keys(value).sort()) out[key] = sorted(value[key])
  return out
}

export function parsePairing(str) {
  const m = /^eimonsync:\/\/pair\/([A-Za-z0-9_-]+)$/.exec(String(str ?? '').trim())
  if (!m) throw new SyncError('BAD_PAIRING', 'Not an E-Cloudstream Sync pairing string')
  let obj
  try { obj = JSON.parse(Buffer.from(m[1], 'base64url').toString('utf8')) } catch {
    throw new SyncError('BAD_PAIRING', 'Pairing string is malformed')
  }
  if (!obj || obj.v !== 1 || typeof obj.url !== 'string' || typeof obj.cert !== 'string' ||
      typeof obj.deviceId !== 'string' || typeof obj.token !== 'string') {
    throw new SyncError('BAD_PAIRING', 'Pairing string is incomplete')
  }
  return { url: obj.url, cert: obj.cert, deviceId: obj.deviceId, token: obj.token }
}
