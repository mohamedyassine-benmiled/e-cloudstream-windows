// Shared owner/device pairing protocol. Runs unmodified in Node and browsers:
// WebCrypto (globalThis.crypto), TextEncoder/TextDecoder and plain JavaScript
// only, with no runtime-specific imports or globals.
//
// Binary values are Uint8Array; on the wire they are base64url strings.

export class PairingError extends Error {
  constructor(code, message = code) {
    super(message)
    this.name = 'PairingError'
    this.code = code
  }
}

export const PAIR_LABEL = 'eimon-sync/pair/v1'
export const OWNER_AUTH_INFO = 'eimon-sync/owner-auth/v1'
export const OWNER_WRAP_INFO = 'eimon-sync/owner-wrap/v1'
export const RECOVERY_AUTH_INFO = 'eimon-sync/recovery-auth/v1'
export const RECOVERY_WRAP_INFO = 'eimon-sync/recovery-wrap/v1'
export const PAIR_CHECK_INFO = 'eimon-sync/pair-check/v1'
export const PAIR_BUNDLE_INFO = 'eimon-sync/pair-bundle/v1'
export const CROCKFORD_ALPHABET = '0123456789ABCDEFGHJKMNPQRSTVWXYZ'
export const PAIR_CODE_LENGTH = 8
export const RECOVERY_KEY_BYTES = 20
export const RECOVERY_KEY_CHARS = 32
export const PBKDF2_ITERATIONS = 600000
export const PROFILE_KEY_BYTES = 32
export const NONCE_BYTES = 12
export const TAG_BYTES = 16
export const P256_PUBLIC_KEY_BYTES = 65
export const CHECK_REJECT_LIMIT = 4294000000 // floor(2^32 / 1e6) * 1e6

const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { fatal: true })
const B64URL = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_'
const B64URL_LOOKUP = (() => {
  const table = new Int16Array(128).fill(-1)
  for (let i = 0; i < B64URL.length; i++) table[B64URL.charCodeAt(i)] = i
  return table
})()

// ---------------------------------------------------------------- byte helpers

export function utf8Encode(text) {
  return encoder.encode(String(text))
}

export function utf8Decode(bytes) {
  try {
    return decoder.decode(bytes)
  } catch {
    throw new PairingError('BAD_UTF8', 'Invalid UTF-8')
  }
}

export function asBytes(value, label = 'value') {
  if (value instanceof Uint8Array) return value
  if (value instanceof ArrayBuffer) return new Uint8Array(value)
  if (ArrayBuffer.isView(value)) return new Uint8Array(value.buffer, value.byteOffset, value.byteLength)
  throw new PairingError('BAD_ARGS', `${label} must be bytes`)
}

function checkLength(bytes, length, label) {
  if (bytes.length !== length) throw new PairingError('BAD_ARGS', `${label} must be ${length} bytes`)
  return bytes
}

export function randomBytes(length) {
  if (!Number.isInteger(length) || length < 0 || length > 65536) {
    throw new PairingError('BAD_ARGS', 'Invalid random byte count')
  }
  const out = new Uint8Array(length)
  const c = globalThis.crypto
  if (!c || typeof c.getRandomValues !== 'function') {
    throw new PairingError('NO_WEBCRYPTO', 'Secure random numbers are not available')
  }
  for (let off = 0; off < length; off += 65536) {
    c.getRandomValues(out.subarray(off, Math.min(length, off + 65536)))
  }
  return out
}

export function bytesToHex(bytes) {
  const b = asBytes(bytes)
  let out = ''
  for (let i = 0; i < b.length; i++) out += b[i].toString(16).padStart(2, '0')
  return out
}

export function hexToBytes(hex) {
  if (typeof hex !== 'string' || hex.length % 2 !== 0 || !/^[0-9a-fA-F]*$/.test(hex)) {
    throw new PairingError('BAD_HEX', 'Invalid hex string')
  }
  const out = new Uint8Array(hex.length / 2)
  for (let i = 0; i < out.length; i++) out[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16)
  return out
}

