#!/usr/bin/env node
/**
 * G-12 Live Web Confidential Driver.
 *
 * Loads the real compiled WebAssembly crypto core (`kodera_rs.js` + `kodera_rs_bg.wasm`),
 * imports real Web app discovery/verification helpers directly from
 * `apps/web/src/features/confidential/confidential-discovery-http.ts` via Node 22
 * `--experimental-transform-types` + `node:module` `registerHooks`, and talks over live HTTP `fetch`
 * to Core's `/confidential/*` API. Speaks newline-delimited JSON RPC over stdin/stdout.
 */

import { createHash, randomUUID, webcrypto } from 'node:crypto'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { registerHooks } from 'node:module'
import path from 'node:path'
import readline from 'node:readline'
import { fileURLToPath, pathToFileURL } from 'node:url'

if (!globalThis.crypto) {
  globalThis.crypto = webcrypto
}

const HERE = path.dirname(fileURLToPath(import.meta.url))
const REPO_ROOT = path.resolve(HERE, '../../../../..')
const CONFIDENTIAL_DIR = path.join(REPO_ROOT, 'apps/web/src/features/confidential')
const NATIVE_DIR = path.join(CONFIDENTIAL_DIR, 'native')

// Stub only the browser-only `../../api/client` module and add `.ts` resolution for
// relative imports so the real Web production TypeScript modules load verbatim in Node 22.
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (specifier === '../../api/client') {
      return {
        shortCircuit: true,
        url: 'data:text/javascript,export class ApiProblem extends Error {}; export function coreApi() { throw new Error("coreApi unused in live fetch driver"); }',
      }
    }
    if (specifier.startsWith('./') && !specifier.endsWith('.ts') && !specifier.endsWith('.js')) {
      return nextResolve(`${specifier}.ts`, context)
    }
    return nextResolve(specifier, context)
  },
})

const discoveryMod = await import(
  pathToFileURL(path.join(CONFIDENTIAL_DIR, 'confidential-discovery-http.ts')).href
)
const {
  parseConfidentialRoomDiscovery,
  crossSigningSecurityCode: webCrossSigningSecurityCode,
  verifyDiscoveredDevices: webVerifyDiscoveredDevices,
} = discoveryMod

const keyBackupMod = await import(
  pathToFileURL(path.join(CONFIDENTIAL_DIR, 'key-backup.worker.ts')).href
)
const {
  formatRecoveryKey: webFormatRecoveryKey,
  openBackup: webOpenBackup,
  parseKvkb1EnvelopeHeader: webParseKvkb1EnvelopeHeader,
} = keyBackupMod

const nativeMod = await import(pathToFileURL(path.join(NATIVE_DIR, 'kodera_rs.js')).href)
const {
  default: initializeNative,
  BrowserMlsDevice,
  BrowserConfidentialDevice,
  BrowserConfidentialRoom,
} = nativeMod

const wasmBytes = await readFile(path.join(NATIVE_DIR, 'kodera_rs_bg.wasm'))
await initializeNative({ module_or_path: wasmBytes })

const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { fatal: true })

function toHex(bytes) {
  return Buffer.from(bytes).toString('hex')
}

function fromHex(hex) {
  const buf = Buffer.from(hex, 'hex')
  const out = new Uint8Array(buf.byteLength)
  out.set(buf)
  return out
}

function toBase64(bytes) {
  return Buffer.from(bytes).toString('base64')
}

function fromBase64(b64) {
  const buf = Buffer.from(b64, 'base64')
  const out = new Uint8Array(buf.byteLength)
  out.set(buf)
  return out
}

function sha256Bytes(bytes) {
  const digest = createHash('sha256').update(bytes).digest()
  const out = new Uint8Array(digest.byteLength)
  out.set(digest)
  return out
}

function sha256Hex(bytes) {
  return createHash('sha256').update(bytes).digest('hex')
}

function uuidToBytes(uuid) {
  return fromHex(uuid.replaceAll('-', ''))
}

function wrapKwe1(vaultIdUuid, seed32, kdv1) {
  const vaultBytes = uuidToBytes(vaultIdUuid)
  const out = new Uint8Array(56 + kdv1.byteLength)
  out.set(encoder.encode('KWE1'), 0)
  out.set(vaultBytes, 4)
  out.set(seed32, 20)
  new DataView(out.buffer).setUint32(52, kdv1.byteLength, false)
  out.set(kdv1, 56)
  return out
}

function buildKdh1({
  recordId,
  accountId,
  organisationId,
  membershipId,
  publicKeyHex,
  nativeGeneration,
  sealedDeviceBytes,
  admissionOpId,
  admissionBodyBytes,
  deviceId,
  admissionResponseBytes,
}) {
  const obj = {
    version: 1,
    recordId,
    scope: [accountId, organisationId, membershipId, publicKeyHex],
    nativeGeneration,
    sealedSha256: sha256Hex(sealedDeviceBytes),
    admission: {
      operationId: admissionOpId,
      bodySha256: sha256Hex(admissionBodyBytes),
      deviceId,
      responseSha256: sha256Hex(admissionResponseBytes),
    },
    pending: null,
    publication: null,
  }
  const jsonBytes = encoder.encode(JSON.stringify(obj))
  const out = new Uint8Array(8 + jsonBytes.byteLength)
  out.set(encoder.encode('KDH1'), 0)
  new DataView(out.buffer).setUint32(4, jsonBytes.byteLength, false)
  out.set(jsonBytes, 8)
  return out
}

