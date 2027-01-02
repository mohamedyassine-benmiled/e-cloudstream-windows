// Device side of owner/device pairing, used by the launcher `connect` command.
// The device accepts the TLS certificate provisionally for the health request,
// records its exact DER and pins it for every later request in this flow. A
// stored device token is only sent to /pair/inherit after that pin is checked
// against the existing config certificate, or together with the replacement
// token to the dedicated /v1/device/retire request after commit.
import https from 'node:https'
import net from 'node:net'
import { timingSafeEqual, X509Certificate } from 'node:crypto'
import { SyncError } from './types.mjs'
import {
  getConnectState, stageDeviceSetup, acquireConnectLock, recoverConnectJournalHeld,
} from './launcher.mjs'
import {
  PairingError, formatPairCode, generateP256KeyPair, randomBytes, bytesToBase64url, base64urlToBytes,
  hashDeviceToken, computeCommitment, computeTranscript, computeCheckNumber, decryptBundle,
} from './pairing.mjs'

export const DEFAULT_CONNECT_PORT = 8444
const MAX_RESPONSE_BYTES = 512 * 1024
const DEFAULT_REQUEST_TIMEOUT_MS = 15_000
const DEFAULT_POLL_MS = 500
const DEFAULT_MAX_WAIT_MS = 11 * 60 * 1000
const POLL_HEADER = 'x-poll-secret'