export function bytesToBase64url(bytes) {
  const b = asBytes(bytes)
  let out = ''
  for (let i = 0; i < b.length; i += 3) {
    const b0 = b[i]
    const b1 = i + 1 < b.length ? b[i + 1] : 0
    const b2 = i + 2 < b.length ? b[i + 2] : 0
    out += B64URL[b0 >> 2]
    out += B64URL[((b0 & 3) << 4) | (b1 >> 4)]
    if (i + 1 < b.length) out += B64URL[((b1 & 15) << 2) | (b2 >> 6)]
    if (i + 2 < b.length) out += B64URL[b2 & 63]
  }
  return out
}

export function base64urlToBytes(text) {
  if (typeof text !== 'string') throw new PairingError('BAD_BASE64URL', 'Invalid base64url string')
  const s = text
  if (!/^[A-Za-z0-9_-]*$/.test(s) || s.length % 4 === 1) {
    throw new PairingError('BAD_BASE64URL', 'Invalid base64url string')
  }
  const full = Math.floor(s.length / 4) * 4
  const out = new Uint8Array(Math.floor((s.length * 3) / 4))
  let oi = 0
  let i = 0
  for (; i < full; i += 4) {
    const n = (B64URL_LOOKUP[s.charCodeAt(i)] << 18) | (B64URL_LOOKUP[s.charCodeAt(i + 1)] << 12) |
      (B64URL_LOOKUP[s.charCodeAt(i + 2)] << 6) | B64URL_LOOKUP[s.charCodeAt(i + 3)]
    out[oi++] = (n >> 16) & 255
    out[oi++] = (n >> 8) & 255
    out[oi++] = n & 255
  }
  const rem = s.length - full
  if (rem === 2) {
    const a = B64URL_LOOKUP[s.charCodeAt(full)]
    const b = B64URL_LOOKUP[s.charCodeAt(full + 1)]
    if (a < 0 || b < 0 || (b & 15) !== 0) throw new PairingError('BAD_BASE64URL', 'Invalid base64url string')
    out[oi++] = (a << 2) | (b >> 4)
  } else if (rem === 3) {
    const a = B64URL_LOOKUP[s.charCodeAt(full)]
    const b = B64URL_LOOKUP[s.charCodeAt(full + 1)]
    const c = B64URL_LOOKUP[s.charCodeAt(full + 2)]
    if (a < 0 || b < 0 || c < 0 || (c & 3) !== 0) throw new PairingError('BAD_BASE64URL', 'Invalid base64url string')
    out[oi++] = (a << 2) | (b >> 4)
    out[oi++] = ((b & 15) << 4) | (c >> 2)
  }
  return out
}

export function equalBytes(a, b) {
  const x = asBytes(a)
  const y = asBytes(b)
  let diff = x.length ^ y.length
  const n = Math.min(x.length, y.length)
  for (let i = 0; i < n; i++) diff |= x[i] ^ y[i]
  return diff === 0
}

// ---------------------------------------------------------------- WebCrypto

function subtle() {
  const c = globalThis.crypto
  if (!c || !c.subtle) throw new PairingError('NO_WEBCRYPTO', 'WebCrypto is not available')
  return c.subtle
}

async function sha256(data) {
  const bytes = asBytes(data)
  return new Uint8Array(await subtle().digest('SHA-256', bytes))
}

async function hkdfSha256(ikm, salt, info, length = 32) {
  const ikmBytes = asBytes(ikm)
  if (ikmBytes.length === 0) throw new PairingError('BAD_ARGS', 'HKDF input is empty')
  const key = await subtle().importKey('raw', ikmBytes, 'HKDF', false, ['deriveBits'])
  const bits = await subtle().deriveBits({
    name: 'HKDF',
    hash: 'SHA-256',
    salt: salt === undefined || salt === null ? new Uint8Array(0) : asBytes(salt),
    info: utf8Encode(info),
  }, key, length * 8)
  return new Uint8Array(bits)
}

async function pbkdf2Sha256(passwordBytes, salt, iterations, length = 32) {
  const key = await subtle().importKey('raw', passwordBytes, 'PBKDF2', false, ['deriveBits'])
  const bits = await subtle().deriveBits({
    name: 'PBKDF2', hash: 'SHA-256', salt: asBytes(salt), iterations,
  }, key, length * 8)
  return new Uint8Array(bits)
}

