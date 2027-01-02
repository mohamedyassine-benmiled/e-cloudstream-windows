// SharedPreferences XML + WAL reader/writer matching
// e-cloudstream-windows/android/src/main/kotlin/com/lagradost/desktop/runtime/SharedPreferencesImpl.kt
import fs from 'node:fs'
import path from 'node:path'
import { crc32 } from 'node:zlib'
import { SyncError } from './types.mjs'

const HOST_STORES = new Set([
  'com.lagradost.cloudstream3_preferences',
  'rebuild_preference',
])

const WAL_BASE_MAGIC = 0x57414c42 // "WALB"
const WAL_BASE_HEADER_BYTES = 20
const WAL_MAGIC = 0x57414c31 // "WAL1"
const WAL_HEADER_BYTES = 12
const WAL_MAX_PAYLOAD_BYTES = 64 * 1024 * 1024

const TYPE = { string: 1, boolean: 2, int: 3, long: 4, float: 5, set: 6 }
const SNAPSHOT_TYPES = new Set(['string', 'boolean', 'int', 'long', 'float', 'set', 'null'])
const INT_MIN = -2147483648
const INT_MAX = 2147483647
const LONG_MIN = -(1n << 63n)
const LONG_MAX = (1n << 63n) - 1n
const SPECIAL_FLOATS = new Set(['NaN', 'Infinity', '-Infinity'])

function storePaths(dataDir, storeName) {
  if (
    typeof storeName !== 'string' ||
    storeName.length === 0 ||
    storeName.includes('\0') ||
    storeName.includes('/') ||
    storeName.includes('\\') ||
    storeName.includes('..')
  ) {
    throw new SyncError('STORE_INVALID', 'invalid preference store name')
  }
  const lower = storeName.toLowerCase()
  const base = lower.endsWith('.xml') ? lower.slice(0, -4) : lower
  const host = HOST_STORES.has(base)
  const name = host ? base : storeName
  const xmlName = `${name}.xml`
  return {
    xmlPath: path.join(dataDir, host ? 'shared_prefs_host' : 'shared_prefs', xmlName),
    walPath: path.join(dataDir, 'shared_prefs_runtime', `${xmlName}.wal`),
  }
}

function stampOf(file) {
  try {
    const st = fs.statSync(file, { bigint: true })
    if (!st.isFile()) return { modified: 0, length: -1 }
    return { modified: Number(st.mtimeNs / 1_000_000n), length: Number(st.size) }
  } catch {
    return { modified: 0, length: -1 }
  }
}

function walMtimeMs(file) {
  try {
    const st = fs.statSync(file, { bigint: true })
    return st.isFile() ? Number(st.mtimeNs / 1_000_000n) : null
  } catch {
    return null
  }
}

// ---------- XML ----------

function invalidXml() {
  return new SyncError('STORE_UNREADABLE', 'preference store is unreadable')
}

function decodeEntities(s) {
  let out = ''
  let i = 0
  while (i < s.length) {
    const amp = s.indexOf('&', i)
    if (amp < 0) {
      out += s.slice(i)
      break
    }
    out += s.slice(i, amp)
    const semi = s.indexOf(';', amp + 1)
    if (semi < 0) throw invalidXml()
    const ent = s.slice(amp + 1, semi)
    if (ent === 'amp') out += '&'
    else if (ent === 'lt') out += '<'
    else if (ent === 'gt') out += '>'
    else if (ent === 'quot') out += '"'
    else if (ent === 'apos') out += "'"
    else if (/^#[0-9]+$/.test(ent) || /^#[xX][0-9a-fA-F]+$/.test(ent)) {
      const cp = ent[1] === 'x' || ent[1] === 'X' ? Number.parseInt(ent.slice(2), 16) : Number.parseInt(ent.slice(1), 10)
      if (cp < 0 || cp > 0x10ffff || (cp >= 0xd800 && cp <= 0xdfff)) throw invalidXml()
      out += String.fromCodePoint(cp)
    } else throw invalidXml()
    i = semi + 1
  }
  return out
}