export function parseConnectTarget(input) {
  if (typeof input !== 'string') throw new SyncError('BAD_ARGS', 'Usage: connect <host[:port]> [--json]')
  const text = input.trim()
  if (!text || /[\s/\\@?#]/.test(text) || text.includes('://')) {
    throw new SyncError('BAD_ARGS', 'Usage: connect <host[:port]> [--json]')
  }
  let host
  let port = DEFAULT_CONNECT_PORT
  let m = /^\[([0-9A-Fa-f:.]+)\](?::([0-9]{1,5}))?$/.exec(text)
  if (m) {
    host = m[1]
    if (net.isIP(host) !== 6) throw new SyncError('BAD_ARGS', 'Invalid connect address')
    if (m[2] !== undefined) port = Number(m[2])
  } else {
    m = /^([^:[\]]+)(?::([0-9]{1,5}))?$/.exec(text)
    if (!m) throw new SyncError('BAD_ARGS', 'Usage: connect <host[:port]> [--json]')
    host = m[1]
    if (m[2] !== undefined) port = Number(m[2])
    if (net.isIP(host) !== 4 && net.isIP(host) !== 0) throw new SyncError('BAD_ARGS', 'Invalid connect address')
    if (net.isIP(host) === 0 && !/^[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?$/.test(host)) {
      throw new SyncError('BAD_ARGS', 'Invalid connect address')
    }
    if (host.includes('..')) throw new SyncError('BAD_ARGS', 'Invalid connect address')
  }
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new SyncError('BAD_ARGS', 'Invalid connect port')
  const hostPart = net.isIP(host) === 6 ? `[${host}]` : host
  return { host, port, url: `https://${hostPart}:${port}` }
}

function derToPem(der) {
  const b64 = Buffer.from(der).toString('base64')
  const lines = b64.match(/.{1,64}/g) ?? []
  return `-----BEGIN CERTIFICATE-----\n${lines.join('\n')}\n-----END CERTIFICATE-----\n`
}

function mapNetError(err, phase = 'request') {
  if (err instanceof SyncError) return err
  const code = String(err && err.code || '')
  const message = String(err && err.message || '')
  if (code === 'CERT_CHANGED' || /CERT_CHANGED/.test(message)) {
    return new SyncError('CERT_CHANGED', 'The server certificate changed during pairing')
  }
  if (/^(ERR_SSL_|ERR_TLS_|CERT|SELF_SIGNED|UNABLE_TO_VERIFY|ALTNAME|DEPTH_ZERO|ERR_TLS_CERT)/i.test(code) ||
      /certificate|self[- ]signed/i.test(message)) {
    return new SyncError(phase === 'pin' ? 'CERT_CHANGED' : 'TLS_ERROR', 'TLS connection could not be verified')
  }
  return new SyncError('OFFLINE', 'The sync server is unreachable')
}

class PinnedTransport {
  constructor({ host, port, timeoutMs = DEFAULT_REQUEST_TIMEOUT_MS }) {
    this.host = host
    this.port = port
    this.timeoutMs = timeoutMs
    this.certDer = null
    this.certPem = null
    this.agent = new https.Agent({ keepAlive: false, maxCachedSessions: 0 })
  }

  rawRequest({ method = 'GET', path, headers = {}, body = null, first = false }) {
    return new Promise((resolve, reject) => {
      let settled = false
      let peerRaw = null
      const finish = (err, value) => {
        if (settled) return
        settled = true
        if (err) reject(err)
        else resolve(value)
      }
      const reqHeaders = { ...headers }
      if (body !== null) reqHeaders['content-length'] = String(body.length)
      const options = {
        hostname: this.host,
        port: this.port,
        path,
        method,
        headers: reqHeaders,
        minVersion: 'TLSv1.2',
        agent: this.agent,
        timeout: this.timeoutMs,
      }
      if (first) {
        options.rejectUnauthorized = false
      } else {
        options.ca = [this.certPem]
        options.rejectUnauthorized = true
        options.checkServerIdentity = (_host, peer) => {
          const raw = peer && peer.raw ? Buffer.from(peer.raw) : null
          if (!raw || !this.certDer || raw.length !== this.certDer.length || !timingSafeEqual(raw, this.certDer)) {
            const err = new Error('CERT_CHANGED')
            err.code = 'CERT_CHANGED'
            return err
          }
          return undefined
        }
      }
      let req
      try {
        req = https.request(options, (res) => {
          const chunks = []
          let total = 0
          res.on('data', (chunk) => {
            total += chunk.length
            if (total > MAX_RESPONSE_BYTES) {
              req.destroy()
              finish(new SyncError('SERVER_ERROR', 'Server response is too large'))
              return
            }
            chunks.push(chunk)
          })
          res.on('end', () => finish(null, {
            status: res.statusCode,
            headers: res.headers,
            body: Buffer.concat(chunks, total),
          }))
          res.on('error', (e) => finish(mapNetError(e, 'pin')))
          res.on('aborted', () => finish(new SyncError('OFFLINE', 'Server closed the connection')))
        })
      } catch (e) {
        finish(mapNetError(e, first ? 'first' : 'pin'))
        return
      }
      req.on('socket', (socket) => {
        socket.once('secureConnect', () => {
          try {
            const cert = socket.getPeerCertificate(true)
            if (cert && cert.raw) peerRaw = Buffer.from(cert.raw)
          } catch { /* handled as missing certificate */ }
        })
      })
      req.on('error', (e) => finish(mapNetError(e, first ? 'first' : 'pin')))
      req.on('timeout', () => {
        req.destroy(Object.assign(new Error('request timed out'), { code: 'ETIMEDOUT' }))
      })
      if (body !== null) req.end(body)
      else req.end()
      if (first) {
        req.once('close', () => { if (peerRaw) this._firstPeerRaw = peerRaw })
      }
    }).then((res) => res)
  }

  async prepare() {
    // Accept the certificate provisionally and record its exact DER.
    let captured = null
    await new Promise((resolve, reject) => {
      let settled = false
      const finish = (err) => {
        if (settled) return
        settled = true
        if (err) reject(err)
        else resolve()
      }
      const req = https.request({
        hostname: this.host,
        port: this.port,
        path: '/v1/health',
        method: 'GET',
        rejectUnauthorized: false,
        minVersion: 'TLSv1.2',
        agent: this.agent,
        timeout: this.timeoutMs,
      }, (res) => {
        const chunks = []
        res.on('data', (c) => chunks.push(c))
        res.on('end', () => {
          if (res.statusCode !== 200) return finish(new SyncError('SERVER_ERROR', 'The sync server did not answer as expected'))
          finish()
        })
        res.on('error', (e) => finish(mapNetError(e, 'first')))
        res.on('aborted', () => finish(new SyncError('OFFLINE', 'Server closed the connection')))
      })
      req.on('socket', (socket) => {
        socket.once('secureConnect', () => {
          try {
            const cert = socket.getPeerCertificate(true)
            if (cert && cert.raw) captured = Buffer.from(cert.raw)
          } catch { /* ignore */ }
        })
      })
      req.on('error', (e) => finish(mapNetError(e, 'first')))
      req.on('timeout', () => req.destroy(Object.assign(new Error('timed out'), { code: 'ETIMEDOUT' })))
      req.end()
    })
    if (!captured || captured.length === 0) throw new SyncError('TLS_ERROR', 'The server certificate could not be recorded')
    this.certDer = captured
    this.certPem = derToPem(captured)
  }

  async requestJson(method, path, bodyObj = undefined, extraHeaders = {}) {
    const headers = { ...extraHeaders }
    let body = null
    if (bodyObj !== undefined) {
      headers['content-type'] = 'application/json'
      body = Buffer.from(JSON.stringify(bodyObj), 'utf8')
    }
    const res = await this.rawRequest({ method, path, headers, body, first: false })
    let json = null
    if (res.body.length > 0) {
      try { json = JSON.parse(res.body.toString('utf8')) } catch { json = null }
    }
    return { status: res.status, json, body: res.body }
  }
}

function serverErrorFrom(res, fallbackCode = 'SERVER_ERROR') {
  const err = res.json && typeof res.json.error === 'string' ? res.json.error : null
  return err
}

async function safePairCancel(transport, sessionId, pollSecret) {
  try {
    await transport.requestJson('POST', '/pair/cancel', { sessionId }, { [POLL_HEADER]: pollSecret })
  } catch { /* best effort cleanup */ }
}

/**
 * Explicit user-requested cancellation over the pinned connection.
 * Returns 'cancelled' (server cancelled/tombstone), 'confirmed' (already
 * confirmed; never undo), 'gone' (session unknown/expired) or 'failed'.
 */
async function cancelPendingSession(transport, sessionId, pollSecret, sleep) {
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      const res = await transport.requestJson('POST', '/pair/cancel', { sessionId }, { [POLL_HEADER]: pollSecret })
      if (res.status === 200) {
        if (res.json && res.json.status === 'confirmed') return 'confirmed'
        return 'cancelled'
      }
      if (res.status === 409) return 'confirmed'
      if (res.status === 400 && serverErrorFrom(res) === 'invalid_session') return 'gone'
      if (res.status >= 400 && res.status < 500) return 'failed'
    } catch (e) {
      if (e instanceof SyncError && e.code === 'CERT_CHANGED') return 'failed'
    }
    if (attempt < 2) await sleep(150)
  }
  return 'failed'
}