async function aesGcmEncrypt(keyBytes, nonceBytes, aadBytes, plaintextBytes) {
  const key = await subtle().importKey('raw', checkLength(asBytes(keyBytes), 32, 'key'), 'AES-GCM', false, ['encrypt'])
  const iv = checkLength(asBytes(nonceBytes), NONCE_BYTES, 'nonce')
  const ct = await subtle().encrypt({
    name: 'AES-GCM', iv, additionalData: asBytes(aadBytes), tagLength: TAG_BYTES * 8,
  }, key, asBytes(plaintextBytes))
  return new Uint8Array(ct)
}

async function aesGcmDecrypt(keyBytes, nonceBytes, aadBytes, ciphertextBytes, errorCode = 'BAD_CIPHERTEXT') {
  const key = await subtle().importKey('raw', checkLength(asBytes(keyBytes), 32, 'key'), 'AES-GCM', false, ['decrypt'])
  const iv = checkLength(asBytes(nonceBytes), NONCE_BYTES, 'nonce')
  const ct = asBytes(ciphertextBytes)
  if (ct.length < TAG_BYTES) throw new PairingError(errorCode, 'Ciphertext could not be authenticated')
  try {
    const pt = await subtle().decrypt({
      name: 'AES-GCM', iv, additionalData: asBytes(aadBytes), tagLength: TAG_BYTES * 8,
    }, key, ct)
    return new Uint8Array(pt)
  } catch {
    throw new PairingError(errorCode, 'Ciphertext could not be authenticated')
  }
}

// ---------------------------------------------------------------- Crockford codes

function normalizeCrockford(input, chars) {
  if (typeof input !== 'string') throw new PairingError('BAD_CODE', 'Code is missing')
  const s = input.toUpperCase().replace(/[\s-]+/g, '').replace(/O/g, '0').replace(/[IL]/g, '1')
  if (s.length !== chars) throw new PairingError('BAD_CODE', 'Code has the wrong length')
  for (let i = 0; i < s.length; i++) {
    if (!CROCKFORD_ALPHABET.includes(s[i])) throw new PairingError('BAD_CODE', 'Code contains an invalid character')
  }
  return s
}

function crockfordEncode(bytes, chars) {
  const b = asBytes(bytes)
  let value = 0
  let bits = 0
  let out = ''
  for (let i = 0; i < b.length && out.length < chars; i++) {
    value = (value << 8) | b[i]
    bits += 8
    while (bits >= 5 && out.length < chars) {
      bits -= 5
      out += CROCKFORD_ALPHABET[(value >>> bits) & 31]
      value &= (1 << bits) - 1
    }
  }
  if (out.length !== chars) throw new PairingError('BAD_ARGS', 'Not enough bytes for code')
  return out
}

function crockfordDecodeNormalized(canonical) {
  const out = new Uint8Array(Math.floor((canonical.length * 5) / 8))
  let value = 0
  let bits = 0
  let oi = 0
  for (let i = 0; i < canonical.length; i++) {
    value = (value << 5) | CROCKFORD_ALPHABET.indexOf(canonical[i])
    bits += 5
    if (bits >= 8) {
      bits -= 8
      out[oi++] = (value >>> bits) & 255
      value &= (1 << bits) - 1
    }
  }
  return out
}

function group(text, size) {
  const parts = []
  for (let i = 0; i < text.length; i += size) parts.push(text.slice(i, i + size))
  return parts.join('-')
}

/** Random 8-character pairing code (canonical, no dash). */
export function generatePairCode() {
  return crockfordEncode(randomBytes(5), PAIR_CODE_LENGTH)
}

export function normalizePairCode(input) {
  return normalizeCrockford(input, PAIR_CODE_LENGTH)
}

export function formatPairCode(input) {
  return group(normalizePairCode(input), 4)
}

/** SHA-256 of "eimon-sync/pair-code/v1|<canonical code>", lowercase hex. */
export async function pairCodeHashHex(input) {
  const canonical = normalizePairCode(input)
  return bytesToHex(await sha256(utf8Encode(`eimon-sync/pair-code/v1|${canonical}`)))
}

