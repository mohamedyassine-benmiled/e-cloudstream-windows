import {
  createCipheriv, createDecipheriv, createHash, createHmac, hkdfSync, randomBytes, timingSafeEqual,
} from 'node:crypto'
import { gunzipSync, gzipSync } from 'node:zlib'
import { FORMAT, SyncError, canonicalJson } from './types.mjs'

export const MAX_SNAPSHOT_BODY = 32 * 1024 * 1024
export const MAX_BLOB_BODY = 64 * 1024 * 1024
export const MAX_SNAPSHOT_PLAIN = 64 * 1024 * 1024
export const MAX_BLOB_PLAIN = 64 * 1024 * 1024

const PROFILE_KEY_BYTES = 32
const NONCE_BYTES = 12
const TAG_BYTES = 16
const HKDF_SALT = Buffer.from('eimon-sync/v1')
const KIND_SNAPSHOT = 1
const KIND_BLOB = 2
const KIND_STATE = 3
const KIND_CONFLICTS = 4
const HASH_RE = /^[0-9a-f]{64}$/
const ID_RE = /^[A-Za-z0-9][A-Za-z0-9_-]{2,63}$/

const subkeyCache = new WeakMap()

export function generateProfileKey() {
  return randomBytes(PROFILE_KEY_BYTES)
}

export function normalizeProfileKey(key) {
  let buf = null
  if (Buffer.isBuffer(key) || key instanceof Uint8Array) buf = Buffer.from(key)
  else if (typeof key === 'string' && /^[A-Za-z0-9_-]{43}$/.test(key)) buf = Buffer.from(key, 'base64url')
  else if (typeof key === 'string' && /^[0-9a-fA-F]{64}$/.test(key)) buf = Buffer.from(key, 'hex')
  if (!buf || buf.length !== PROFILE_KEY_BYTES) {
    throw new SyncError('BAD_KEY', 'Profile key must be 32 bytes')
  }
  return buf
}

export function checkProfileId(profileId) {
  if (typeof profileId !== 'string' || !ID_RE.test(profileId)) {
    throw new SyncError('INVALID_PROFILE_ID', 'Invalid profile ID')
  }
  return profileId
}

function subkeys(keyBuf) {
  let cached = subkeyCache.get(keyBuf)
  if (!cached) {
    const derive = (info) => Buffer.from(hkdfSync('sha256', keyBuf, HKDF_SALT, Buffer.from(info), 32))
    cached = Object.freeze({
      snapshot: derive('eimon-sync/v1/snapshot'),
      blob: derive('eimon-sync/v1/blob'),
      blobName: derive('eimon-sync/v1/blob-name'),
    })
    subkeyCache.set(keyBuf, cached)
  }
  return cached
}

function aad(kind, profileId, extra = '') {
  return Buffer.from(`eimon-sync/v1|${kind}|${profileId}|${extra}`, 'utf8')
}

function seal(key, aadBuf, plaintext) {
  const nonce = randomBytes(NONCE_BYTES)
  const cipher = createCipheriv('aes-256-gcm', key, nonce, { authTagLength: TAG_BYTES })
  cipher.setAAD(aadBuf)
  const body = Buffer.concat([cipher.update(plaintext), cipher.final(), cipher.getAuthTag()])
  return Buffer.concat([nonce, body])
}

function open(key, aadBuf, envelope, offset) {
  const nonce = envelope.subarray(offset, offset + NONCE_BYTES)
  const body = envelope.subarray(offset + NONCE_BYTES)
  if (body.length < TAG_BYTES) throw new SyncError('BAD_CIPHERTEXT', 'Ciphertext is truncated')
  const decipher = createDecipheriv('aes-256-gcm', key, nonce, { authTagLength: TAG_BYTES })
  decipher.setAAD(aadBuf)
  decipher.setAuthTag(body.subarray(body.length - TAG_BYTES))
  try {
    return Buffer.concat([decipher.update(body.subarray(0, body.length - TAG_BYTES)), decipher.final()])
  } catch {
    throw new SyncError('BAD_CIPHERTEXT', 'Ciphertext could not be authenticated')
  }
}