function encodeBackupVaultArchive({
  accountId,
  organisationId,
  membershipId,
  publicKeyHex,
  hostGeneration,
  recordId,
  kwe1Bytes,
  kdh1Bytes,
}) {
  const header = encoder.encode(
    JSON.stringify([
      'kodera-backup-vault',
      1,
      accountId,
      organisationId,
      membershipId,
      publicKeyHex,
      hostGeneration,
      recordId,
    ])
  )
  const kdh = kdh1Bytes ?? new Uint8Array(0)
  const out = new Uint8Array(8 + header.byteLength + kwe1Bytes.byteLength + kdh.byteLength)
  const dv = new DataView(out.buffer)
  dv.setUint32(0, header.byteLength, false)
  dv.setUint32(4, kwe1Bytes.byteLength, false)
  out.set(header, 8)
  out.set(kwe1Bytes, 8 + header.byteLength)
  out.set(kdh, 8 + header.byteLength + kwe1Bytes.byteLength)
  return out
}

function decodeBackupVaultArchive(archiveBytes) {
  if (archiveBytes.byteLength < 8) {
    throw new Error('Backup vault archive too short')
  }
  const dv = new DataView(archiveBytes.buffer, archiveBytes.byteOffset, archiveBytes.byteLength)
  const headerLen = dv.getUint32(0, false)
  const kweLen = dv.getUint32(4, false)
  const header = JSON.parse(decoder.decode(archiveBytes.subarray(8, 8 + headerLen)))
  if (!Array.isArray(header) || header[0] !== 'kodera-backup-vault' || header[1] !== 1) {
    throw new Error('Invalid kodera-backup-vault header')
  }
  const kwe = archiveBytes.subarray(8 + headerLen, 8 + headerLen + kweLen)
  if (decoder.decode(kwe.subarray(0, 4)) !== 'KWE1') {
    throw new Error('Missing KWE1 magic in backup vault')
  }
  const kdvLen = new DataView(kwe.buffer, kwe.byteOffset, kwe.byteLength).getUint32(52, false)
  const seed32 = new Uint8Array(kwe.subarray(20, 52))
  const kdv1 = new Uint8Array(kwe.subarray(56, 56 + kdvLen))
  const kdh1 = new Uint8Array(archiveBytes.subarray(8 + headerLen + kweLen))
  return {
    accountId: header[2],
    organisationId: header[3],
    membershipId: header[4],
    publicKeyHex: header[5],
    hostGeneration: header[6],
    recordId: header[7],
    kwe1: new Uint8Array(kwe),
    seed32,
    kdv1,
    kdh1,
  }
}

async function hkdfCrossSigningSeeds(seed32, organisationId, membershipId, deviceId) {
  const key = await webcrypto.subtle.importKey('raw', seed32, 'HKDF', false, ['deriveBits'])
  const salt = encoder.encode('kodera-cross-signing-seed-salt-v1')
  const info = encoder.encode(
    `kodera-cross-signing-seeds-v1\0${organisationId}\0${membershipId}\0${deviceId}`
  )
  const bits = new Uint8Array(
    await webcrypto.subtle.deriveBits({ name: 'HKDF', hash: 'SHA-256', salt, info }, key, 512)
  )
  return {
    masterSeed: bits.slice(0, 32),
    selfSigningSeed: bits.slice(32, 64),
  }
}

async function verifyEd25519(publicKeyBytes, signatureBytes, messageBytes) {
  try {
    const key = await webcrypto.subtle.importKey('raw', publicKeyBytes, { name: 'Ed25519' }, false, [
      'verify',
    ])
    return await webcrypto.subtle.verify({ name: 'Ed25519' }, key, signatureBytes, messageBytes)
  } catch {
    return false
  }
}

async function verifyRelaySignedRequest({
  operation,
  organisationId,
  membershipId,
  roomId,
  publicKey,
  requestBody,
}) {
  const parsed = JSON.parse(decoder.decode(requestBody))
  if (typeof parsed.signature !== 'string') {
    throw new Error('Missing signature in signed relay body')
  }
  const unsigned = Object.fromEntries(
    Object.entries(parsed)
      .filter(([k]) => k !== 'signature')
      .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
  )
  const transcript = JSON.stringify([operation, organisationId, membershipId, roomId, unsigned])
  const prefix = encoder.encode('kodera-e2ee-relay-v1\0')
  const tail = encoder.encode(transcript)
  const full = new Uint8Array(prefix.byteLength + tail.byteLength)
  full.set(prefix, 0)
  full.set(tail, prefix.byteLength)
  const ok = await verifyEd25519(publicKey, fromBase64(parsed.signature), full)
  if (!ok) {
    throw new Error(`Ed25519 verification failed for ${operation}`)
  }
  return parsed
}

async function pbkdf2Sha512(passphrase, salt, iterations) {
  const key = await webcrypto.subtle.importKey(
    'raw',
    encoder.encode(passphrase),
    'PBKDF2',
    false,
    ['deriveBits']
  )
  return new Uint8Array(
    await webcrypto.subtle.deriveBits(
      { name: 'PBKDF2', hash: 'SHA-512', salt, iterations },
      key,
      256
    )
  )
}