export function generateRecoveryKey() {
  return randomBytes(RECOVERY_KEY_BYTES)
}

export function formatRecoveryKey(bytesOrText) {
  let canonical
  if (typeof bytesOrText === 'string') canonical = normalizeCrockford(bytesOrText, RECOVERY_KEY_CHARS)
  else {
    const bytes = checkLength(asBytes(bytesOrText), RECOVERY_KEY_BYTES, 'recovery key')
    canonical = crockfordEncode(bytes, RECOVERY_KEY_CHARS)
  }
  return group(canonical, 4)
}

export function parseRecoveryKey(text) {
  const canonical = normalizeCrockford(text, RECOVERY_KEY_CHARS)
  return crockfordDecodeNormalized(canonical)
}

export function normalizeRecoveryGroup(input) {
  return normalizeCrockford(input, 4)
}

export function recoveryKeyLastGroup(bytesOrText) {
  const formatted = formatRecoveryKey(bytesOrText)
  return formatted.slice(-4)
}

export function normalizeCheckNumber(input) {
  if (typeof input !== 'string' && typeof input !== 'number') {
    throw new PairingError('BAD_CHECK_NUMBER', 'Check number must be 6 digits')
  }
  const s = String(input).trim().replace(/\s+/g, '')
  if (!/^[0-9]{6}$/.test(s)) throw new PairingError('BAD_CHECK_NUMBER', 'Check number must be 6 digits')
  return s
}

// ---------------------------------------------------------------- owner password / recovery derivation

export function normalizePassword(password) {
  if (typeof password !== 'string') throw new PairingError('BAD_PASSWORD', 'Password is required')
  const normalized = password.normalize('NFKC')
  const chars = [...normalized].length
  if (chars < 12 || chars > 256) {
    throw new PairingError('BAD_PASSWORD', 'Password must be 12 to 256 characters')
  }
  return normalized
}

export async function derivePasswordMaster(password, salt) {
  const normalized = normalizePassword(password)
  const saltBytes = checkLength(asBytes(salt), 16, 'salt')
  return pbkdf2Sha256(utf8Encode(normalized), saltBytes, PBKDF2_ITERATIONS, 32)
}

export async function deriveOwnerKeysFromMaster(master) {
  const m = checkLength(asBytes(master), 32, 'master')
  return {
    authKey: await hkdfSha256(m, new Uint8Array(0), OWNER_AUTH_INFO, 32),
    wrapKey: await hkdfSha256(m, new Uint8Array(0), OWNER_WRAP_INFO, 32),
  }
}

export async function derivePasswordKeys(password, salt) {
  const master = await derivePasswordMaster(password, salt)
  const keys = await deriveOwnerKeysFromMaster(master)
  return { master, authKey: keys.authKey, wrapKey: keys.wrapKey }
}

export async function deriveRecoveryKeys(recoveryKey) {
  const key = checkLength(asBytes(recoveryKey), RECOVERY_KEY_BYTES, 'recovery key')
  return {
    authKey: await hkdfSha256(key, new Uint8Array(0), RECOVERY_AUTH_INFO, 32),
    wrapKey: await hkdfSha256(key, new Uint8Array(0), RECOVERY_WRAP_INFO, 32),
  }
}

export function generateVaultKey() {
  return randomBytes(32)
}

export function generateProfileKey() {
  return randomBytes(PROFILE_KEY_BYTES)
}

function vaultAad(purpose) {
  if (purpose !== 'password' && purpose !== 'recovery') {
    throw new PairingError('BAD_ARGS', 'Vault purpose must be password or recovery')
  }
  return utf8Encode(`eimon-sync/owner-vault/${purpose}/v1`)
}

export async function wrapVaultKey(vaultKey, wrapKey, purpose, options = {}) {
  const key = checkLength(asBytes(wrapKey), 32, 'wrap key')
  const plain = checkLength(asBytes(vaultKey), 32, 'vault key')
  const nonce = options.nonce ? checkLength(asBytes(options.nonce), NONCE_BYTES, 'nonce') : randomBytes(NONCE_BYTES)
  const ciphertext = await aesGcmEncrypt(key, nonce, vaultAad(purpose), plain)
  return { nonce, ciphertext }
}