function parseConnectInputText(raw) {
  const lines = String(raw ?? '').split(/\r?\n/)
  let codeLine = null
  let cancel = false
  for (let line of lines) {
    if (line.endsWith('\r')) line = line.slice(0, -1)
    if (codeLine === null) {
      if (line.trim().length === 0) continue
      codeLine = line
    } else if (line === 'cancel') {
      cancel = true
    }
  }
  return { codeLine, cancel }
}

function createConnectInput(deps) {
  let cancelRequested = false
  let cancelHandler = null
  let cancelResolve = null
  const cancelPromise = new Promise((resolve) => { cancelResolve = resolve })
  let closeStream = null
  let closed = false
  const triggerCancel = () => {
    if (cancelRequested) return
    cancelRequested = true
    try { cancelResolve(true) } catch { /* ignore */ }
    if (cancelHandler) { try { cancelHandler() } catch { /* ignore */ } }
  }
  const close = () => {
    if (closed) return
    closed = true
    cancelHandler = null
    if (closeStream) {
      const fn = closeStream
      closeStream = null
      try { fn() } catch { /* ignore */ }
    }
  }
  const readStream = (stream) => new Promise((resolve) => {
    let buffer = ''
    let codeSeen = false
    let resolved = false
    let ended = false
    const cleanup = () => {
      try {
        stream.removeListener('data', onData)
        stream.removeListener('end', onEnd)
        stream.removeListener('close', onClose)
        stream.removeListener('error', onError)
      } catch { /* ignore */ }
      try { stream.pause?.() } catch { /* ignore */ }
      try { stream.unref?.() } catch { /* ignore */ }
    }
    closeStream = cleanup
    const resolveCode = (line) => {
      if (resolved) return
      resolved = true
      resolve(line)
    }
    const handleLine = (line) => {
      if (!codeSeen) {
        if (line.trim().length === 0) return
        codeSeen = true
        resolveCode(line)
      } else if (line === 'cancel') {
        triggerCancel()
      }
    }
    const onData = (chunk) => {
      if (ended) return
      buffer += Buffer.isBuffer(chunk) ? chunk.toString('utf8') : String(chunk)
      let idx
      while ((idx = buffer.indexOf('\n')) >= 0) {
        let line = buffer.slice(0, idx)
        buffer = buffer.slice(idx + 1)
        if (line.endsWith('\r')) line = line.slice(0, -1)
        handleLine(line)
        if (codeSeen && cancelRequested) return
      }
      if (buffer.length > 65536) buffer = buffer.slice(-1024)
    }
    const finishEnd = () => {
      if (ended) return
      ended = true
      if (buffer.length > 0) {
        let line = buffer
        buffer = ''
        if (line.endsWith('\r')) line = line.slice(0, -1)
        handleLine(line)
      }
      if (!resolved) resolveCode(null)
      cleanup()
      closeStream = null
    }
    const onEnd = () => finishEnd()
    const onClose = () => finishEnd()
    const onError = () => finishEnd()
    try {
      stream.on('data', onData)
      stream.once('end', onEnd)
      stream.once('close', onClose)
      stream.once('error', onError)
      stream.resume?.()
      if (stream.readableEnded || stream.destroyed) queueMicrotask(() => { if (!ended) finishEnd() })
    } catch {
      resolveCode(null)
    }
  })
  const waitForCode = async () => {
    if (deps.stdin && typeof deps.stdin.on === 'function') return readStream(deps.stdin)
    if (typeof deps.readStdin === 'function') {
      const raw = await deps.readStdin()
      if (raw && typeof raw.on === 'function') return readStream(raw)
      const parsed = parseConnectInputText(raw)
      if (parsed.cancel) triggerCancel()
      return parsed.codeLine
    }
    return readStream(process.stdin)
  }
  return {
    waitForCode,
    cancelRequested: () => cancelRequested,
    cancelPromise,
    setCancelHandler: (fn) => {
      cancelHandler = fn
      if (cancelRequested && cancelHandler) { try { cancelHandler() } catch { /* ignore */ } }
    },
    close,
  }
}