async function coreRequest({
  origin,
  bearerToken,
  method,
  routePath,
  bodyBytes = null,
  idempotencyKey = null,
}) {
  const headers = {
    Authorization: `Bearer ${bearerToken}`,
  }
  if (bodyBytes !== null) {
    headers['Content-Type'] = 'application/json'
  }
  if (idempotencyKey !== null) {
    headers['Idempotency-Key'] = idempotencyKey
  }
  const response = await fetch(`${origin}${routePath}`, {
    method,
    headers,
    body: bodyBytes !== null ? Buffer.from(bodyBytes) : undefined,
    redirect: 'manual',
  })
  const rawBytes = new Uint8Array(await response.arrayBuffer())
  let parsed = null
  if (rawBytes.byteLength > 0) {
    try {
      parsed = JSON.parse(decoder.decode(rawBytes))
    } catch {
      parsed = null
    }
  }
  return {
    status: response.status,
    rawBytes,
    json: parsed,
    headers: Object.fromEntries(response.headers.entries()),
  }
}

// Driver session state
let ctx = null
let devHandle = null
let roomHandle = null
let roomCursor = 0
let roomGeneration = 0
let roomSealed = null

function makeDeviceHost() {
  return {
    checkCurrent: () => true,
    async compareAndSwapDevice(metadataJson, sealedDevice) {
      const meta = JSON.parse(metadataJson)
      const copy = new Uint8Array(sealedDevice.byteLength)
      copy.set(sealedDevice)
      const digest = sha256Hex(copy)
      if (digest !== meta.sealedDeviceSha256) {
        throw new Error('device digest mismatch')
      }
      ctx.sealedDevice = copy
      ctx.nativeGeneration = meta.deviceGeneration
      ctx.hostGeneration = Math.max(ctx.hostGeneration + 1, meta.deviceGeneration)
      return { deviceGeneration: meta.deviceGeneration, sealedDeviceSha256: digest }
    },
  }
}

function makeRoomHost() {
  return {
    checkCurrent: () => true,
    async compareAndSwapInitialRoom(metadataJson, sealedDevice, sealedRoom) {
      const meta = JSON.parse(metadataJson)
      const devCopy = new Uint8Array(sealedDevice.byteLength)
      devCopy.set(sealedDevice)
      const roomCopy = new Uint8Array(sealedRoom.byteLength)
      roomCopy.set(sealedRoom)
      const devSha = sha256Hex(devCopy)
      const roomSha = sha256Hex(roomCopy)
      if (devSha !== meta.sealedDeviceSha256 || roomSha !== meta.sealedRoomSha256) {
        throw new Error('initial room digest mismatch')
      }
      ctx.sealedDevice = devCopy
      ctx.nativeGeneration = meta.deviceGeneration
      ctx.hostGeneration = Math.max(ctx.hostGeneration + 1, meta.deviceGeneration)
      roomSealed = roomCopy
      roomGeneration = meta.roomGeneration
      return {
        deviceGeneration: meta.deviceGeneration,
        roomGeneration: meta.roomGeneration,
        sealedDeviceSha256: devSha,
        sealedRoomSha256: roomSha,
      }
    },
    async compareAndSwapRoom(metadataJson, sealedRoom, pendingSends) {
      const meta = JSON.parse(metadataJson)
      const roomCopy = new Uint8Array(sealedRoom.byteLength)
      roomCopy.set(sealedRoom)
      const roomSha = sha256Hex(roomCopy)
      if (roomSha !== meta.sealedRoomSha256) {
        throw new Error('room digest mismatch')
      }
      const first = pendingSends[0] ?? null
      const pendingId = first ? first.id : null
      const pendingSha = first ? sha256Hex(first.ciphertext) : null
      roomSealed = roomCopy
      roomGeneration = meta.roomGeneration
      return {
        roomGeneration: meta.roomGeneration,
        sealedRoomSha256: roomSha,
        pendingSendId: pendingId,
        pendingSendSha256: pendingSha,
      }
    },
  }
}