export async function unwrapVaultKey(wrapped, wrapKey, purpose) {
  if (!wrapped || typeof wrapped !== 'object') throw new PairingError('BAD_CIPHERTEXT', 'Wrapped vault is missing')
  const key = checkLength(asBytes(wrapKey), 32, 'wrap key')
  const nonce = checkLength(asBytes(wrapped.nonce), NONCE_BYTES, 'nonce')
  const ciphertext = asBytes(wrapped.ciphertext)
  const plain = await aesGcmDecrypt(key, nonce, vaultAad(purpose), ciphertext)
  return checkLength(plain, 32, 'vault key')
}

const PROFILE_ID_RE = /^[A-Za-z0-9][A-Za-z0-9_-]{2,63}$/

function checkProfileId(profileId) {
  if (typeof profileId !== 'string' || !PROFILE_ID_RE.test(profileId)) {
    throw new PairingError('BAD_ARGS', 'Invalid profile ID')
  }
  return profileId
}

function checkPurpose(purpose) {
  if (typeof purpose !== 'string' || purpose.length === 0 || purpose.length > 64 || /[|\x00-\x1f]/.test(purpose)) {
    throw new PairingError('BAD_ARGS', 'Invalid purpose')
  }
  return purpose
}

function profileKeyAad(profileId, purpose) {
  return utf8Encode(`eimon-sync/profile-key/v1|${checkProfileId(profileId)}|${checkPurpose(purpose)}`)
}

export async function wrapProfileKey(vaultKey, profileId, profileKey, purpose = 'profile', options = {}) {
  const key = checkLength(asBytes(vaultKey), 32, 'vault key')
  const plain = checkLength(asBytes(profileKey), PROFILE_KEY_BYTES, 'profile key')
  const nonce = options.nonce ? checkLength(asBytes(options.nonce), NONCE_BYTES, 'nonce') : randomBytes(NONCE_BYTES)
  const ciphertext = await aesGcmEncrypt(key, nonce, profileKeyAad(profileId, purpose), plain)
  return { nonce, ciphertext }
}

export async function unwrapProfileKey(vaultKey, profileId, wrapped, purpose = 'profile') {
  if (!wrapped || typeof wrapped !== 'object') throw new PairingError('BAD_CIPHERTEXT', 'Wrapped profile key is missing')
  const key = checkLength(asBytes(vaultKey), 32, 'vault key')
  const nonce = checkLength(asBytes(wrapped.nonce), NONCE_BYTES, 'nonce')
  const ciphertext = asBytes(wrapped.ciphertext)
  const plain = await aesGcmDecrypt(key, nonce, profileKeyAad(profileId, purpose), ciphertext)
  return checkLength(plain, PROFILE_KEY_BYTES, 'profile key')
}

// ---------------------------------------------------------------- pairing protocol

export function encodeLengthPrefixed(parts) {
  const list = parts.map((p) => asBytes(p))
  let total = 0
  for (const p of list) {
    if (p.length > 0xffffffff) throw new PairingError('BAD_ARGS', 'Field is too large')
    total += 4 + p.length
  }
  const out = new Uint8Array(total)
  const view = new DataView(out.buffer)
  let off = 0
  for (const p of list) {
    view.setUint32(off, p.length, false)
    off += 4
    out.set(p, off)
    off += p.length
  }
  return out
}

export async function computeTranscript({ sessionId, certDer, devicePublicKey, deviceNonce, serverNonce }) {
  if (typeof sessionId !== 'string' || sessionId.length === 0 || sessionId.length > 256) {
    throw new PairingError('BAD_ARGS', 'Invalid session ID')
  }
  const cert = asBytes(certDer)
  if (cert.length === 0 || cert.length > 65536) throw new PairingError('BAD_ARGS', 'Invalid certificate DER')
  const pk = checkLength(asBytes(devicePublicKey), P256_PUBLIC_KEY_BYTES, 'device public key')
  const dn = checkLength(asBytes(deviceNonce), 32, 'device nonce')
  const sn = checkLength(asBytes(serverNonce), 32, 'server nonce')
  return sha256(encodeLengthPrefixed([
    utf8Encode(PAIR_LABEL), utf8Encode(sessionId), cert, pk, dn, sn,
  ]))
}