/**
 * Dedicated replacement retirement: proves both tokens on the pinned server
 * connection. The server verifies the replacement is active/non-pending, the
 * exact persisted successor of the old token, and has all old grants, then
 * retires the old token in the same SQLite transaction. Lost replies are
 * retried idempotently; no unguarded single-token self-revoke fallback exists.
 */
async function retireOldDevice(transport, oldToken, replacementToken, sleep) {
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      const res = await transport.requestJson('POST', '/v1/device/retire', {
        replacementToken,
      }, { authorization: `Bearer ${oldToken}` })
      if (res.status === 200) return { outcome: 'retired' }
      if (res.status >= 400 && res.status < 500) {
        const error = res.json && typeof res.json.error === 'string' ? res.json.error : `http_${res.status}`
        return { outcome: 'refused', error, status: res.status }
      }
    } catch (e) {
      if (e instanceof SyncError && e.code === 'CERT_CHANGED') {
        return { outcome: 'unverified', error: 'cert_changed' }
      }
    }
    if (attempt < 2) await sleep(150)
  }
  return { outcome: 'unverified', error: 'retire-unverified' }
}

async function inheritExistingGrants(transport, sessionId, pollSecret, oldToken, sleep) {
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      const res = await transport.requestJson('POST', '/pair/inherit', { sessionId }, {
        [POLL_HEADER]: pollSecret,
        authorization: `Bearer ${oldToken}`,
      })
      if (res.status === 200 && res.json && Array.isArray(res.json.inheritedProfileIds)) {
        const out = []
        for (const id of res.json.inheritedProfileIds) {
          if (typeof id === 'string' && /^[A-Za-z0-9][A-Za-z0-9_-]{2,63}$/.test(id) && !out.includes(id)) out.push(id)
        }
        return { profileIds: out, oldUnauthorized: false }
      }
      if (res.status === 401) return { profileIds: [], oldUnauthorized: true }
      if (res.status === 400 || res.status === 409) return { profileIds: [], oldUnauthorized: false }
    } catch (e) {
      if (e instanceof SyncError && e.code === 'CERT_CHANGED') {
        return { profileIds: [], oldUnauthorized: false }
      }
    }
    if (attempt < 2) await sleep(150)
  }
  return { profileIds: [], oldUnauthorized: false }
}

async function confirmWithRetry(transport, sessionId, pollSecret, sleep) {
  let lastError = null
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      const res = await transport.requestJson('POST', '/pair/confirm', { sessionId }, { [POLL_HEADER]: pollSecret })
      // Confirmation is idempotent; a 5xx gateway/lost reply can be retried.
      if (res.status >= 500) {
        lastError = new SyncError('SERVER_ERROR', 'The pairing confirmation could not be completed')
      } else {
        return res
      }
    } catch (e) {
      lastError = e
      if (!(e instanceof SyncError) || e.code !== 'OFFLINE') throw e
    }
    if (attempt < 2) await sleep(150)
  }
  throw lastError
}