async function handleInitDevice(req) {
  const { origin, organisationId, accountId, membershipId, bearerToken, vaultDir, displayName } = req
  await mkdir(vaultDir, { recursive: true })

  const vaultId = randomUUID()
  const seed32 = webcrypto.getRandomValues(new Uint8Array(32))
  let initialKdv1 = null

  const bootstrapHost = {
    checkCurrent: () => true,
    async compareAndSwapDevice(metadataText, sealed) {
      const meta = JSON.parse(metadataText)
      const copy = new Uint8Array(sealed.byteLength)
      copy.set(sealed)
      initialKdv1 = copy
      const digest = sha256Bytes(copy)
      const ack = new Uint8Array(192)
      let offset = 0
      const write = (chunk) => {
        ack.set(chunk, offset)
        offset += chunk.byteLength
      }
      write(encoder.encode('KDA1'))
      write(encoder.encode(accountId))
      write(encoder.encode(organisationId))
      write(encoder.encode(membershipId))
      write(fromHex(meta.devicePublicKey))
      const genBuf = new ArrayBuffer(16)
      const dv = new DataView(genBuf)
      dv.setBigUint64(0, BigInt(meta.expectedGeneration), false)
      dv.setBigUint64(8, BigInt(meta.generation), false)
      write(new Uint8Array(genBuf))
      write(digest)
      return ack
    },
  }

  const mlsBootstrap = new BrowserMlsDevice(bootstrapHost, accountId, organisationId, membershipId)
  await mlsBootstrap.createDevice(encoder.encode(displayName || 'web-device'), seed32, true)
  const pubRaw = mlsBootstrap.publicKey()
  const publicKey = new Uint8Array(pubRaw.byteLength)
  publicKey.set(pubRaw)
  const publicKeyHex = toHex(publicKey)
  const regReqBytes = new Uint8Array(mlsBootstrap.registrationRequest())
  mlsBootstrap.close()
  mlsBootstrap.free()

  if (!initialKdv1) {
    throw new Error('Missing initial KDV1')
  }

  const regOpId = randomUUID()
  const regRes = await coreRequest({
    origin,
    bearerToken,
    method: 'POST',
    routePath: `/api/v1/organisations/${organisationId}/confidential/devices`,
    bodyBytes: regReqBytes,
    idempotencyKey: regOpId,
  })
  if (regRes.status !== 201) {
    throw new Error(`register-device failed: HTTP ${regRes.status} ${decoder.decode(regRes.rawBytes)}`)
  }
  const deviceId = regRes.json.deviceId

  ctx = {
    origin,
    organisationId,
    accountId,
    membershipId,
    bearerToken,
    vaultDir,
    vaultId,
    deviceId,
    seed32,
    publicKey,
    publicKeyHex,
    sealedDevice: initialKdv1,
    nativeGeneration: 1,
    hostGeneration: 1,
    recordId: randomUUID(),
    admissionOpId: regOpId,
    admissionBodyBytes: regReqBytes,
    admissionResponseBytes: regRes.rawBytes,
    fenced: false,
  }

  // Admit device via real WASM BrowserConfidentialDevice
  const admitActor = new BrowserConfidentialDevice(
    makeDeviceHost(),
    accountId,
    organisationId,
    membershipId,
    deviceId
  )
  const admitted = await admitActor.admitDevice(publicKey, 1, initialKdv1, seed32)
  ctx.sealedDevice = new Uint8Array(admitted.sealedDevice)
  ctx.nativeGeneration = admitted.generation
  admitActor.close()
  admitActor.free()

  // Open persistent BrowserConfidentialDevice handle
  devHandle = new BrowserConfidentialDevice(
    makeDeviceHost(),
    accountId,
    organisationId,
    membershipId,
    deviceId
  )
  await devHandle.openDevice(
    publicKey,
    ctx.nativeGeneration,
    wrapKwe1(vaultId, seed32, ctx.sealedDevice),
    null
  )

  // Prepare & publish KeyPackage
  const pkg = await devHandle.prepareKeyPackage()
  ctx.sealedDevice = new Uint8Array(pkg.sealedDevice)
  ctx.nativeGeneration = pkg.generation
  const kpRes = await coreRequest({
    origin,
    bearerToken,
    method: 'POST',
    routePath: `/api/v1/organisations/${organisationId}/confidential/key-packages`,
    bodyBytes: pkg.requestBody,
    idempotencyKey: randomUUID(),
  })
  if (kpRes.status !== 201) {
    throw new Error(`publish-key-package failed: HTTP ${kpRes.status} ${decoder.decode(kpRes.rawBytes)}`)
  }

  // Derive cross-signing verification bundle (revision 1) & publish
  const { masterSeed, selfSigningSeed } = await hkdfCrossSigningSeeds(
    seed32,
    organisationId,
    membershipId,
    deviceId
  )
  const bundleOut = devHandle.prepareVerificationBundle(1, masterSeed, selfSigningSeed)
  const vbRes = await coreRequest({
    origin,
    bearerToken,
    method: 'POST',
    routePath: `/api/v1/organisations/${organisationId}/confidential/verification-bundles`,
    bodyBytes: bundleOut.requestBody,
    idempotencyKey: randomUUID(),
  })
  if (vbRes.status !== 201) {
    throw new Error(
      `publish-verification-bundle failed: HTTP ${vbRes.status} ${decoder.decode(vbRes.rawBytes)}`
    )
  }

  const masterKey = new Uint8Array(bundleOut.masterKey)
  const masterKeyB64 = toBase64(masterKey)
  // Compute 8x4 security code via REAL Web app export `confidential-discovery-http.ts`.
  const code = Array.from(await webCrossSigningSecurityCode(organisationId, deviceId, masterKeyB64))
  ctx.masterKey = masterKey
  ctx.securityCode = code

  await writeFile(
    path.join(vaultDir, 'web_meta.json'),
    JSON.stringify({
      vaultId,
      deviceId,
      publicKeyHex,
      nativeGeneration: ctx.nativeGeneration,
      hostGeneration: ctx.hostGeneration,
    })
  )

  return {
    deviceId,
    publicKeyHex,
    signingKeyB64: toBase64(publicKey),
    masterKeyB64,
    securityCode: code,
    nativeGeneration: ctx.nativeGeneration,
    hostGeneration: ctx.hostGeneration,
    vaultId,
  }
}

async function handleDiscoverRoom(req) {
  const { roomId } = req
  const res = await coreRequest({
    origin: ctx.origin,
    bearerToken: ctx.bearerToken,
    method: 'GET',
    routePath: `/api/v1/organisations/${ctx.organisationId}/confidential/rooms/${roomId}/discovery?deviceId=${ctx.deviceId}`,
  })
  if (res.status !== 200) {
    throw new Error(`discover-room failed: HTTP ${res.status} ${decoder.decode(res.rawBytes)}`)
  }
  // Parse & verify via REAL Web production exports (`confidential-discovery-http.ts`).
  const discovery = parseConfidentialRoomDiscovery(res.json)
  const verified = await webVerifyDiscoveredDevices(ctx.organisationId, discovery)
  const bundleById = new Map(discovery.verificationBundles.map((b) => [b.deviceId, b]))
  const devices = {}
  for (const item of verified) {
    const bundle = bundleById.get(item.deviceId)
    devices[item.deviceId] = {
      state: item.state,
      revision: item.revision,
      signingKeyB64: bundle?.signingKey ?? null,
      masterKeyB64: bundle?.masterKey ?? null,
      securityCode: item.code ? Array.from(item.code) : null,
    }
  }
  return {
    epoch: discovery.epoch,
    rekeyRequired: discovery.rekeyRequired,
    deviceIds: Array.from(discovery.deviceIds),
    devices,
  }
}