export async function hashDeviceToken(tokenString) {
  if (typeof tokenString !== 'string' || tokenString.length === 0 || tokenString.length > 1024) {
    throw new PairingError('BAD_ARGS', 'Invalid device token')
  }
  return sha256(utf8Encode(tokenString))
}

export async function computeCommitment({ devicePublicKey, deviceNonce, tokenHash }) {
  const pk = checkLength(asBytes(devicePublicKey), P256_PUBLIC_KEY_BYTES, 'device public key')
  const dn = checkLength(asBytes(deviceNonce), 32, 'device nonce')
  const th = checkLength(asBytes(tokenHash), 32, 'token hash')
  return sha256(encodeLengthPrefixed([utf8Encode(PAIR_LABEL), pk, dn, th]))
}

export async function computeCheckNumber(transcript) {
  const t = checkLength(asBytes(transcript), 32, 'transcript')
  for (let attempt = 0; attempt < 64; attempt++) {
    // HKDF is a prefix stream: asking for more blocks keeps the earlier bytes.
    const bytes = await hkdfSha256(t, new Uint8Array(0), PAIR_CHECK_INFO, 32 * (attempt + 1))
    const start = attempt * 32
    const view = new DataView(bytes.buffer, bytes.byteOffset + start, 32)
    for (let off = 0; off < 32; off += 4) {
      const value = view.getUint32(off, false)
      if (value < CHECK_REJECT_LIMIT) {
        return String(value % 1000000).padStart(6, '0')
      }
    }
  }
  throw new PairingError('CHECK_FAILED', 'Could not derive a check number')
}

export async function computeCheckNumberFromFields(fields) {
  return computeCheckNumber(await computeTranscript(fields))
}

// ---------------------------------------------------------------- P-256

const P256_P = 0xffffffff00000001000000000000000000000000ffffffffffffffffffffffffn
const P256_B = 0x5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604bn

function bytesToBigInt(bytes) {
  let v = 0n
  for (let i = 0; i < bytes.length; i++) v = (v << 8n) | BigInt(bytes[i])
  return v
}

export function isValidP256PublicKey(value) {
  let bytes
  try { bytes = asBytes(value) } catch { return false }
  if (bytes.length !== P256_PUBLIC_KEY_BYTES || bytes[0] !== 4) return false
  const x = bytesToBigInt(bytes.subarray(1, 33))
  const y = bytesToBigInt(bytes.subarray(33, 65))
  if (x >= P256_P || y >= P256_P) return false
  const lhs = (y * y) % P256_P
  const rhs = (((x * x) % P256_P) * x - 3n * x + P256_B) % P256_P
  return lhs === (rhs + P256_P) % P256_P
}

export function assertP256PublicKey(value) {
  if (!isValidP256PublicKey(value)) {
    throw new PairingError('BAD_PUBLIC_KEY', 'Not a valid P-256 public key')
  }
  return asBytes(value)
}

export async function generateP256KeyPair() {
  const pair = await subtle().generateKey({ name: 'ECDH', namedCurve: 'P-256' }, true, ['deriveBits'])
  const raw = new Uint8Array(await subtle().exportKey('raw', pair.publicKey))
  assertP256PublicKey(raw)
  return { privateKey: pair.privateKey, publicKey: pair.publicKey, publicKeyRaw: raw }
}

export async function importP256PublicKey(value) {
  const raw = assertP256PublicKey(value)
  const key = await subtle().importKey('raw', raw, { name: 'ECDH', namedCurve: 'P-256' }, true, [])
  return key
}

export async function exportP256PublicKey(key) {
  const raw = new Uint8Array(await subtle().exportKey('raw', key))
  assertP256PublicKey(raw)
  return raw
}

export async function deriveP256SharedSecret(privateKey, publicKey) {
  const bits = await subtle().deriveBits({ name: 'ECDH', public: publicKey }, privateKey, 256)
  return new Uint8Array(bits)
}

export async function deriveBundleKey(sharedSecret, transcript) {
  const shared = checkLength(asBytes(sharedSecret), 32, 'shared secret')
  const t = checkLength(asBytes(transcript), 32, 'transcript')
  return hkdfSha256(shared, t, PAIR_BUNDLE_INFO, 32)
}