function gunzipLimited(data, limit, tooLargeCode) {
  let out
  try {
    out = gunzipSync(data, { maxOutputLength: limit })
  } catch (e) {
    if (e && (e.code === 'ERR_BUFFER_TOO_LARGE' || e instanceof RangeError)) {
      throw new SyncError(tooLargeCode, 'Decompressed data exceeds the size limit')
    }
    throw new SyncError('BAD_CIPHERTEXT', 'Compressed payload is invalid')
  }
  if (out.length > limit) throw new SyncError(tooLargeCode, 'Decompressed data exceeds the size limit')
  return out
}

function parseJson(bytes) {
  try {
    return JSON.parse(bytes.toString('utf8'))
  } catch {
    throw new SyncError('BAD_CIPHERTEXT', 'Decrypted payload is not valid JSON')
  }
}

function checkHash(sha256) {
  if (typeof sha256 !== 'string' || !HASH_RE.test(sha256)) {
    throw new SyncError('SNAPSHOT_INVALID', 'Invalid content hash')
  }
  return sha256
}

export function checkRev(rev) {
  if (!Number.isSafeInteger(rev) || rev < 0) throw new SyncError('SNAPSHOT_INVALID', 'Invalid revision')
  return rev
}

// Snapshot envelope: [1][baseRev u64be][nonce 12][ciphertext + tag 16]
export function encryptSnapshot(profileKey, profileId, baseRev, snapshot) {
  const key = subkeys(normalizeProfileKey(profileKey))
  checkProfileId(profileId)
  checkRev(baseRev)
  if (!snapshot || typeof snapshot !== 'object' || snapshot.format !== FORMAT) {
    throw new SyncError('FORMAT', 'Unsupported snapshot format')
  }
  const plain = Buffer.from(canonicalJson(snapshot), 'utf8')
  const gz = gzipSync(plain)
  const header = Buffer.alloc(9)
  header[0] = KIND_SNAPSHOT
  header.writeBigUInt64BE(BigInt(baseRev), 1)
  const envelope = Buffer.concat([header, seal(key.snapshot, aad('snapshot', profileId, String(baseRev)), gz)])
  if (envelope.length > MAX_SNAPSHOT_BODY) {
    throw new SyncError('SNAPSHOT_TOO_LARGE', 'Encrypted snapshot exceeds the size limit')
  }
  return envelope
}

export function decryptSnapshot(profileKey, profileId, bytes) {
  const key = subkeys(normalizeProfileKey(profileKey))
  checkProfileId(profileId)
  if (!Buffer.isBuffer(bytes)) bytes = Buffer.from(bytes ?? [])
  if (bytes.length < 1 + 8 + NONCE_BYTES + TAG_BYTES || bytes[0] !== KIND_SNAPSHOT) {
    throw new SyncError('BAD_CIPHERTEXT', 'Not a snapshot envelope')
  }
  const bigRev = bytes.readBigUInt64BE(1)
  if (bigRev > BigInt(Number.MAX_SAFE_INTEGER)) throw new SyncError('BAD_CIPHERTEXT', 'Invalid revision in envelope')
  const baseRev = Number(bigRev)
  const gz = open(key.snapshot, aad('snapshot', profileId, String(baseRev)), bytes, 9)
  const plain = gunzipLimited(gz, MAX_SNAPSHOT_PLAIN, 'SNAPSHOT_TOO_LARGE')
  const snapshot = parseJson(plain)
  if (!snapshot || typeof snapshot !== 'object' || snapshot.format !== FORMAT) {
    throw new SyncError('FORMAT', 'Decrypted snapshot has an unsupported format')
  }
  return { snapshot, baseRev }
}

// Blob envelope: [2][nonce 12][ciphertext + tag 16]; gzip before encryption.
export function encryptBlob(profileKey, profileId, sha256, data) {
  const key = subkeys(normalizeProfileKey(profileKey))
  checkProfileId(profileId)
  checkHash(sha256)
  if (!Buffer.isBuffer(data)) data = Buffer.from(data)
  const digest = createHash('sha256').update(data).digest('hex')
  if (digest !== sha256) throw new SyncError('BLOB_CORRUPT', 'Blob content does not match its hash')
  const gz = gzipSync(data)
  const envelope = Buffer.concat([
    Buffer.from([KIND_BLOB]),
    seal(key.blob, aad('blob', profileId, sha256), gz),
  ])
  if (envelope.length > MAX_BLOB_BODY) {
    throw new SyncError('BLOB_TOO_LARGE', 'Encrypted blob exceeds the size limit')
  }
  return envelope
}