async function handleCreateRoom(req) {
  const { channelId } = req
  const body = devHandle.signCreateRoom(channelId, 'io.kodera.mls.v1')
  const res = await coreRequest({
    origin: ctx.origin,
    bearerToken: ctx.bearerToken,
    method: 'POST',
    routePath: `/api/v1/organisations/${ctx.organisationId}/confidential/rooms`,
    bodyBytes: body,
    idempotencyKey: randomUUID(),
  })
  if (res.status !== 201) {
    throw new Error(`create-room failed: HTTP ${res.status} ${decoder.decode(res.rawBytes)}`)
  }
  const roomId = res.json.roomId
  roomCursor = 0

  roomHandle = new BrowserConfidentialRoom(
    makeRoomHost(),
    ctx.accountId,
    ctx.organisationId,
    ctx.membershipId,
    roomId,
    ctx.deviceId
  )
  const created = await roomHandle.createRoom(
    ctx.publicKey,
    ctx.nativeGeneration,
    ctx.sealedDevice,
    ctx.seed32,
    []
  )
  ctx.sealedDevice = new Uint8Array(created.sealedDevice)
  ctx.nativeGeneration = created.deviceGeneration
  roomSealed = new Uint8Array(created.sealedRoom)
  roomGeneration = created.generation

  // Re-open devHandle at updated native generation so future device ops (e.g. backup) match.
  devHandle.close()
  devHandle.free()
  devHandle = new BrowserConfidentialDevice(
    makeDeviceHost(),
    ctx.accountId,
    ctx.organisationId,
    ctx.membershipId,
    ctx.deviceId
  )
  await devHandle.openDevice(
    ctx.publicKey,
    ctx.nativeGeneration,
    wrapKwe1(ctx.vaultId, ctx.seed32, ctx.sealedDevice),
    null
  )

  return {
    roomId,
    epoch: roomHandle.epoch(),
    nativeGeneration: ctx.nativeGeneration,
  }
}

async function handleAdmitMember(req) {
  const { roomId, targetDeviceId, currentRoster } = req
  const epoch = roomHandle.epoch()
  const claimBody = devHandle.signClaimKeyPackage(roomId, targetDeviceId, epoch)
  const claimRes = await coreRequest({
    origin: ctx.origin,
    bearerToken: ctx.bearerToken,
    method: 'POST',
    routePath: `/api/v1/organisations/${ctx.organisationId}/confidential/rooms/${roomId}/key-packages/claims`,
    bodyBytes: claimBody,
    idempotencyKey: randomUUID(),
  })
  if (claimRes.status !== 200) {
    throw new Error(
      `claim-key-package failed: HTTP ${claimRes.status} ${decoder.decode(claimRes.rawBytes)}`
    )
  }
  const claimed = claimRes.json
  const peerPublicKey = fromBase64(claimed.signingKey)
  const peerKeyPackage = fromBase64(claimed.keyPackage)

  const rosterArg = currentRoster.map((entry) => ({
    deviceId: entry.deviceId,
    publicKey: fromHex(entry.publicKeyHex),
  }))

  const staged = await roomHandle.addMembers(
    [
      {
        deviceId: claimed.deviceId,
        publicKey: peerPublicKey,
        keyPackage: peerKeyPackage,
      },
    ],
    rosterArg
  )

  const commitRes = await coreRequest({
    origin: ctx.origin,
    bearerToken: ctx.bearerToken,
    method: 'POST',
    routePath: `/api/v1/organisations/${ctx.organisationId}/confidential/rooms/${roomId}/commits`,
    bodyBytes: staged.commitRequestBody,
    idempotencyKey: staged.pendingCommitId,
  })
  if (commitRes.status !== 201) {
    throw new Error(
      `commit-epoch (add) failed: HTTP ${commitRes.status} ${decoder.decode(commitRes.rawBytes)}`
    )
  }

  await roomHandle.confirmPendingCommit(staged.pendingCommitId, commitRes.json.commitSequence)
  roomCursor = Math.max(roomCursor, commitRes.json.commitSequence)

  return {
    epoch: roomHandle.epoch(),
    commitSequence: commitRes.json.commitSequence,
    commitSha256: commitRes.json.commitSha256,
  }
}

async function handleSendMessage(req) {
  const { roomId, text } = req
  const payload = encoder.encode(JSON.stringify({ v: 1, text, attachments: [] }))
  const sealed = await roomHandle.sealMessage(payload)
  const res = await coreRequest({
    origin: ctx.origin,
    bearerToken: ctx.bearerToken,
    method: 'POST',
    routePath: `/api/v1/organisations/${ctx.organisationId}/confidential/rooms/${roomId}/envelopes`,
    bodyBytes: sealed.sendRequestBody,
    idempotencyKey: randomUUID(),
  })
  if (res.status !== 201) {
    throw new Error(
      `send-application failed: HTTP ${res.status} ${decoder.decode(res.rawBytes)}`
    )
  }
  return {
    envelopeId: res.json.envelopeId,
    sequence: res.json.sequence,
    epoch: res.json.epoch,
    ciphertextB64: toBase64(sealed.ciphertext),
  }
}