const PROFILE_KEY_B64_RE = /^[A-Za-z0-9_-]{43}$/

export function checkBundle(bundle) {
  if (!bundle || typeof bundle !== 'object' || Array.isArray(bundle)) {
    throw new PairingError('BAD_BUNDLE', 'Bundle is malformed')
  }
  if (bundle.v !== 1) throw new PairingError('BAD_BUNDLE', 'Unsupported bundle version')
  if (!Array.isArray(bundle.profiles) || bundle.profiles.length === 0 || bundle.profiles.length > 64) {
    throw new PairingError('BAD_BUNDLE', 'Bundle profiles are invalid')
  }
  for (const p of bundle.profiles) {
    if (!p || typeof p !== 'object') throw new PairingError('BAD_BUNDLE', 'Profile entry is malformed')
    if (typeof p.id !== 'string' || !PROFILE_ID_RE.test(p.id)) throw new PairingError('BAD_BUNDLE', 'Profile ID is invalid')
    if (typeof p.name !== 'string' || p.name.trim().length === 0 || p.name.length > 120) {
      throw new PairingError('BAD_BUNDLE', 'Profile name is invalid')
    }
    if (typeof p.key !== 'string' || !PROFILE_KEY_B64_RE.test(p.key)) {
      throw new PairingError('BAD_BUNDLE', 'Profile key is invalid')
    }
    if (base64urlToBytes(p.key).length !== PROFILE_KEY_BYTES) {
      throw new PairingError('BAD_BUNDLE', 'Profile key is invalid')
    }
  }
  return bundle
}

export async function encryptBundle({
  devicePublicKey, transcript, bundle, ephemeralKeyPair = null, nonce = null,
}) {
  const t = checkLength(asBytes(transcript), 32, 'transcript')
  checkBundle(bundle)
  const deviceKey = devicePublicKey instanceof Uint8Array
    ? await importP256PublicKey(devicePublicKey)
    : devicePublicKey
  const eph = ephemeralKeyPair ?? await generateP256KeyPair()
  const ephRaw = eph.publicKeyRaw ? asBytes(eph.publicKeyRaw) : await exportP256PublicKey(eph.publicKey)
  assertP256PublicKey(ephRaw)
  const shared = await deriveP256SharedSecret(eph.privateKey, deviceKey)
  const key = await deriveBundleKey(shared, t)
  const iv = nonce ? checkLength(asBytes(nonce), NONCE_BYTES, 'nonce') : randomBytes(NONCE_BYTES)
  const plaintext = utf8Encode(JSON.stringify(bundle))
  const ciphertext = await aesGcmEncrypt(key, iv, t, plaintext)
  return {
    v: 1,
    ephemeralPublicKey: bytesToBase64url(ephRaw),
    nonce: bytesToBase64url(iv),
    ciphertext: bytesToBase64url(ciphertext),
  }
}

export async function decryptBundle({ bundle, devicePrivateKey, transcript }) {
  const t = checkLength(asBytes(transcript), 32, 'transcript')
  if (!bundle || typeof bundle !== 'object' || bundle.v !== 1) {
    throw new PairingError('BAD_BUNDLE', 'Bundle is malformed')
  }
  const ephRaw = base64urlToBytes(bundle.ephemeralPublicKey)
  assertP256PublicKey(ephRaw)
  const nonce = checkLength(base64urlToBytes(bundle.nonce), NONCE_BYTES, 'nonce')
  const ciphertext = base64urlToBytes(bundle.ciphertext)
  const ephKey = await importP256PublicKey(ephRaw)
  const shared = await deriveP256SharedSecret(devicePrivateKey, ephKey)
  const key = await deriveBundleKey(shared, t)
  const plain = await aesGcmDecrypt(key, nonce, t, ciphertext, 'BAD_BUNDLE')
  let parsed
  try {
    parsed = JSON.parse(utf8Decode(plain))
  } catch {
    throw new PairingError('BAD_BUNDLE', 'Bundle is not valid JSON')
  }
  return checkBundle(parsed)
}