export function decryptBlob(profileKey, profileId, sha256, bytes) {
  const key = subkeys(normalizeProfileKey(profileKey))
  checkProfileId(profileId)
  checkHash(sha256)
  if (!Buffer.isBuffer(bytes)) bytes = Buffer.from(bytes ?? [])
  if (bytes.length < 1 + NONCE_BYTES + TAG_BYTES || bytes[0] !== KIND_BLOB) {
    throw new SyncError('BAD_CIPHERTEXT', 'Not a blob envelope')
  }
  const gz = open(key.blob, aad('blob', profileId, sha256), bytes, 1)
  const data = gunzipLimited(gz, MAX_BLOB_PLAIN, 'BLOB_TOO_LARGE')
  const digest = createHash('sha256').update(data).digest('hex')
  if (digest !== sha256) throw new SyncError('BLOB_CORRUPT', 'Blob content does not match its hash')
  return data
}

/** Server-side blob name: HMAC-SHA256 of the raw content hash, hex. */
export function blobName(profileKey, sha256) {
  const key = subkeys(normalizeProfileKey(profileKey))
  checkHash(sha256)
  return createHmac('sha256', key.blobName).update(Buffer.from(sha256, 'hex')).digest('hex')
}

function sealJson(key, envelopeKind, aadKind, profileId, value, tooLargeCode, maxBody, maxPlain) {
  const plain = Buffer.from(canonicalJson(value), 'utf8')
  if (plain.length > maxPlain) throw new SyncError(tooLargeCode, 'Data exceeds the size limit')
  const gz = gzipSync(plain)
  const envelope = Buffer.concat([
    Buffer.from([envelopeKind]),
    seal(key.snapshot, aad(aadKind, profileId), gz),
  ])
  if (envelope.length > maxBody) throw new SyncError(tooLargeCode, 'Data exceeds the size limit')
  return envelope
}

function openJson(key, envelopeKind, aadKind, profileId, bytes, maxPlain, tooLargeCode) {
  if (!Buffer.isBuffer(bytes)) bytes = Buffer.from(bytes ?? [])
  if (bytes.length < 1 + NONCE_BYTES + TAG_BYTES || bytes[0] !== envelopeKind) {
    throw new SyncError('BAD_CIPHERTEXT', 'Unexpected envelope kind')
  }
  const gz = open(key.snapshot, aad(aadKind, profileId), bytes, 1)
  const plain = gunzipLimited(gz, maxPlain, tooLargeCode)
  return parseJson(plain)
}

export function encryptState(profileKey, profileId, state) {
  checkProfileId(profileId)
  return sealJson(subkeys(normalizeProfileKey(profileKey)), KIND_STATE, 'state', profileId, state,
    'STATE_TOO_LARGE', MAX_SNAPSHOT_BODY, MAX_SNAPSHOT_PLAIN)
}

export function decryptState(profileKey, profileId, bytes) {
  checkProfileId(profileId)
  return openJson(subkeys(normalizeProfileKey(profileKey)), KIND_STATE, 'state', profileId, bytes,
    MAX_SNAPSHOT_PLAIN, 'STATE_TOO_LARGE')
}

export function encryptConflicts(profileKey, profileId, value) {
  checkProfileId(profileId)
  return sealJson(subkeys(normalizeProfileKey(profileKey)), KIND_CONFLICTS, 'conflicts', profileId, value,
    'CONFLICTS_TOO_LARGE', MAX_SNAPSHOT_BODY, MAX_SNAPSHOT_PLAIN)
}

export function decryptConflicts(profileKey, profileId, bytes) {
  checkProfileId(profileId)
  return openJson(subkeys(normalizeProfileKey(profileKey)), KIND_CONFLICTS, 'conflicts', profileId, bytes,
    MAX_SNAPSHOT_PLAIN, 'CONFLICTS_TOO_LARGE')
}

export function sha256Hex(data) {
  return createHash('sha256').update(data).digest('hex')
}

export function constantTimeEqual(a, b) {
  const ba = Buffer.isBuffer(a) ? a : Buffer.from(a)
  const bb = Buffer.isBuffer(b) ? b : Buffer.from(b)
  if (ba.length !== bb.length) return false
  return timingSafeEqual(ba, bb)
}