async function handleSealLocalMessage(req) {
  const { text } = req
  const payload = encoder.encode(JSON.stringify({ v: 1, text, attachments: [] }))
  const sealed = await roomHandle.sealMessage(payload)
  return {
    epoch: sealed.epoch,
    ciphertextB64: toBase64(sealed.ciphertext),
  }
}

async function handleSync(req) {
  const { roomId, roster } = req
  const keyByDevice = new Map(roster.map((r) => [r.deviceId, fromHex(r.publicKeyHex)]))
  const rosterArg = roster.map((r) => ({
    deviceId: r.deviceId,
    publicKey: fromHex(r.publicKeyHex),
  }))

  const messages = []
  let commitsApplied = 0
  let safety = 0

  while (safety++ < 64) {
    const res = await coreRequest({
      origin: ctx.origin,
      bearerToken: ctx.bearerToken,
      method: 'GET',
      routePath: `/api/v1/organisations/${ctx.organisationId}/confidential/rooms/${roomId}/envelopes?deviceId=${ctx.deviceId}&after=${roomCursor}`,
    })
    if (res.status !== 200) {
      throw new Error(`list-envelopes failed: HTTP ${res.status} ${decoder.decode(res.rawBytes)}`)
    }
    const page = res.json
    for (const env of page.envelopes) {
      if (env.sequence <= roomCursor) continue
      if (env.kind === 'welcome') {
        roomCursor = env.sequence
        continue
      }
      if (env.kind === 'commit') {
        if (env.senderDeviceId === ctx.deviceId && env.epoch <= roomHandle.epoch()) {
          roomCursor = env.sequence
          continue
        }
        await roomHandle.applyCommit(fromBase64(env.ciphertext), env.sequence, rosterArg)
        commitsApplied += 1
        roomCursor = env.sequence
        continue
      }
      if (env.kind === 'application') {
        if (env.senderDeviceId === ctx.deviceId) {
          roomCursor = env.sequence
          continue
        }
        const senderKey = keyByDevice.get(env.senderDeviceId)
        if (!senderKey) {
          throw new Error(`Unknown senderDeviceId in roster: ${env.senderDeviceId}`)
        }
        const opened = await roomHandle.openMessage(
          senderKey,
          env.epoch,
          fromBase64(env.ciphertext),
          env.sequence
        )
        await roomHandle.acknowledgeDelivery(env.sequence)
        const parsed = JSON.parse(decoder.decode(opened.plaintext))
        messages.push({
          sequence: env.sequence,
          epoch: env.epoch,
          senderDeviceId: env.senderDeviceId,
          text: parsed.text,
        })
        roomCursor = env.sequence
      }
    }
    if (page.atHead || page.envelopes.length === 0) {
      break
    }
  }

  return {
    epoch: roomHandle.epoch(),
    cursor: roomCursor,
    messages,
    commitsApplied,
  }
}

async function handleRemoveMember(req) {
  const { roomId, targetDeviceId, currentRoster } = req
  const rosterArg = currentRoster.map((r) => ({
    deviceId: r.deviceId,
    publicKey: fromHex(r.publicKeyHex),
  }))
  const staged = await roomHandle.removeMembers([targetDeviceId], rosterArg)
  const commitRes = await coreRequest({
    origin: ctx.origin,
    bearerToken: ctx.bearerToken,
    method: 'POST',
    routePath: `/api/v1/organisations/${ctx.organisationId}/confidential/rooms/${roomId}/commits`,
    bodyBytes: staged.commitRequestBody,
    idempotencyKey: staged.pendingCommitId,
  })
  if (commitRes.status !== 201) {
    throw new Error(
      `commit-epoch (remove) failed: HTTP ${commitRes.status} ${decoder.decode(commitRes.rawBytes)}`
    )
  }
  await roomHandle.confirmPendingCommit(staged.pendingCommitId, commitRes.json.commitSequence)
  roomCursor = Math.max(roomCursor, commitRes.json.commitSequence)

  return {
    epoch: roomHandle.epoch(),
    commitSequence: commitRes.json.commitSequence,
    commitSha256: commitRes.json.commitSha256,
  }
}