async function probeNewTokenViaTransport(transport, token, profileId) {
  try {
    const res = await transport.requestJson('GET', `/v1/profiles/${encodeURIComponent(profileId)}`, undefined, {
      authorization: `Bearer ${token}`,
    })
    if (res.status === 401) return 'inactive'
    if (res.status === 200 || res.status === 404 || res.status === 400) return 'active'
    return 'ambiguous'
  } catch {
    return 'ambiguous'
  }
}

async function probeOldViaTransport(transport, token, profileId) {
  if (!profileId) return 'ambiguous'
  try {
    const res = await transport.requestJson('GET', `/v1/profiles/${encodeURIComponent(profileId)}`, undefined, {
      authorization: `Bearer ${token}`,
    })
    if (res.status === 401) return 'revoked'
    if (res.status === 200 || res.status === 404 || res.status === 400) return 'active'
    return 'ambiguous'
  } catch {
    return 'ambiguous'
  }
}

export async function connectDevice({ target, json = false, deps = {}, io = null, ...options } = {}) {
  const out = io ?? deps.io ?? console
  const log = (line) => out.log(line)
  const sleep = deps.sleep ?? ((ms) => new Promise((resolve) => setTimeout(resolve, ms)))
  const now = deps.now ?? Date.now
  const pollMs = Number(options.pollMs ?? deps.pollMs ?? DEFAULT_POLL_MS)
  const maxWaitMs = Number(options.maxWaitMs ?? deps.maxWaitMs ?? DEFAULT_MAX_WAIT_MS)
  const parsedTarget = parseConnectTarget(target)
  const emit = (event) => { if (json) log(JSON.stringify(event)) }

  // Input and home checks happen before any network traffic or file writes.
  getConnectState(deps)

  emit({ event: 'need-code' })
  if (!json) log('Enter the code shown on the owner page:')
  const input = createConnectInput(deps)
  try {
  let code
  try {
    const line = await input.waitForCode()
    const text = line === null || line === undefined ? '' : String(line).trim()
    if (!text) throw new SyncError('CODE_REQUIRED', 'No pairing code was entered')
    code = formatPairCode(text)
  } catch (e) {
    if (e instanceof PairingError) throw new SyncError('BAD_CODE', 'The pairing code is invalid')
    throw e
  }

  const transport = new PinnedTransport({
    host: parsedTarget.host,
    port: parsedTarget.port,
    timeoutMs: Number(options.requestTimeoutMs ?? 15_000),
  })
  await transport.prepare()

  // One connect at a time per launcher home. The lock is held for the whole
  // transaction so other connect attempts are refused and other launcher
  // processes leave the journal alone while this process is alive.
  const lock = await acquireConnectLock(deps)
  try {
    let recovery = null
    try {
      recovery = await recoverConnectJournalHeld(deps, { timeoutMs: Number(options.requestTimeoutMs ?? 15_000) })
    } catch (e) {
      if (e instanceof SyncError) throw e
      throw new SyncError('CONNECT_PENDING', 'A previous device setup could not be recovered yet')
    }
    if (recovery && recovery.status === 'pending') {
      if (recovery.phase === 'revoking') {
        throw new SyncError('REVOKE_PENDING', 'Device is paired, but the old registration could not be revoked yet; it will be retried')
      }
      throw new SyncError('CONFIRM_PENDING', 'A previous pairing could not be confirmed yet; it will be retried')
    }

    // Re-read the config after recovery; it may have committed or rolled back.
    const stateNow = getConnectState(deps)
    const existingServer = stateNow.config && stateNow.config.server ? stateNow.config.server : null
    if (existingServer) {
      let existingRaw = null
      try { existingRaw = Buffer.from(new X509Certificate(existingServer.cert).raw) } catch { existingRaw = null }
      if (!existingRaw || existingRaw.length !== transport.certDer.length ||
          !timingSafeEqual(existingRaw, transport.certDer)) {
        throw new SyncError('SERVER_MISMATCH', 'This computer is already paired with a different server')
      }
    }

    const keyPair = await generateP256KeyPair()
    const deviceNonce = randomBytes(32)
    const token = bytesToBase64url(randomBytes(32))
    const tokenHash = await hashDeviceToken(token)
    const commitment = await computeCommitment({
      devicePublicKey: keyPair.publicKeyRaw, deviceNonce, tokenHash,
    })

    const commitRes = await transport.requestJson('POST', '/pair/commit', {
      code, commit: bytesToBase64url(commitment),
    })
    if (commitRes.status !== 200 || !commitRes.json ||
        typeof commitRes.json.sessionId !== 'string' || typeof commitRes.json.pollSecret !== 'string' ||
        typeof commitRes.json.serverNonce !== 'string') {
      if (commitRes.status === 400 && serverErrorFrom(commitRes) === 'invalid_code') {
        throw new SyncError('INVALID_CODE', 'The code is wrong, expired or already used')
      }
      throw new SyncError('PAIR_FAILED', 'The pairing could not be started')
    }
    let pollSecret
    let serverNonce
    try {
      const ps = commitRes.json.pollSecret
      const sn = commitRes.json.serverNonce
      if (!/^[A-Za-z0-9_-]{43}$/.test(ps) || !/^[A-Za-z0-9_-]{43}$/.test(sn)) throw new Error('bad')
      pollSecret = ps
      serverNonce = sn
    } catch {
      throw new SyncError('SERVER_ERROR', 'The server returned an invalid pairing response')
    }
    const sessionId = commitRes.json.sessionId
    let serverCancelPromise = null
    const requestServerCancel = () => {
      if (!serverCancelPromise) serverCancelPromise = cancelPendingSession(transport, sessionId, pollSecret, sleep)
      return serverCancelPromise
    }
    input.setCancelHandler(() => { requestServerCancel() })
    const throwIfCancelled = async () => {
      if (!input.cancelRequested()) return
      const outcome = await requestServerCancel()
      if (outcome === 'confirmed') return // never undo a committed pair
      throw new SyncError('CANCELLED', 'Pairing was cancelled')
    }
    if (input.cancelRequested()) {
      const outcome = await requestServerCancel()
      if (outcome !== 'confirmed') throw new SyncError('CANCELLED', 'Pairing was cancelled')
    }

    let revealRes
    try {
      revealRes = await transport.requestJson('POST', '/pair/reveal', {
        sessionId,
        publicKey: bytesToBase64url(keyPair.publicKeyRaw),
        nonce: bytesToBase64url(deviceNonce),
        tokenHash: bytesToBase64url(tokenHash),
      }, { [POLL_HEADER]: pollSecret })
    } catch (e) {
      if (input.cancelRequested()) await throwIfCancelled()
      throw e
    }
    await throwIfCancelled()
    if (revealRes.status !== 200) {
      const err = serverErrorFrom(revealRes)
      if (err === 'invalid_session') throw new SyncError('SESSION_LOST', 'The pairing session ended')
      if (err === 'invalid_reveal') throw new SyncError('PAIR_FAILED', 'The pairing check failed')
      throw new SyncError('PAIR_FAILED', 'The pairing could not continue')
    }

    await throwIfCancelled()
    // If this computer already has a registration with this exact pinned
    // server, prove it over the pinned connection so the server can preserve
    // its existing profile grants (additive single-profile pairing). The old
    // token is never sent on the provisional certificate connection.
    let inheritedProfileIds = []
    let oldKnownInactive = false
    if (existingServer && existingServer.token) {
      const inherited = await inheritExistingGrants(
        transport, sessionId, pollSecret, existingServer.token, sleep,
      )
      inheritedProfileIds = inherited.profileIds
      oldKnownInactive = inherited.oldUnauthorized === true
    }
    await throwIfCancelled()

    // Recompute the transcript from this device's recorded certificate DER.
    let transcript
    let checkNumber
    try {
      transcript = await computeTranscript({
        sessionId,
        certDer: transport.certDer,
        devicePublicKey: keyPair.publicKeyRaw,
        deviceNonce,
        serverNonce: base64urlToBytes(serverNonce),
      })
      checkNumber = await computeCheckNumber(transcript)
    } catch {
      await safePairCancel(transport, sessionId, pollSecret)
      throw new SyncError('PAIR_FAILED', 'The pairing check number could not be computed')
    }
    await throwIfCancelled()
    emit({ event: 'check-number', number: checkNumber })
    if (!json) {
      log(`Check number: ${checkNumber}`)
      log('Type this number on the owner page. If the numbers differ, cancel.')
    }
    emit({ event: 'waiting' })
    if (!json) log('Waiting for the owner to approve...')

    const started = Number(now())
    let bundle = null
    let offlineError = null
    const failPoll = async (err) => {
      await safePairCancel(transport, sessionId, pollSecret)
      throw err
    }
    for (;;) {
      await throwIfCancelled()
      if (Number(now()) - started > maxWaitMs) {
        await failPoll(offlineError ?? new SyncError('PAIR_EXPIRED', 'The pairing timed out'))
      }
      let pollRes
      try {
        pollRes = await transport.requestJson('POST', '/pair/poll', { sessionId }, { [POLL_HEADER]: pollSecret })
      } catch (e) {
        if (input.cancelRequested()) await throwIfCancelled()
        // Only an unreachable server is worth retrying; certificate and pin errors are final.
        if (!(e instanceof SyncError) || e.code !== 'OFFLINE') await failPoll(e)
        offlineError ??= e
        await Promise.race([sleep(pollMs), input.cancelPromise])
        continue
      }
      offlineError = null
      await throwIfCancelled()
      if (pollRes.status === 200 && pollRes.json) {
        if (pollRes.json.status === 'cancelled') {
          throw new SyncError('PAIR_CANCELLED', 'Pairing was cancelled or the check number did not match')
        }
        if (pollRes.json.status === 'approved' && pollRes.json.bundle) {
          bundle = pollRes.json.bundle
          break
        }
        if (pollRes.json.status === 'waiting') {
          await Promise.race([sleep(pollMs), input.cancelPromise])
          continue
        }
        await failPoll(new SyncError('SERVER_ERROR', 'The server returned an unexpected pairing status'))
      }
      if (pollRes.status === 400 && serverErrorFrom(pollRes) === 'invalid_session') {
        await failPoll(new SyncError('SESSION_LOST', 'The pairing session ended or the server restarted'))
      }
      if (pollRes.status === 409) {
        await failPoll(new SyncError('PAIR_FAILED', 'The pairing step was out of order'))
      }
      await failPoll(new SyncError('SERVER_ERROR', 'The pairing status could not be checked'))
    }
    await throwIfCancelled()

    let bundleObj
    try {
      bundleObj = await decryptBundle({ bundle, devicePrivateKey: keyPair.privateKey, transcript })
    } catch {
      await safePairCancel(transport, sessionId, pollSecret)
      throw new SyncError('BAD_BUNDLE', 'The pairing bundle could not be decrypted')
    }
    await throwIfCancelled()
    await new Promise((resolve) => setImmediate(resolve))
    await throwIfCancelled()

    const plan = {
      server: { url: parsedTarget.url, cert: transport.certPem, token },
      profiles: bundleObj.profiles,
    }
    let staged
    try {
      staged = stageDeviceSetup(plan, deps, {
        sessionId, pollSecret, newProbeProfileId: plan.profiles[0].id, inheritedProfileIds,
      })
    } catch (e) {
      await safePairCancel(transport, sessionId, pollSecret)
      if (e instanceof SyncError) throw e
      throw new SyncError('PROFILE_WRITE_FAILED', 'The device setup could not be prepared')
    }
    await new Promise((resolve) => setImmediate(resolve))
    if (input.cancelRequested()) {
      const outcome = await requestServerCancel()
      if (outcome !== 'confirmed') {
        staged.rollback()
        throw new SyncError('CANCELLED', 'Pairing was cancelled')
      }
    }

    // Persist confirmation intent before sending anything to the server.
    try {
      staged.beginConfirm()
    } catch (e) {
      staged.rollback()
      await safePairCancel(transport, sessionId, pollSecret)
      throw e
    }
    await new Promise((resolve) => setImmediate(resolve))
    if (input.cancelRequested()) {
      const outcome = await requestServerCancel()
      if (outcome !== 'confirmed') {
        staged.rollback()
        throw new SyncError('CANCELLED', 'Pairing was cancelled')
      }
    }

    // Confirm with the server. Confirmation is idempotent; a lost reply is
    // retried, and an ambiguous outcome is checked by probing the new token.
    let confirmState = 'ambiguous'
    let confirmError = null
    try {
      const confirmRes = await confirmWithRetry(transport, sessionId, pollSecret, sleep)
      if (confirmRes.status === 200) confirmState = 'confirmed'
      else if ((confirmRes.status === 400 && serverErrorFrom(confirmRes) === 'invalid_session') ||
               confirmRes.status === 409) confirmState = 'inactive'
    } catch (e) {
      confirmError = e
    }
    let cancelOutcome = null
    const resolveCancelOutcome = async () => {
      if (!input.cancelRequested()) return null
      if (cancelOutcome === null) cancelOutcome = await requestServerCancel()
      return cancelOutcome
    }
    if (confirmState !== 'confirmed') {
      const probe = await probeNewTokenViaTransport(transport, token, plan.profiles[0].id)
      if (probe === 'active') {
        confirmState = 'confirmed'
      } else {
        const co = await resolveCancelOutcome()
        if (co === 'cancelled' || (co === 'gone' && probe === 'inactive')) {
          // Cancellation won on the server before any durable confirmation.
          staged.rollback()
          throw new SyncError('CANCELLED', 'Pairing was cancelled')
        }
        if (confirmState === 'inactive' && probe === 'inactive') {
          if (existingServer && existingServer.token) {
            const oldState = await probeOldViaTransport(transport, existingServer.token, plan.profiles[0]?.id ?? null)
            if (oldState === 'revoked') {
              // Both registrations are definitely inactive: drop only the staged
              // transaction, keep existing live profiles, and allow a later re-pair.
              staged.rollback()
              if (input.cancelRequested() && co !== 'confirmed') throw new SyncError('CANCELLED', 'Pairing was cancelled')
              throw new SyncError('DEVICE_REVOKED', 'Both the old and new device registrations are inactive on the server')
            }
            if (oldState !== 'active') {
              throw new SyncError('CONFIRM_PENDING', 'The pairing could not be confirmed yet; it will be retried')
            }
          }
          staged.rollback()
          if (input.cancelRequested() && co !== 'confirmed') throw new SyncError('CANCELLED', 'Pairing was cancelled')
          if (confirmError) throw confirmError
          throw new SyncError('SESSION_LOST', 'The pairing session ended')
        }
      }
    }
    if (confirmState !== 'confirmed') {
      // Preserve the staged data and journal: a later launcher operation or
      // restart verifies the new device against the pinned server.
      if (confirmError && confirmError instanceof SyncError && confirmError.code === 'CERT_CHANGED') throw confirmError
      throw new SyncError('CONFIRM_PENDING', 'The pairing could not be confirmed yet; it will be retried')
    }

    // The replacement is confirmed/active: a later cancel line can never undo
    // this committed pair; stop listening to input before local commit.
    input.close()
    staged.markConfirmed()
    let commitInfo
    try {
      commitInfo = staged.commit()
    } catch (e) {
      // The new device may already be active: keep the durable journal for
      // recovery instead of revoking the new token or rolling back.
      if (e instanceof SyncError) throw e
      throw new SyncError('PROFILE_WRITE_FAILED', 'The device setup could not be saved')
    }

    if (commitInfo && commitInfo.oldToken) {
      // If /pair/inherit already proved the old token is revoked/inactive,
      // there is no old registration left to retire; otherwise use only the
      // dedicated paired-token retirement request (never unguarded self-revoke).
      let retirementComplete = oldKnownInactive === true
      if (!retirementComplete) {
        const retirement = await retireOldDevice(transport, commitInfo.oldToken, token, sleep)
        if (retirement.outcome === 'retired') {
          retirementComplete = true
        } else if (retirement.outcome === 'refused') {
          // The server transaction refused retirement and kept any active old
          // source registration untouched. If the old token is still active,
          // recovery restores the old working config without deleting profiles
          // or local edits and clears the journal so re-pairing can proceed.
          const recovery = await recoverConnectJournalHeld(deps, {
            timeoutMs: Number(options.requestTimeoutMs ?? 15_000),
            retirementRefused: retirement,
          })
          if (recovery && recovery.status === 'rolled-back') {
            if (recovery.oldInactive &&
                retirement.error !== 'replacement_inactive' && retirement.error !== 'replacement_pending') {
              // The replacement was verified active/non-pending while the old
              // token is already inactive: there is nothing left to retire.
              retirementComplete = true
            } else if (retirement.error === 'replacement_inactive' || retirement.error === 'replacement_pending') {
              throw new SyncError('DEVICE_REVOKED', 'The replacement registration is no longer active; the previous working setup was restored')
            } else {
              throw new SyncError('RETIRE_REFUSED', 'The server refused to retire the previous registration; the previous working setup was restored')
            }
          } else {
            throw new SyncError('REVOKE_PENDING', 'The device is paired, but the old registration could not be retired yet; it will be retried')
          }
        } else {
          // Lost/ambiguous reply: keep the new config and the durable revoking
          // journal; a later recovery retries the idempotent retirement request.
          throw new SyncError('REVOKE_PENDING', 'The device is paired, but the old registration could not be retired yet; it will be retried')
        }
      }
      if (retirementComplete) staged.finishRevoke()
    }

    emit({ event: 'done' })
    if (!json) log('Device paired and saved.')
    return staged.summary
  } finally {
    lock.release()
  }
  } finally {
    input.close()
  }
}