function parseXml(input) {
  let text = input
  if (text.charCodeAt(0) === 0xfeff) text = text.slice(1)
  // XML line-end normalization before character/entity expansion.
  text = text.replace(/\r\n?/g, '\n')
  let pos = 0

  function fail() {
    throw invalidXml()
  }
  function startsWith(s) {
    return text.startsWith(s, pos)
  }
  function skipWs() {
    while (pos < text.length && /\s/.test(text[pos])) pos++
  }
  function skipComment() {
    const end = text.indexOf('-->', pos + 4)
    if (end < 0) fail()
    pos = end + 3
  }
  function skipPi() {
    const end = text.indexOf('?>', pos + 2)
    if (end < 0) fail()
    pos = end + 2
  }
  function skipMisc() {
    for (;;) {
      skipWs()
      if (startsWith('<!--')) skipComment()
      else if (startsWith('<?')) skipPi()
      else break
    }
  }
  function parseName() {
    const start = pos
    while (pos < text.length && !/[\s/>=<'"]/.test(text[pos])) pos++
    if (pos === start) fail()
    return text.slice(start, pos)
  }
  function parseOpenTag() {
    if (text[pos] !== '<') fail()
    pos++
    if (pos >= text.length || /[\s/!?]/.test(text[pos])) fail()
    const name = parseName()
    const attrs = Object.create(null)
    for (;;) {
      skipWs()
      if (startsWith('/>')) {
        pos += 2
        return { name, attrs, selfClosing: true }
      }
      if (text[pos] === '>') {
        pos++
        return { name, attrs, selfClosing: false }
      }
      const attr = parseName()
      skipWs()
      if (text[pos] !== '=') fail()
      pos++
      skipWs()
      const quote = text[pos]
      if (quote !== '"' && quote !== "'") fail()
      pos++
      const end = text.indexOf(quote, pos)
      if (end < 0) fail()
      const raw = text.slice(pos, end)
      if (raw.includes('<')) fail()
      if (attr in attrs) fail()
      attrs[attr] = decodeEntities(raw)
      pos = end + 1
    }
  }
  function parseCloseTag(name) {
    if (!startsWith('</')) fail()
    pos += 2
    const close = parseName()
    if (close !== name) fail()
    skipWs()
    if (text[pos] !== '>') fail()
    pos++
  }
  function readText(name) {
    let out = ''
    for (;;) {
      if (pos >= text.length) fail()
      if (text[pos] === '<') {
        if (startsWith('</')) {
          parseCloseTag(name)
          return out
        }
        if (startsWith('<!--')) {
          skipComment()
          continue
        }
        if (startsWith('<?')) {
          skipPi()
          continue
        }
        if (startsWith('<![CDATA[')) {
          const end = text.indexOf(']]>', pos + 9)
          if (end < 0) fail()
          out += text.slice(pos + 9, end)
          pos = end + 3
          continue
        }
        fail()
      }
      const next = text.indexOf('<', pos)
      const end = next < 0 ? text.length : next
      out += decodeEntities(text.slice(pos, end))
      pos = end
    }
  }
  function parseScalarText(name) {
    // Tolerate a paired empty scalar tag; reject content inside it.
    if (readText(name).trim() !== '') fail()
  }

  skipMisc()
  if (text[pos] !== '<') fail()
  const root = parseOpenTag()
  if (root.name !== 'map') fail()
  const result = new Map()
  if (!root.selfClosing) {
    for (;;) {
      skipWs()
      if (pos >= text.length) fail()
      if (startsWith('</')) {
        parseCloseTag('map')
        break
      }
      if (startsWith('<!--')) {
        skipComment()
        continue
      }
      if (startsWith('<?')) {
        skipPi()
        continue
      }
      if (text[pos] !== '<') fail()
      const tag = parseOpenTag()
      const name = tag.attrs.name
      if (name === undefined || !SNAPSHOT_TYPES.has(tag.name)) fail()
      switch (tag.name) {
        case 'string': {
          const value = tag.selfClosing ? '' : readText('string')
          result.set(name, { t: 'string', v: value })
          break
        }
        case 'null': {
          if (!tag.selfClosing) parseScalarText('null')
          result.set(name, { t: 'null', v: null })
          break
        }
        case 'boolean': {
          if (!tag.selfClosing) parseScalarText('boolean')
          const raw = tag.attrs.value
          if (raw !== 'true' && raw !== 'false') fail()
          result.set(name, { t: 'boolean', v: raw === 'true' })
          break
        }
        case 'int': {
          if (!tag.selfClosing) parseScalarText('int')
          const raw = tag.attrs.value
          if (typeof raw !== 'string' || !/^[+-]?\d+$/.test(raw)) fail()
          const n = Number(raw)
          if (!Number.isInteger(n) || n < INT_MIN || n > INT_MAX) fail()
          result.set(name, { t: 'int', v: n === 0 ? 0 : n })
          break
        }
        case 'long': {
          if (!tag.selfClosing) parseScalarText('long')
          const raw = tag.attrs.value
          if (typeof raw !== 'string' || !/^[+-]?\d+$/.test(raw)) fail()
          const n = BigInt(raw)
          if (n < LONG_MIN || n > LONG_MAX) fail()
          result.set(name, { t: 'long', v: n.toString() })
          break
        }
        case 'float': {
          if (!tag.selfClosing) parseScalarText('float')
          const raw = tag.attrs.value
          if (typeof raw !== 'string') fail()
          result.set(name, { t: 'float', v: parseXmlFloat(raw) })
          break
        }
        case 'set': {
          const items = []
          if (!tag.selfClosing) {
            for (;;) {
              skipWs()
              if (pos >= text.length) fail()
              if (startsWith('</')) {
                parseCloseTag('set')
                break
              }
              if (startsWith('<!--')) {
                skipComment()
                continue
              }
              if (startsWith('<?')) {
                skipPi()
                continue
              }
              const child = parseOpenTag()
              if (child.name !== 'string') fail()
              items.push(child.selfClosing ? '' : readText('string'))
            }
          }
          result.set(name, { t: 'set', v: normalizeSet(items) })
          break
        }
      }
    }
  }
  skipMisc()
  if (pos !== text.length) fail()
  return result
}

function parseXmlFloat(raw) {
  if (raw === 'NaN' || raw === '+NaN' || raw === '-NaN') return 'NaN'
  if (raw === 'Infinity' || raw === '+Infinity') return 'Infinity'
  if (raw === '-Infinity') return '-Infinity'
  const s = raw.replace(/[fFdD]$/, '')
  if (!/^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$/.test(s)) throw invalidXml()
  const n = Number(s)
  if (Number.isNaN(n)) return 'NaN'
  if (n === Infinity) return 'Infinity'
  if (n === -Infinity) return '-Infinity'
  return n === 0 ? 0 : n
}

function normalizeSet(values) {
  return [...new Set(values)].sort()
}

function escapeXml(s) {
  let out = ''
  for (const ch of s) {
    const cp = ch.codePointAt(0)
    if (ch === '&') out += '&amp;'
    else if (ch === '<') out += '&lt;'
    else if (ch === '>') out += '&gt;'
    else if (ch === '"') out += '&quot;'
    else if (ch === "'") out += '&apos;'
    else if (ch === '\r') out += '&#13;'
    else if (cp < 0x20 && ch !== '\n' && ch !== '\t') out += `&#${cp};`
    else out += ch
  }
  return out
}

function formatSnapshotFloat(v) {
  if (typeof v === 'string') {
    if (!SPECIAL_FLOATS.has(v)) throw new SyncError('STORE_INVALID', 'invalid float value')
    return v
  }
  if (typeof v !== 'number' || !Number.isFinite(v)) throw new SyncError('STORE_INVALID', 'invalid float value')
  if (v === 0) return '0.0'
  let s = String(v)
  if (!/[.eE]/.test(s)) s += '.0'
  return s
}

function xmlEntry(key, entry) {
  if (!entry || typeof entry !== 'object' || !SNAPSHOT_TYPES.has(entry.t)) {
    throw new SyncError('STORE_INVALID', 'invalid preference value')
  }
  const n = escapeXml(key)
  const { t, v } = entry
  switch (t) {
    case 'null':
      return `    <null name="${n}" />\n`
    case 'string':
      if (typeof v !== 'string') throw new SyncError('STORE_INVALID', 'invalid string value')
      return `    <string name="${n}">${escapeXml(v)}</string>\n`
    case 'boolean':
      if (typeof v !== 'boolean') throw new SyncError('STORE_INVALID', 'invalid boolean value')
      return `    <boolean name="${n}" value="${v}" />\n`
    case 'int':
      if (!Number.isInteger(v) || v < INT_MIN || v > INT_MAX) {
        throw new SyncError('STORE_INVALID', 'invalid int value')
      }
      return `    <int name="${n}" value="${v === 0 ? 0 : v}" />\n`
    case 'long': {
      if (typeof v !== 'string' || !/^[+-]?\d+$/.test(v)) throw new SyncError('STORE_INVALID', 'invalid long value')
      const big = BigInt(v)
      if (big < LONG_MIN || big > LONG_MAX) throw new SyncError('STORE_INVALID', 'invalid long value')
      return `    <long name="${n}" value="${big.toString()}" />\n`
    }
    case 'float':
      return `    <float name="${n}" value="${formatSnapshotFloat(v)}" />\n`
    case 'set': {
      if (!Array.isArray(v) || !v.every((x) => typeof x === 'string')) {
        throw new SyncError('STORE_INVALID', 'invalid set value')
      }
      let out = `    <set name="${n}">\n`
      for (const s of normalizeSet(v)) out += `        <string>${escapeXml(s)}</string>\n`
      return out + '    </set>\n'
    }
  }
  throw new SyncError('STORE_INVALID', 'invalid preference value')
}

// ---------- WAL ----------

function decodeWalPayload(payload) {
  let p = 0
  const limit = payload.length
  const need = (n) => {
    if (p + n > limit) throw new Error('truncated')
  }
  const byte = () => {
    need(1)
    return payload[p++]
  }
  const int32 = () => {
    need(4)
    const n = payload.readInt32BE(p)
    p += 4
    return n
  }
  const int64 = () => {
    need(8)
    const n = payload.readBigInt64BE(p)
    p += 8
    return n
  }
  const str = () => {
    const len = int32()
    if (len < 0 || len > limit) throw new Error('bad string length')
    need(len)
    const s = payload.toString('utf8', p, p + len)
    p += len
    return s
  }
  const flags = byte()
  const clear = (flags & 1) !== 0
  const delCount = int32()
  if (delCount < 0 || delCount > limit) throw new Error('bad del count')
  const del = []
  for (let i = 0; i < delCount; i++) del.push(str())
  const putCount = int32()
  if (putCount < 0 || putCount > limit) throw new Error('bad put count')
  const put = new Map()
  for (let i = 0; i < putCount; i++) {
    const k = str()
    const type = byte()
    let entry
    if (type === TYPE.string) entry = { t: 'string', v: str() }
    else if (type === TYPE.boolean) entry = { t: 'boolean', v: byte() !== 0 }
    else if (type === TYPE.int) entry = { t: 'int', v: int32() }
    else if (type === TYPE.long) entry = { t: 'long', v: int64().toString() }
    else if (type === TYPE.float) {
      const bits = int32()
      const buf = Buffer.alloc(4)
      buf.writeInt32BE(bits, 0)
      const f = buf.readFloatBE(0)
      entry = { t: 'float', v: Number.isNaN(f) ? 'NaN' : f === Infinity ? 'Infinity' : f === -Infinity ? '-Infinity' : f === 0 ? 0 : f }
    } else if (type === TYPE.set) {
      const size = int32()
      if (size < 0 || size > limit) throw new Error('bad set size')
      const items = []
      for (let j = 0; j < size; j++) items.push(str())
      entry = { t: 'set', v: normalizeSet(items) }
    } else throw new Error('unknown value type')
    put.set(k, entry)
  }
  if (p !== limit) throw new Error('trailing bytes')
  return { clear, del, put }
}

function readWalDeltas(buf, xmlStamp, xmlIsFile, walMtime) {
  const len = buf.length
  if (len === 0) return []
  let offset = 0
  if (len >= WAL_BASE_HEADER_BYTES && buf.readUInt32BE(0) === WAL_BASE_MAGIC) {
    const modified = buf.readBigInt64BE(4)
    const length = buf.readBigInt64BE(12)
    if (modified !== BigInt(xmlStamp.modified) || length !== BigInt(xmlStamp.length)) return []
    offset = WAL_BASE_HEADER_BYTES
  } else if (xmlIsFile && walMtime !== null && xmlStamp.modified > walMtime) {
    // legacy WAL without a base stamp
    return []
  }
  const deltas = []
  while (offset + WAL_HEADER_BYTES <= len) {
    const magic = buf.readUInt32BE(offset)
    const payloadLen = buf.readInt32BE(offset + 4)
    const expectedCrc = buf.readUInt32BE(offset + 8)
    if (magic !== WAL_MAGIC || payloadLen < 0 || payloadLen > WAL_MAX_PAYLOAD_BYTES) break
    const recordEnd = offset + WAL_HEADER_BYTES + payloadLen
    if (recordEnd > len) break
    const payload = buf.subarray(offset + WAL_HEADER_BYTES, recordEnd)
    if ((crc32(payload) >>> 0) !== expectedCrc) break
    let delta
    try {
      delta = decodeWalPayload(payload)
    } catch {
      break
    }
    deltas.push(delta)
    offset = recordEnd
  }
  return deltas
}

function applyDelta(map, delta) {
  if (delta.clear) map.clear()
  for (const k of delta.del) map.delete(k)
  for (const [k, v] of delta.put) map.set(k, v)
}

// ---------- public API ----------

export function readStore(dataDir, storeName) {
  const { xmlPath, walPath } = storePaths(dataDir, storeName)
  let map = new Map()
  let xmlBytes
  try {
    xmlBytes = fs.readFileSync(xmlPath)
  } catch (err) {
    if (err && err.code !== 'ENOENT' && err.code !== 'ENOTDIR') {
      throw new SyncError('STORE_UNREADABLE', 'preference store is unreadable')
    }
  }
  if (xmlBytes !== undefined) {
    try {
      map = parseXml(xmlBytes.toString('utf8'))
    } catch {
      throw new SyncError('STORE_UNREADABLE', 'preference store is unreadable')
    }
  }
  const xmlStamp = stampOf(xmlPath)
  const xmlIsFile = xmlStamp.length !== -1
  let walStat = null
  try {
    walStat = fs.statSync(walPath, { bigint: true })
  } catch {
    walStat = null
  }
  if (walStat && walStat.isFile() && walStat.size > 0n) {
    let walBytes
    try {
      walBytes = fs.readFileSync(walPath)
    } catch (err) {
      if (err && err.code === 'ENOENT') return map
      throw new SyncError('STORE_UNREADABLE', 'preference store is unreadable')
    }
    const walMtime = Number(walStat.mtimeNs / 1_000_000n)
    for (const delta of readWalDeltas(walBytes, xmlStamp, xmlIsFile, walMtime)) applyDelta(map, delta)
  }
  return map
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

const sleepCell = new Int32Array(new SharedArrayBuffer(4))

// On Windows, replacing a file while another process has it open for reading
// fails transiently with a sharing violation (EPERM/EACCES/EBUSY) until that
// handle closes. Retry only that rename error, with a short bounded backoff.
function renameReplacing(tmp, target) {
  const backoffMs = process.platform === 'win32' ? [1, 2, 4, 8, 16, 32, 64] : []
  for (let attempt = 0; ; attempt++) {
    try {
      fs.renameSync(tmp, target)
      return
    } catch (err) {
      const code = err && err.code
      const sharingViolation = code === 'EPERM' || code === 'EBUSY' ||
        (code === 'EACCES' && err.syscall === 'rename')
      if (!sharingViolation || attempt >= backoffMs.length) throw err
      Atomics.wait(sleepCell, 0, 0, backoffMs[attempt])
    }
  }
}

export function writeStore(dataDir, storeName, map) {
  if (!(map instanceof Map)) throw new SyncError('STORE_INVALID', 'preferences must be a Map')
  const { xmlPath, walPath } = storePaths(dataDir, storeName)
  let xml = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n"
  const keys = [...map.keys()].sort()
  for (const key of keys) {
    if (typeof key !== 'string') throw new SyncError('STORE_INVALID', 'invalid preference key')
    xml += xmlEntry(key, map.get(key))
  }
  xml += '</map>\n'
  const dir = path.dirname(xmlPath)
  const tmp = path.join(dir, `.${path.basename(xmlPath)}.tmp-${process.pid}-${Math.random().toString(36).slice(2)}`)
  try {
    fs.mkdirSync(dir, { recursive: true })
    let mtimeMs = Date.now()
    const oldStamp = stampOf(xmlPath)
    if (oldStamp.length !== -1) mtimeMs = Math.max(mtimeMs, oldStamp.modified + 1)
    // Also outrun any WAL left behind by a crash, including legacy WALs without a base stamp.
    const walMtime = walMtimeMs(walPath)
    if (walMtime !== null) mtimeMs = Math.max(mtimeMs, walMtime + 1)
    const fd = fs.openSync(tmp, 'wx')
    try {
      fs.writeFileSync(fd, xml, 'utf8')
      fs.fsyncSync(fd)
    } finally {
      fs.closeSync(fd)
    }
    const when = new Date(mtimeMs)
    fs.utimesSync(tmp, when, when)
    renameReplacing(tmp, xmlPath)
    fsyncDirBestEffort(dir)
    fs.rmSync(walPath, { force: true })
  } catch (err) {
    try { fs.rmSync(tmp, { force: true }) } catch {}
    if (err instanceof SyncError) throw err
    throw new SyncError('STORE_UNWRITABLE', 'preference store could not be written')
  }
}