async function handlePublishKeyBackup(req) {
  const { backupEpoch, mode, passphrase, iterations = 600000 } = req
  if (!devHandle || ctx.fenced) {
    throw new Error('Cannot publish backup from fenced/closed device incarnation')
  }
  const hostGen = Math.max(ctx.hostGeneration, ctx.nativeGeneration + 1)
  const kwe1 = wrapKwe1(ctx.vaultId, ctx.seed32, ctx.sealedDevice)
  const kdh1 = buildKdh1({
    recordId: ctx.recordId,
    accountId: ctx.accountId,
    organisationId: ctx.organisationId,
    membershipId: ctx.membershipId,
    publicKeyHex: ctx.publicKeyHex,
    nativeGeneration: ctx.nativeGeneration,
    sealedDeviceBytes: ctx.sealedDevice,
    admissionOpId: ctx.admissionOpId,
    admissionBodyBytes: ctx.admissionBodyBytes,
    deviceId: ctx.deviceId,
    admissionResponseBytes: ctx.admissionResponseBytes,
  })
  const archive = encodeBackupVaultArchive({
    accountId: ctx.accountId,
    organisationId: ctx.organisationId,
    membershipId: ctx.membershipId,
    publicKeyHex: ctx.publicKeyHex,
    hostGeneration: hostGen,
    recordId: ctx.recordId,
    kwe1Bytes: kwe1,
    kdh1Bytes: kdh1,
  })

  let capsule
  let recoveryKey = null
  if (mode === 'passphrase') {
    const salt = webcrypto.getRandomValues(new Uint8Array(16))
    const secret32 = await pbkdf2Sha512(passphrase, salt, iterations)
    capsule = devHandle.sealKvkb1Capsule(
      ctx.accountId,
      backupEpoch,
      'passphrase',
      iterations,
      secret32,
      salt,
      archive
    )
  } else if (mode === 'recovery-key') {
    const rawKey = webcrypto.getRandomValues(new Uint8Array(32))
    recoveryKey = await webFormatRecoveryKey(rawKey)
    capsule = devHandle.sealKvkb1Capsule(
      ctx.accountId,
      backupEpoch,
      'recovery-key',
      0,
      rawKey,
      null,
      archive
    )
  } else {
    throw new Error(`Unsupported backup mode: ${mode}`)
  }

  const signedBody = devHandle.signPublishKeyBackup(backupEpoch, capsule, ctx.accountId)
  const res = await coreRequest({
    origin: ctx.origin,
    bearerToken: ctx.bearerToken,
    method: 'POST',
    routePath: `/api/v1/organisations/${ctx.organisationId}/confidential/key-backup`,
    bodyBytes: signedBody,
    idempotencyKey: randomUUID(),
  })
  if (res.status !== 201) {
    throw new Error(
      `publish-key-backup failed: HTTP ${res.status} ${decoder.decode(res.rawBytes)}`
    )
  }
  return {
    backupEpoch: res.json.backupEpoch,
    kdfKind: res.json.kdfKind,
    iterations: res.json.iterations,
    capsuleSha256: res.json.capsuleSha256,
    recoveryKey,
    expectedDeviceKeyHex: ctx.publicKeyHex,
    expectedNativeGeneration: ctx.nativeGeneration,
    vaultId: ctx.vaultId,
    deviceId: ctx.deviceId,
    masterKeyB64: toBase64(ctx.masterKey),
    securityCode: ctx.securityCode,
  }
}

async function handleFenceIncarnation() {
  if (roomHandle) {
    roomHandle.close()
    roomHandle.free()
    roomHandle = null
  }
  if (devHandle) {
    devHandle.close()
    devHandle.free()
    devHandle = null
  }
  let fencedMarkerPath = null
  if (ctx) {
    ctx.seed32.fill(0)
    if (ctx.sealedDevice) {
      ctx.sealedDevice.fill(0)
      ctx.sealedDevice = null
    }
    if (ctx.kdv1) {
      ctx.kdv1.fill(0)
      ctx.kdv1 = null
    }
    if (ctx.masterKey) {
      ctx.masterKey.fill(0)
      ctx.masterKey = null
    }
    ctx.fenced = true
    fencedMarkerPath = path.join(ctx.vaultDir, 'fenced.json')
    await writeFile(
      fencedMarkerPath,
      JSON.stringify({
        fenced: true,
        fencedAt: new Date().toISOString(),
        deviceId: ctx.deviceId,
        organisationId: ctx.organisationId,
      })
    )
  }
  return { fenced: true, fencedMarkerPath }
}

/**
 * S6c: Restore a cross-platform KVKB1 backup into a FRESH WASM `BrowserConfidentialDevice`,
 * unlock its real Ed25519 signing identity from `KWE1`+`KDV1`, sign a real relay verification
 * bundle statement with the restored WASM device, and cryptographically verify its Ed25519
 * signature against the original `expectedDeviceKeyHex`.
 */
async function handleRestoreKeyBackup(req) {
  const {
    origin,
    organisationId,
    accountId,
    membershipId,
    bearerToken,
    expectedBackupEpoch,
    mode,
    passphrase,
    recoveryKey,
    expectedDeviceKeyHex,
    expectedNativeGeneration,
    deviceId,
    fencedIncarnationMarkerPath,
    expectedFencedDeviceId,
  } = req

  if (!fencedIncarnationMarkerPath || !expectedFencedDeviceId) {
    throw new Error('missing fencedIncarnationMarkerPath or expectedFencedDeviceId')
  }
  const markerRaw = await readFile(fencedIncarnationMarkerPath, 'utf8')
  const marker = JSON.parse(markerRaw)
  if (
    marker.fenced !== true ||
    marker.deviceId !== expectedFencedDeviceId ||
    marker.organisationId !== organisationId
  ) {
    throw new Error(
      `refusing restore: prior incarnation tombstone identity mismatch at ${fencedIncarnationMarkerPath}`
    )
  }

  const res = await coreRequest({
    origin,
    bearerToken,
    method: 'GET',
    routePath: `/api/v1/organisations/${organisationId}/confidential/key-backup`,
  })
  if (res.status !== 200) {
    throw new Error(`get-key-backup failed: HTTP ${res.status} ${decoder.decode(res.rawBytes)}`)
  }
  const capsule = fromBase64(res.json.capsule)
  if (sha256Hex(capsule) !== res.json.capsuleSha256) {
    throw new Error('capsuleSha256 mismatch on fetched backup')
  }

  // 1. Pre-PBKDF2 KVKB1 header inspection via REAL Web app `key-backup.worker.ts`.
  const parsedHeader = webParseKvkb1EnvelopeHeader(capsule)
  if (parsedHeader.organisationId !== organisationId || parsedHeader.accountId !== accountId) {
    throw new Error('KVKB1 header principal mismatch')
  }
  if (parsedHeader.backupEpoch !== expectedBackupEpoch) {
    throw new Error(`KVKB1 header epoch ${parsedHeader.backupEpoch} != ${expectedBackupEpoch}`)
  }

  // 2. Decrypt KVKB1 capsule via REAL Web app `key-backup.worker.ts` `openBackup`.
  const openOpts =
    mode === 'passphrase'
      ? { kind: 'passphrase', passphrase }
      : { kind: 'recovery-key', recoveryKey }
  const archiveBytes = await webOpenBackup(
    { organisationId, accountId, backupEpoch: expectedBackupEpoch },
    capsule,
    openOpts
  )
  const decoded = decodeBackupVaultArchive(archiveBytes)
  if (decoded.publicKeyHex !== expectedDeviceKeyHex) {
    throw new Error(
      `Restored publicKeyHex ${decoded.publicKeyHex} != expected ${expectedDeviceKeyHex}`
    )
  }
  if (decoded.kdh1.byteLength < 8 || decoder.decode(decoded.kdh1.subarray(0, 4)) !== 'KDH1') {
    throw new Error('Restored backup archive missing valid KDH1 device record')
  }

  // 3. Open a FRESH WASM `BrowserConfidentialDevice` from the restored KWE1+KDV1 checkpoint!
  const restoreHost = {
    checkCurrent: () => true,
    async compareAndSwapDevice(metadataJson, sealedDevice) {
      const meta = JSON.parse(metadataJson)
      return {
        deviceGeneration: meta.deviceGeneration,
        sealedDeviceSha256: sha256Hex(sealedDevice),
      }
    },
  }
  const restoredDev = new BrowserConfidentialDevice(
    restoreHost,
    accountId,
    organisationId,
    membershipId,
    deviceId
  )
  try {
    const expectedPubKey = fromHex(expectedDeviceKeyHex)
    await restoredDev.openDevice(expectedPubKey, expectedNativeGeneration, decoded.kwe1, null)
    const restoredPubKey = new Uint8Array(restoredDev.publicKey())
    const restoredPubKeyHex = toHex(restoredPubKey)
    if (restoredPubKeyHex !== expectedDeviceKeyHex) {
      throw new Error(
        `WASM openDevice publicKey mismatch: ${restoredPubKeyHex} != ${expectedDeviceKeyHex}`
      )
    }

    // 4. Sign a real relay statement with the restored WASM device and verify its Ed25519 signature!
    const { masterSeed, selfSigningSeed } = await hkdfCrossSigningSeeds(
      decoded.seed32,
      organisationId,
      membershipId,
      deviceId
    )
    const bundleOut = restoredDev.prepareVerificationBundle(2, masterSeed, selfSigningSeed)
    await verifyRelaySignedRequest({
      operation: 'publish-verification-bundle',
      organisationId,
      membershipId,
      roomId: null,
      publicKey: expectedPubKey,
      requestBody: bundleOut.requestBody,
    })

    const restoredMasterKey = new Uint8Array(bundleOut.masterKey)
    const restoredMasterKeyB64 = toBase64(restoredMasterKey)
    const restoredSecurityCode = Array.from(
      await webCrossSigningSecurityCode(organisationId, deviceId, restoredMasterKeyB64)
    )

    return {
      restoredPublicKeyHex: restoredPubKeyHex,
      restoredMasterKeyB64,
      restoredSecurityCode,
      headerKdfKind: parsedHeader.kdfKind,
      headerIterations: parsedHeader.iterations,
      wasmRestoredDeviceVerified: true,
    }
  } finally {
    restoredDev.close()
    restoredDev.free()
  }
}

async function dispatch(req) {
  switch (req.op) {
    case 'init_device':
      return await handleInitDevice(req)
    case 'discover_room':
      return await handleDiscoverRoom(req)
    case 'create_room':
      return await handleCreateRoom(req)
    case 'admit_member':
      return await handleAdmitMember(req)
    case 'send_message':
      return await handleSendMessage(req)
    case 'seal_local_message':
      return await handleSealLocalMessage(req)
    case 'sync':
      return await handleSync(req)
    case 'remove_member':
      return await handleRemoveMember(req)
    case 'publish_key_backup':
      return await handlePublishKeyBackup(req)
    case 'fence_incarnation':
      return await handleFenceIncarnation()
    case 'restore_key_backup':
      return await handleRestoreKeyBackup(req)
    case 'shutdown':
      if (roomHandle) {
        roomHandle.close()
        roomHandle.free()
        roomHandle = null
      }
      if (devHandle) {
        devHandle.close()
        devHandle.free()
        devHandle = null
      }
      return { bye: true }
    default:
      throw new Error(`Unknown op: ${req.op}`)
  }
}

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
for await (const line of rl) {
  const trimmed = line.trim()
  if (!trimmed) continue
  let req
  try {
    req = JSON.parse(trimmed)
  } catch (err) {
    process.stdout.write(JSON.stringify({ ok: false, error: `Invalid JSON: ${err}` }) + '\n')
    continue
  }
  try {
    const result = await dispatch(req)
    process.stdout.write(JSON.stringify({ ok: true, ...result }) + '\n')
    if (req.op === 'shutdown') {
      break
    }
  } catch (err) {
    const message = err instanceof Error ? `${err.name}: ${err.message}` : String(err)
    process.stdout.write(JSON.stringify({ ok: false, error: message }) + '\n')
  }
}
