// @vitest-environment node
import { createHash, webcrypto } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { clearLocalSessionStorage } from '../../auth/localSession'
import { createTestVaultIndexedDb } from '../espace/matrix/testVaultIdb'
import { openBackup, sealBackup } from './key-backup.worker'
import { createRoomEpochHandoff } from './collab-crypto-handoff.worker'
import { createCollabCryptoSessionPort } from './collab-crypto.worker'
import { createConfidentialCollabCipherFromPort } from './collab-crypto-client'
import { createMediaCryptoSessionPort, createSFrameMediaSession } from './media-crypto.worker'
import {
  initializeConfidentialState,
  type ConfidentialScope,
  type ConfidentialStateStore,
} from './local-state'
import initializeNative, {
  BrowserConfidentialDevice,
  BrowserConfidentialRoom,
  BrowserMlsDevice,
} from './native/kodera_rs.js'

const ORG_ID = '01950000-0000-7000-8000-0000000000a1'
const ROOM_ID = '01950000-0000-7000-8000-0000000000a3'
const ALT_ROOM_ID = '01950000-0000-7000-8000-0000000000a4'
const CHANNEL_ID = '01950000-0000-7000-8000-0000000000a9'
const OWNER_ALICE = '01950000-0000-7000-8000-0000000000b1'
const MEMBER_ALICE = '01950000-0000-7000-8000-0000000000c1'
const DEVICE_ALICE = '01950000-0000-7000-8000-0000000000d1'
const OWNER_BOB = '01950000-0000-7000-8000-0000000000b2'
const MEMBER_BOB = '01950000-0000-7000-8000-0000000000c2'
const DEVICE_BOB = '01950000-0000-7000-8000-0000000000d2'
const OWNER_CAROL = '01950000-0000-7000-8000-0000000000b3'
const MEMBER_CAROL = '01950000-0000-7000-8000-0000000000c3'
const DEVICE_CAROL = '01950000-0000-7000-8000-0000000000d3'

const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { fatal: true })

function toHex(bytes: Uint8Array): string {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
}

function fromBase64(b64: string): Uint8Array<ArrayBuffer> {
  const raw = Buffer.from(b64, 'base64')
  const out = new Uint8Array(raw.byteLength)
  out.set(raw)
  return out
}

function randomUuidV4Bytes(): Uint8Array<ArrayBuffer> {
  const bytes = webcrypto.getRandomValues(new Uint8Array(16))
  bytes[6] = ((bytes[6] ?? 0) & 0x0f) | 0x40
  bytes[8] = ((bytes[8] ?? 0) & 0x3f) | 0x80
  return bytes
}

function wrapKwe1(
  vaultIdBytes: Uint8Array,
  seed: Uint8Array,
  kdv1: Uint8Array
): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(56 + kdv1.byteLength)
  out.set(encoder.encode('KWE1'), 0)
  out.set(vaultIdBytes, 4)
  out.set(seed, 20)
  new DataView(out.buffer).setUint32(52, kdv1.byteLength, false)
  out.set(kdv1, 56)
  return out
}

async function sha256Bytes(bytes: Uint8Array): Promise<Uint8Array<ArrayBuffer>> {
  const copy = new Uint8Array(bytes.byteLength)
  copy.set(bytes)
  return new Uint8Array(await webcrypto.subtle.digest('SHA-256', copy))
}

async function sha256Hex(bytes: Uint8Array): Promise<string> {
  return toHex(await sha256Bytes(bytes))
}

async function pbkdf2Sha512(
  passphrase: string,
  salt: Uint8Array,
  iterations: number
): Promise<Uint8Array<ArrayBuffer>> {
  const key = await webcrypto.subtle.importKey('raw', encoder.encode(passphrase), 'PBKDF2', false, [
    'deriveBits',
  ])
  const saltCopy = new Uint8Array(salt.byteLength)
  saltCopy.set(salt)
  return new Uint8Array(
    await webcrypto.subtle.deriveBits(
      { name: 'PBKDF2', hash: 'SHA-512', salt: saltCopy, iterations },
      key,
      256
    )
  )
}

async function verifyEd25519(
  publicKeyBytes: Uint8Array,
  signatureBytes: Uint8Array,
  messageBytes: Uint8Array
): Promise<boolean> {
  const pub = new Uint8Array(publicKeyBytes.byteLength)
  pub.set(publicKeyBytes)
  const sig = new Uint8Array(signatureBytes.byteLength)
  sig.set(signatureBytes)
  const msg = new Uint8Array(messageBytes.byteLength)
  msg.set(messageBytes)
  const key = await webcrypto.subtle.importKey('raw', pub, 'Ed25519', false, ['verify'])
  return webcrypto.subtle.verify('Ed25519', key, sig, msg)
}

async function verifyServerRelayRequest(params: {
  operation: string
  organisationId: string
  membershipId: string
  roomId: string | null
  publicKey: Uint8Array
  requestBody: Uint8Array
}): Promise<Record<string, unknown>> {
  const parsed = JSON.parse(decoder.decode(params.requestBody)) as Record<string, unknown>
  const sigB64 = parsed.signature
  expect(typeof sigB64).toBe('string')
  const unsignedEntries = Object.entries(parsed)
    .filter(([k]) => k !== 'signature')
    .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
  const unsigned = Object.fromEntries(unsignedEntries)
  const transcriptJson = JSON.stringify([
    params.operation,
    params.organisationId,
    params.membershipId,
    params.roomId,
    unsigned,
  ])
  const prefix = encoder.encode('kodera-e2ee-relay-v1\0')
  const tail = encoder.encode(transcriptJson)
  const full = new Uint8Array(prefix.byteLength + tail.byteLength)
  full.set(prefix, 0)
  full.set(tail, prefix.byteLength)
  const ok = await verifyEd25519(params.publicKey, fromBase64(sigB64 as string), full)
  expect(ok).toBe(true)
  return parsed
}

interface StoreBackedPeer {
  ownerId: string
  membershipId: string
  deviceId: string
  vaultIdBytes: Uint8Array<ArrayBuffer>
  publicKey: Uint8Array<ArrayBuffer>
  publicKeyHex: string
  seed: Uint8Array<ArrayBuffer>
  sealedDevice: Uint8Array<ArrayBuffer>
  generation: number
  store: ConfidentialStateStore
  deviceHost: {
    checkCurrent: () => boolean
    compareAndSwapDevice: (
      metadataJson: string,
      sealedDevice: Uint8Array
    ) => Promise<{ deviceGeneration: number; sealedDeviceSha256: string }>
  }
  makeRoomHost: (
    roomId?: string,
    opts?: {
      current?: () => boolean
      failRoomCas?: () => boolean
      onBeforeRoomStoreWrite?: () => Promise<void> | void
      onRoomStoreWriteStarted?: () => void
    }
  ) => {
    checkCurrent: () => boolean
    compareAndSwapInitialRoom: (
      metadataJson: string,
      sealedDevice: Uint8Array,
      sealedRoom: Uint8Array,
      signal?: AbortSignal
    ) => Promise<{
      deviceGeneration: number
      roomGeneration: number
      sealedDeviceSha256: string
      sealedRoomSha256: string
    }>
    compareAndSwapRoom: (
      metadataJson: string,
      sealedRoom: Uint8Array,
      pendingSends: { id: string; ciphertext: Uint8Array }[],
      signal?: AbortSignal
    ) => Promise<{
      roomGeneration: number
      sealedRoomSha256: string
      pendingSendId: string | null
      pendingSendSha256: string | null
    }>
  }
}

async function provisionStoreBackedPeer(
  ownerId: string,
  membershipId: string,
  deviceId: string,
  label: string
): Promise<StoreBackedPeer> {
  const store = await initializeConfidentialState(ownerId)
  const vaultIdBytes = randomUuidV4Bytes()
  const seed = webcrypto.getRandomValues(new Uint8Array(32))
  let initialKdv1: Uint8Array<ArrayBuffer> | null = null

  const bootstrapHost = {
    checkCurrent: () => true,
    async compareAndSwapDevice(metadataText: string, sealed: Uint8Array) {
      const meta = JSON.parse(metadataText) as {
        expectedGeneration: number
        generation: number
        devicePublicKey: string
      }
      const copy = new Uint8Array(sealed.byteLength)
      copy.set(sealed)
      initialKdv1 = copy
      const kwe1 = wrapKwe1(vaultIdBytes, seed, copy)
      const [committedGen] = await store.compareAndSwap([
        {
          scope: {
            kind: 'device-vault',
            ownerId,
            organisationId: ORG_ID,
            membershipId,
            devicePublicKey: meta.devicePublicKey,
          },
          expectedGeneration: meta.expectedGeneration,
          state: { checkpoint: kwe1, pendingSends: [] },
        },
      ])
      const digest = await sha256Bytes(copy)
      const ack = new Uint8Array(192)
      let offset = 0
      const write = (chunk: Uint8Array) => {
        ack.set(chunk, offset)
        offset += chunk.byteLength
      }
      write(encoder.encode('KDA1'))
      write(encoder.encode(ownerId))
      write(encoder.encode(ORG_ID))
      write(encoder.encode(membershipId))
      write(Buffer.from(meta.devicePublicKey, 'hex'))
      const genBuf = new ArrayBuffer(16)
      const dv = new DataView(genBuf)
      dv.setBigUint64(0, BigInt(meta.expectedGeneration), false)
      dv.setBigUint64(8, BigInt(committedGen ?? meta.generation), false)
      write(new Uint8Array(genBuf))
      write(digest)
      return ack
    },
  }

  const creator = new BrowserMlsDevice(bootstrapHost, ownerId, ORG_ID, membershipId)
  await creator.createDevice(encoder.encode(label), seed, true)
  const pubRaw = creator.publicKey() as Uint8Array
  const publicKey = new Uint8Array(pubRaw.byteLength)
  publicKey.set(pubRaw)
  const publicKeyHex = toHex(publicKey)
  creator.close()
  creator.free()
  if (!initialKdv1) throw new Error('missing initial KDV1')

  const deviceScope: ConfidentialScope = {
    kind: 'device-vault',
    ownerId,
    organisationId: ORG_ID,
    membershipId,
    devicePublicKey: publicKeyHex,
  }

  const deviceHost = {
    checkCurrent: () => true,
    async compareAndSwapDevice(metadataJson: string, sealedDevice: Uint8Array) {
      const meta = JSON.parse(metadataJson) as {
        expectedDeviceGeneration: number
        deviceGeneration: number
        sealedDeviceSha256: string
      }
      const copy = new Uint8Array(sealedDevice.byteLength)
      copy.set(sealedDevice)
      const digest = await sha256Hex(copy)
      expect(digest).toBe(meta.sealedDeviceSha256)
      const kwe1 = wrapKwe1(vaultIdBytes, seed, copy)
      const [gen] = await store.compareAndSwap([
        {
          scope: deviceScope,
          expectedGeneration: meta.expectedDeviceGeneration,
          state: { checkpoint: kwe1, pendingSends: [] },
        },
      ])
      return { deviceGeneration: gen!, sealedDeviceSha256: digest }
    },
  }

  const makeRoomHost = (
    roomId = ROOM_ID,
    opts?: {
      current?: () => boolean
      failRoomCas?: () => boolean
      onBeforeRoomStoreWrite?: () => Promise<void> | void
      onRoomStoreWriteStarted?: () => void
    }
  ) => {
    const roomScope: ConfidentialScope = {
      kind: 'room',
      ownerId,
      organisationId: ORG_ID,
      membershipId,
      devicePublicKey: publicKeyHex,
      roomId,
    }
    return {
      checkCurrent: () => (opts?.current ? opts.current() : true),
      async compareAndSwapInitialRoom(
        metadataJson: string,
        sealedDevice: Uint8Array,
        sealedRoom: Uint8Array,
        signal?: AbortSignal
      ) {
        if (opts?.failRoomCas?.()) throw new Error('simulated IDB abort')
        const meta = JSON.parse(metadataJson) as {
          expectedDeviceGeneration: number
          deviceGeneration: number
          expectedRoomGeneration: number
          roomGeneration: number
          sealedDeviceSha256: string
          sealedRoomSha256: string
        }
        const devCopy = new Uint8Array(sealedDevice.byteLength)
        devCopy.set(sealedDevice)
        const roomCopy = new Uint8Array(sealedRoom.byteLength)
        roomCopy.set(sealedRoom)
        const devSha = await sha256Hex(devCopy)
        const roomSha = await sha256Hex(roomCopy)
        expect(devSha).toBe(meta.sealedDeviceSha256)
        expect(roomSha).toBe(meta.sealedRoomSha256)
        // The engine's abort signal fences the store until the IndexedDB commit.
        const [dGen, rGen] = await store.compareAndSwap(
          [
            {
              scope: deviceScope,
              expectedGeneration: meta.expectedDeviceGeneration,
              state: { checkpoint: wrapKwe1(vaultIdBytes, seed, devCopy), pendingSends: [] },
            },
            {
              scope: roomScope,
              expectedGeneration: meta.expectedRoomGeneration,
              state: { checkpoint: roomCopy, pendingSends: [] },
            },
          ],
          { signal }
        )
        return {
          deviceGeneration: dGen!,
          roomGeneration: rGen!,
          sealedDeviceSha256: devSha,
          sealedRoomSha256: roomSha,
        }
      },
      async compareAndSwapRoom(
        metadataJson: string,
        sealedRoom: Uint8Array,
        pendingSends: { id: string; ciphertext: Uint8Array }[],
        signal?: AbortSignal
      ) {
        if (opts?.failRoomCas?.()) throw new Error('simulated IDB abort')
        const meta = JSON.parse(metadataJson) as {
          expectedRoomGeneration: number
          roomGeneration: number
          sealedRoomSha256: string
          pendingSendId: string | null
          pendingSendSha256: string | null
        }
        const roomCopy = new Uint8Array(sealedRoom.byteLength)
        roomCopy.set(sealedRoom)
        const roomSha = await sha256Hex(roomCopy)
        expect(roomSha).toBe(meta.sealedRoomSha256)
        const mappedPending = pendingSends.map((p) => {
          const ct = new Uint8Array(p.ciphertext.byteLength)
          ct.set(p.ciphertext)
          return { id: p.id, ciphertext: ct }
        })
        const firstPending = mappedPending[0] ?? null
        const pendingId = firstPending ? firstPending.id : null
        const pendingSha = firstPending ? await sha256Hex(firstPending.ciphertext) : null
        expect(pendingId).toBe(meta.pendingSendId)
        expect(pendingSha).toBe(meta.pendingSendSha256)
        await opts?.onBeforeRoomStoreWrite?.()
        // The engine's abort signal fences the store until the IndexedDB commit; the host
        // itself never re-checks it, so a refused write proves the storage-level fence.
        const writing = store.compareAndSwap(
          [
            {
              scope: roomScope,
              expectedGeneration: meta.expectedRoomGeneration,
              state: { checkpoint: roomCopy, pendingSends: mappedPending },
            },
          ],
          { signal }
        )
        opts?.onRoomStoreWriteStarted?.()
        const [rGen] = await writing
        return {
          roomGeneration: rGen!,
          sealedRoomSha256: roomSha,
          pendingSendId: pendingId,
          pendingSendSha256: pendingSha,
        }
      },
    }
  }

  const admitActor = new BrowserConfidentialDevice(
    deviceHost,
    ownerId,
    ORG_ID,
    membershipId,
    deviceId
  )
  const admitted = (await admitActor.admitDevice(publicKey, 1, initialKdv1, seed)) as {
    generation: number
    sealedDevice: Uint8Array
  }
  const sealedDevice = new Uint8Array(admitted.sealedDevice.byteLength)
  sealedDevice.set(admitted.sealedDevice)
  admitActor.close()
  admitActor.free()

  return {
    ownerId,
    membershipId,
    deviceId,
    vaultIdBytes,
    publicKey,
    publicKeyHex,
    seed,
    sealedDevice,
    generation: admitted.generation,
    store,
    deviceHost,
    makeRoomHost,
  }
}

describe('WASM BrowserConfidentialDevice & BrowserConfidentialRoom ABI', () => {
  beforeAll(async () => {
    const wasmPath = fileURLToPath(new URL('./native/kodera_rs_bg.wasm', import.meta.url))
    const wasmBytes = await readFile(wasmPath)
    await initializeNative({ module_or_path: wasmBytes })
  })

  beforeEach(async () => {
    vi.stubGlobal('crypto', webcrypto)
    const key = await webcrypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, false, [
      'encrypt',
      'decrypt',
    ])
    vi.stubGlobal('CryptoKey', key.constructor)
    vi.stubGlobal('isSecureContext', true)
    vi.stubGlobal('indexedDB', createTestVaultIndexedDb())
  })

  afterEach(() => {
    clearLocalSessionStorage()
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('pins checked-in WASM provenance to Cargo.lock and all kodera-rs sources', async () => {
    const testDir = path.dirname(fileURLToPath(import.meta.url))
    const webRoot = path.resolve(testDir, '../../..')
    const repoRoot = path.resolve(webRoot, '../..')
    const prov = JSON.parse(
      await readFile(path.join(webRoot, 'tests/worker-device/provenance.json'), 'utf8')
    ) as {
      schema: string
      freshCombinedNativeBuild: boolean
      cargoLockSha256: string
      nativeSources: { path: string; sha256: string }[]
      files: { path: string; bytes: number; sha256: string }[]
    }
    expect(prov.schema).toBe('combined-confidential-worker-native-v1')
    expect(prov.freshCombinedNativeBuild).toBe(true)
    const lockSha = createHash('sha256')
      .update(await readFile(path.join(repoRoot, 'Cargo.lock')))
      .digest('hex')
    expect(lockSha).toBe(prov.cargoLockSha256)
    for (const src of prov.nativeSources) {
      const digest = createHash('sha256')
        .update(await readFile(path.join(repoRoot, src.path)))
        .digest('hex')
      expect(digest).toBe(src.sha256)
    }
    for (const f of prov.files) {
      const bytes = await readFile(path.join(testDir, 'native', f.path))
      expect(bytes.byteLength).toBe(f.bytes)
      expect(createHash('sha256').update(bytes).digest('hex')).toBe(f.sha256)
    }
  })

  it('seals/opens recovery-key and passphrase KVKB1 backups interoperably with key-backup.worker.ts and signs verification bundles', async () => {
    // Null or incomplete host objects are strictly refused at construction.
    expect(
      () => new BrowserConfidentialDevice(null, OWNER_ALICE, ORG_ID, MEMBER_ALICE, DEVICE_ALICE)
    ).toThrow('InvalidInput')
    expect(
      () =>
        new BrowserConfidentialRoom(
          { checkCurrent: () => true },
          OWNER_ALICE,
          ORG_ID,
          MEMBER_ALICE,
          ROOM_ID,
          DEVICE_ALICE
        )
    ).toThrow('InvalidInput')

    const alice = await provisionStoreBackedPeer(
      OWNER_ALICE,
      MEMBER_ALICE,
      DEVICE_ALICE,
      'alice-web'
    )

    // Nil UUID in KWE1 [4..20] fails closed.
    const badKwe1 = wrapKwe1(new Uint8Array(16), alice.seed, alice.sealedDevice)
    const badDev = new BrowserConfidentialDevice(
      alice.deviceHost,
      alice.ownerId,
      ORG_ID,
      alice.membershipId,
      alice.deviceId
    )
    expect(() => badDev.openDevice(alice.publicKey, alice.generation, badKwe1, null)).toThrow(
      'InvalidInput'
    )
    badDev.close()
    badDev.free()

    const kwe1 = wrapKwe1(alice.vaultIdBytes, alice.seed, alice.sealedDevice)
    const dev = new BrowserConfidentialDevice(
      alice.deviceHost,
      alice.ownerId,
      ORG_ID,
      alice.membershipId,
      alice.deviceId
    )
    await dev.openDevice(alice.publicKey, alice.generation, kwe1, null)
    expect(dev.deviceId()).toBe(DEVICE_ALICE)
    expect(dev.generation()).toBe(alice.generation)

    // 1. Recovery-key KVKB1 round-trip.
    const recoverySecret = webcrypto.getRandomValues(new Uint8Array(32))
    const vaultPayload = encoder.encode('encrypted-local-vault-snapshot-v1')
    const capsule = dev.sealKvkb1Capsule(
      OWNER_ALICE,
      1,
      'recovery-key',
      0,
      recoverySecret,
      null,
      vaultPayload
    )
    const meta = dev.validateKvkb1Capsule(OWNER_ALICE, 1, capsule) as {
      backupEpoch: number
      kdfKind: string
      iterations: number
      salt: Uint8Array
      capsuleSha256: string
    }
    expect(meta.backupEpoch).toBe(1)
    expect(meta.kdfKind).toBe('recovery-key')
    expect(meta.salt.byteLength).toBe(16)
    expect(meta.capsuleSha256).toBe(await sha256Hex(capsule))
    expect(decoder.decode(dev.openKvkb1Capsule(OWNER_ALICE, 1, recoverySecret, capsule))).toBe(
      'encrypted-local-vault-snapshot-v1'
    )

    // 2. Passphrase KVKB1 interoperability: WASM seal -> key-backup.worker.ts openBackup,
    // and key-backup.worker.ts sealBackup -> WASM openKvkb1Capsule!
    const testPassphrase = 'correct horse battery staple confidential'
    const iterations = 600_000
    // Passphrase without explicit salt MUST fail closed.
    expect(() =>
      dev.sealKvkb1Capsule(
        OWNER_ALICE,
        2,
        'passphrase',
        iterations,
        recoverySecret,
        null,
        vaultPayload
      )
    ).toThrow('InvalidInput')

    const pbkdf2Salt = webcrypto.getRandomValues(new Uint8Array(16))
    const hardened = await pbkdf2Sha512(testPassphrase, pbkdf2Salt, iterations)
    const wasmPassCapsule = dev.sealKvkb1Capsule(
      OWNER_ALICE,
      2,
      'passphrase',
      iterations,
      hardened,
      pbkdf2Salt,
      vaultPayload
    )
    const workerOpened = await openBackup(
      { organisationId: ORG_ID, accountId: OWNER_ALICE, backupEpoch: 2 },
      wasmPassCapsule,
      { kind: 'passphrase', passphrase: testPassphrase }
    )
    expect(decoder.decode(workerOpened)).toBe('encrypted-local-vault-snapshot-v1')

    const workerSealed = await sealBackup(
      { organisationId: ORG_ID, accountId: OWNER_ALICE, backupEpoch: 3 },
      encoder.encode('sealed-by-worker-opened-by-wasm'),
      { kind: 'passphrase', passphrase: testPassphrase, iterations }
    )
    const workerMeta = dev.validateKvkb1Capsule(OWNER_ALICE, 3, workerSealed.capsule) as {
      iterations: number
      salt: Uint8Array
    }
    const wasmHardened = await pbkdf2Sha512(testPassphrase, workerMeta.salt, workerMeta.iterations)
    const wasmOpened = dev.openKvkb1Capsule(OWNER_ALICE, 3, wasmHardened, workerSealed.capsule)
    expect(decoder.decode(wasmOpened)).toBe('sealed-by-worker-opened-by-wasm')

    // Mandatory expectedAccountId on signPublishKeyBackup.
    expect(() => dev.signPublishKeyBackup(1, capsule, null)).toThrow('InvalidInput')
    expect(() => dev.signPublishKeyBackup(1, capsule, OWNER_BOB)).toThrow('InvalidInput')
    const backupReqBytes = dev.signPublishKeyBackup(1, capsule, OWNER_ALICE)
    await verifyServerRelayRequest({
      operation: 'publish-key-backup',
      organisationId: ORG_ID,
      membershipId: MEMBER_ALICE,
      roomId: null,
      publicKey: alice.publicKey,
      requestBody: backupReqBytes,
    })

    expect(dev.prepareDiscardKeyBackup()).toEqual({
      method: 'DELETE',
      organisationId: ORG_ID,
      deviceId: DEVICE_ALICE,
      hasBody: false,
    })

    // Cross-signing verification bundle parity.
    const masterSeed = new Uint8Array(32).fill(0x21)
    const selfSeed = new Uint8Array(32).fill(0x42)
    const bundleOut = dev.prepareVerificationBundle(1, masterSeed, selfSeed) as {
      revision: number
      masterKey: Uint8Array
      selfSigningKey: Uint8Array
      requestBody: Uint8Array
    }
    const verifBody = await verifyServerRelayRequest({
      operation: 'publish-verification-bundle',
      organisationId: ORG_ID,
      membershipId: MEMBER_ALICE,
      roomId: null,
      publicKey: alice.publicKey,
      requestBody: bundleOut.requestBody,
    })
    const signingKeyB64 = Buffer.from(alice.publicKey).toString('base64')
    for (const [pubBytes, sigField, purpose] of [
      [bundleOut.masterKey, 'crossSigningSignature', 'self-signing-key'],
      [bundleOut.selfSigningKey, 'deviceSignature', 'device-verification'],
    ] as const) {
      const statement = encoder.encode(
        JSON.stringify({
          deviceId: DEVICE_ALICE,
          masterKey: verifBody.masterKey,
          membershipId: MEMBER_ALICE,
          organisationId: ORG_ID,
          purpose,
          revision: 1,
          selfSigningKey: verifBody.selfSigningKey,
          signingKey: signingKeyB64,
        })
      )
      expect(
        await verifyEd25519(pubBytes, fromBase64(verifBody[sigField] as string), statement)
      ).toBe(true)
    }

    const reSigned = dev.signVerificationBundle(
      1,
      bundleOut.masterKey,
      bundleOut.selfSigningKey,
      fromBase64(verifBody.crossSigningSignature as string),
      fromBase64(verifBody.deviceSignature as string)
    )
    await verifyServerRelayRequest({
      operation: 'publish-verification-bundle',
      organisationId: ORG_ID,
      membershipId: MEMBER_ALICE,
      roomId: null,
      publicKey: alice.publicKey,
      requestBody: reSigned,
    })
    await verifyServerRelayRequest({
      operation: 'create-room',
      organisationId: ORG_ID,
      membershipId: MEMBER_ALICE,
      roomId: null,
      publicKey: alice.publicKey,
      requestBody: dev.signCreateRoom(CHANNEL_ID, 'io.kodera.mls.v1'),
    })
    await verifyServerRelayRequest({
      operation: 'claim-key-package',
      organisationId: ORG_ID,
      membershipId: MEMBER_ALICE,
      roomId: ROOM_ID,
      publicKey: alice.publicKey,
      requestBody: dev.signClaimKeyPackage(ROOM_ID, DEVICE_BOB, 0),
    })
    await verifyServerRelayRequest({
      operation: 'retire-room-device',
      organisationId: ORG_ID,
      membershipId: MEMBER_ALICE,
      roomId: ROOM_ID,
      publicKey: alice.publicKey,
      requestBody: dev.signRetireRoomDevice(ROOM_ID, DEVICE_BOB, 1),
    })
    await verifyServerRelayRequest({
      operation: 'revoke-device',
      organisationId: ORG_ID,
      membershipId: MEMBER_ALICE,
      roomId: null,
      publicKey: alice.publicKey,
      requestBody: dev.signRevokeDevice(DEVICE_ALICE),
    })

    dev.close()
    dev.free()
    alice.store.close()
  })

  it('enforces atomic IDB CAS, pending-commit crash/409 recovery, kind-tag isolation, and post-removal Megolm rotation', async () => {
    const alice = await provisionStoreBackedPeer(
      OWNER_ALICE,
      MEMBER_ALICE,
      DEVICE_ALICE,
      'alice-room'
    )
    const bob = await provisionStoreBackedPeer(OWNER_BOB, MEMBER_BOB, DEVICE_BOB, 'bob-room')
    const carol = await provisionStoreBackedPeer(
      OWNER_CAROL,
      MEMBER_CAROL,
      DEVICE_CAROL,
      'carol-room'
    )

    const makePackage = async (peer: StoreBackedPeer) => {
      const actor = new BrowserConfidentialDevice(
        peer.deviceHost,
        peer.ownerId,
        ORG_ID,
        peer.membershipId,
        peer.deviceId
      )
      await actor.openDevice(peer.publicKey, peer.generation, peer.sealedDevice, peer.seed)
      const pkg = (await actor.prepareKeyPackage()) as {
        generation: number
        keyPackage: Uint8Array
        requestBody: Uint8Array
        sealedDevice: Uint8Array
      }
      await verifyServerRelayRequest({
        operation: 'publish-key-package',
        organisationId: ORG_ID,
        membershipId: peer.membershipId,
        roomId: null,
        publicKey: peer.publicKey,
        requestBody: pkg.requestBody,
      })
      peer.generation = pkg.generation
      peer.sealedDevice = new Uint8Array(pkg.sealedDevice)
      actor.close()
      actor.free()
      return pkg.keyPackage
    }

    const bobKp = await makePackage(bob)
    const carolKp = await makePackage(carol)

    // 1. Alice creates room with invitees -> commits KRI1 gen-1 (0 -> 1) then KDR1 gen-2 (1 -> 2)
    // into real ConfidentialStateStore with pendingCommit persisted in pendingSends!
    const aliceRoom = new BrowserConfidentialRoom(
      alice.makeRoomHost(),
      alice.ownerId,
      ORG_ID,
      alice.membershipId,
      ROOM_ID,
      alice.deviceId
    )
    const created = (await aliceRoom.createRoom(
      alice.publicKey,
      alice.generation,
      alice.sealedDevice,
      alice.seed,
      [
        { deviceId: bob.deviceId, publicKey: bob.publicKey, keyPackage: bobKp },
        { deviceId: carol.deviceId, publicKey: carol.publicKey, keyPackage: carolKp },
      ]
    )) as {
      epoch: number
      generation: number
      deviceGeneration: number
      commit: Uint8Array
      welcome: Uint8Array
      commitRequestBody: Uint8Array
      pendingCommitId: string
      initialRoom: Uint8Array
      sealedRoom: Uint8Array
      sealedDevice: Uint8Array
    }
    expect(created.epoch).toBe(1)
    expect(created.generation).toBe(2)
    expect(decoder.decode(created.initialRoom.subarray(0, 4))).toBe('KRI1')
    expect(decoder.decode(created.sealedRoom.subarray(0, 4))).toBe('KDR1')

    // Verify real `ConfidentialStateStore.read` decrypts the persisted gen-2 KDR1 record + pendingSends!
    const aliceStoredRoom = await alice.store.read({
      kind: 'room',
      ownerId: alice.ownerId,
      organisationId: ORG_ID,
      membershipId: alice.membershipId,
      devicePublicKey: alice.publicKeyHex,
      roomId: ROOM_ID,
    })
    expect(aliceStoredRoom?.generation).toBe(2)
    expect(decoder.decode(aliceStoredRoom!.checkpoint.subarray(0, 4))).toBe('KDR1')
    expect(aliceStoredRoom?.pendingSends.length).toBe(1)
    expect(aliceStoredRoom?.pendingSends[0]?.id).toBe(created.pendingCommitId)
    expect(toHex(aliceStoredRoom!.pendingSends[0]!.ciphertext)).toBe(
      toHex(created.commitRequestBody)
    )

    // While pendingCommit is unconfirmed, outbound sends and secret exports fail with Conflict.
    expect(() => aliceRoom.exportSecret('kodera-livekit-media-v1')).toThrow('Conflict')
    await expect(aliceRoom.sealMessage(encoder.encode('premature'))).rejects.toBe('Conflict')

    const fullRoster = [
      { deviceId: alice.deviceId, publicKey: alice.publicKey },
      { deviceId: bob.deviceId, publicKey: bob.publicKey },
      { deviceId: carol.deviceId, publicKey: carol.publicKey },
    ]

    // Simulate worker crash before HTTP commit send: close `aliceRoom`, restore from KDR1 gen-2,
    // recover exact `pendingCommit()`, and confirm after simulated server 200 OK (sequence = 1).
    aliceRoom.close()
    aliceRoom.free()
    const aliceRecovered = new BrowserConfidentialRoom(
      alice.makeRoomHost(),
      alice.ownerId,
      ORG_ID,
      alice.membershipId,
      ROOM_ID,
      alice.deviceId
    )
    const recInfo = (await aliceRecovered.restoreRoom(
      alice.publicKey,
      1,
      2,
      created.sealedRoom,
      alice.seed,
      fullRoster
    )) as { hasPendingCommit: boolean }
    expect(recInfo.hasPendingCommit).toBe(true)
    const pending = aliceRecovered.pendingCommit() as {
      id: string
      commitRequestBody: Uint8Array
      welcome: Uint8Array
    }
    expect(pending.id).toBe(created.pendingCommitId)
    expect(toHex(pending.commitRequestBody)).toBe(toHex(created.commitRequestBody))
    await expect(aliceRecovered.confirmPendingCommit(ROOM_ID, 1)).rejects.toBe('Conflict')
    await aliceRecovered.confirmPendingCommit(pending.id, 1)
    expect(aliceRecovered.pendingCommit()).toBeNull()

    // 2. Bob joins from Welcome; concurrent second join using the STALE pre-join device snapshot
    // on a different room ID MUST fail closed at atomic IDB device-generation CAS!
    const bobPreJoinGen = bob.generation
    const bobPreJoinVault = new Uint8Array(bob.sealedDevice)
    const bobRoom = new BrowserConfidentialRoom(
      bob.makeRoomHost(ROOM_ID),
      bob.ownerId,
      ORG_ID,
      bob.membershipId,
      ROOM_ID,
      bob.deviceId
    )
    const bobJoined = (await bobRoom.joinRoom(
      bob.publicKey,
      bobPreJoinGen,
      bobPreJoinVault,
      bob.seed,
      '01950000-0000-7000-8000-0000000000e1',
      1,
      1,
      created.welcome,
      fullRoster
    )) as { generation: number; deviceGeneration: number; sealedRoom: Uint8Array }
    expect(bobJoined.generation).toBe(1)

    // Verify real `ConfidentialStateStore.read` decrypts Bob's generation-1 KRI1 room record!
    const bobStoredRoom = await bob.store.read({
      kind: 'room',
      ownerId: bob.ownerId,
      organisationId: ORG_ID,
      membershipId: bob.membershipId,
      devicePublicKey: bob.publicKeyHex,
      roomId: ROOM_ID,
    })
    expect(bobStoredRoom?.generation).toBe(1)
    expect(decoder.decode(bobStoredRoom!.checkpoint.subarray(0, 4))).toBe('KRI1')
    expect(bobStoredRoom?.pendingSends).toEqual([])

    // Stale snapshot concurrent join on ALT_ROOM_ID fails at atomic device CAS (`Storage` conflict)!
    const bobStaleRace = new BrowserConfidentialRoom(
      bob.makeRoomHost(ALT_ROOM_ID),
      bob.ownerId,
      ORG_ID,
      bob.membershipId,
      ALT_ROOM_ID,
      bob.deviceId
    )
    await expect(
      bobStaleRace.createRoom(bob.publicKey, bobPreJoinGen, bobPreJoinVault, bob.seed, [])
    ).rejects.toBe('Storage')
    bobStaleRace.close()
    bobStaleRace.free()

    const carolRoom = new BrowserConfidentialRoom(
      carol.makeRoomHost(),
      carol.ownerId,
      ORG_ID,
      carol.membershipId,
      ROOM_ID,
      carol.deviceId
    )
    await carolRoom.joinRoom(
      carol.publicKey,
      carol.generation,
      carol.sealedDevice,
      carol.seed,
      '01950000-0000-7000-8000-0000000000e2',
      1,
      1,
      created.welcome,
      fullRoster
    )

    // 3. Domain-separated exporter secrets agree across all 3 peers.
    const mediaEpoch1 = aliceRecovered.exportSecret('kodera-livekit-media-v1')
    const collabEpoch1 = aliceRecovered.exportSecret('kodera-docs-collab-v1')
    expect(collabEpoch1).not.toEqual(mediaEpoch1)
    collabEpoch1.fill(0)
    expect(toHex(bobRoom.exportSecret('kodera-livekit-media-v1'))).toBe(toHex(mediaEpoch1))
    expect(toHex(carolRoom.exportSecret('kodera-livekit-media-v1'))).toBe(toHex(mediaEpoch1))

    // Worker-only handoff proof uses actual native exports, not a supplied key DTO.
    const handoffAlice = createRoomEpochHandoff(aliceRecovered, ROOM_ID, ORG_ID)
    const handoffBob = createRoomEpochHandoff(bobRoom, ROOM_ID, ORG_ID)
    const collabScope = { scopeKey: ORG_ID, documentId: CHANNEL_ID, epoch: 1, senderClientId: 11 }
    const bobScope = { ...collabScope, senderClientId: 22 }
    const aliceCipher = createConfidentialCollabCipherFromPort(
      collabScope,
      createCollabCryptoSessionPort(collabScope, handoffAlice.attachCollab(collabScope))
    )
    const bobCipher = createConfidentialCollabCipherFromPort(
      bobScope,
      createCollabCryptoSessionPort(bobScope, handoffBob.attachCollab(bobScope))
    )
    const mediaScope = { roomId: ROOM_ID, epoch: 1, participantIdentity: alice.deviceId }
    const mediaHost = createMediaCryptoSessionPort(mediaScope, handoffAlice.attachMedia(mediaScope))
    try {
      await Promise.all([handoffAlice.ready(), handoffBob.ready()])
      const yjs = new Uint8Array([0, 2, 1, 2, 3])
      expect(await bobCipher.open(await aliceCipher.seal(yjs))).toEqual(yjs)
      const frames: Uint8Array[] = []
      mediaHost.host.sdkMessage({ kind: 'enable', data: { enabled: true, local: true } })
      mediaHost.host.sdkMessage({
        kind: 'encode',
        data: {
          participantIdentity: alice.deviceId,
          trackId: 'native-audio',
          readableStream: new ReadableStream({
            start(controller) {
              controller.enqueue({ data: yjs.buffer })
              controller.close()
            },
          }),
          writableStream: new WritableStream<{ data: ArrayBuffer }>({
            write(frame) {
              frames.push(new Uint8Array(frame.data))
            },
          }),
        },
      })
      await vi.waitFor(() => expect(frames).toHaveLength(1))
      const exported = bobRoom.exportSecret('kodera-livekit-media-v1')
      const remote = createSFrameMediaSession(
        { ...mediaScope, participantIdentity: bob.deviceId },
        exported
      )
      exported.fill(0)
      try {
        expect(await remote.open(frames[0]!, 'audio', alice.deviceId)).toEqual(
          new Uint8Array([0, 2, 1, 2, 3])
        )
      } finally {
        remote.close()
      }
    } finally {
      handoffAlice.close()
      handoffBob.close()
      aliceCipher.close()
      bobCipher.close()
      mediaHost.host.close()
      mediaHost.control.close()
    }

    // 4. Payload-kind isolation & DoS resistance:
    // Passing a Megolm key frame into `openMessage` MUST refuse `InvalidInput` without
    // burning the MLS ratchet or quarantining `bobRoom`, and `openMegolmSessionKey` then succeeds!
    const megolmKey1 = (await aliceRecovered.sealMegolmSessionKey(false)) as {
      mlsEpoch: number
      megolmEpoch: number
      sessionId: string
      keyCiphertext: Uint8Array
    }
    expect(megolmKey1.megolmEpoch).toBe(1)
    await expect(
      bobRoom.openMessage(alice.publicKey, megolmKey1.mlsEpoch, megolmKey1.keyCiphertext, 2)
    ).rejects.toBe('InvalidInput')
    // Malformed ciphertext on `openMegolmSessionKey` refuses `Crypto` without quarantining `bobRoom`,
    // and passing an ordinary MLS application message into `openMegolmSessionKey` refuses `InvalidInput`
    // without burning its ratchet either!
    const bogusCt = new Uint8Array(64).fill(0xab)
    await expect(
      bobRoom.openMegolmSessionKey(alice.publicKey, megolmKey1.mlsEpoch, bogusCt, 2)
    ).rejects.toBe('Crypto')
    const regularMlsMsg = (await aliceRecovered.sealMessage(encoder.encode('plain-mls-msg'))) as {
      epoch: number
      ciphertext: Uint8Array
    }
    await expect(
      bobRoom.openMegolmSessionKey(
        alice.publicKey,
        regularMlsMsg.epoch,
        regularMlsMsg.ciphertext,
        2
      )
    ).rejects.toBe('InvalidInput')
    // Both the regular MLS message and the Megolm session key still open cleanly afterwards!
    const openedReg = (await bobRoom.openMessage(
      alice.publicKey,
      regularMlsMsg.epoch,
      regularMlsMsg.ciphertext,
      2
    )) as { generation: number; plaintext: Uint8Array; sealedRoom: Uint8Array }
    expect(decoder.decode(openedReg.plaintext)).toBe('plain-mls-msg')

    // Crash-recovery delivery receipt: simulate worker restart after `openMessage` CAS succeeded
    // before main-thread delivery. Re-running `openMessage` with identical envelope + sequence
    // returns the cached plaintext idempotently, rejects mismatched ciphertext, and clears on `acknowledgeDelivery`!
    bobRoom.close()
    bobRoom.free()
    const bobRestarted = new BrowserConfidentialRoom(
      bob.makeRoomHost(ROOM_ID),
      bob.ownerId,
      ORG_ID,
      bob.membershipId,
      ROOM_ID,
      bob.deviceId
    )
    await bobRestarted.restoreRoom(
      bob.publicKey,
      1,
      openedReg.generation,
      openedReg.sealedRoom,
      bob.seed,
      fullRoster
    )
    const replayedReceipt = (await bobRestarted.openMessage(
      alice.publicKey,
      regularMlsMsg.epoch,
      regularMlsMsg.ciphertext,
      2
    )) as { plaintext: Uint8Array }
    expect(decoder.decode(replayedReceipt.plaintext)).toBe('plain-mls-msg')
    await expect(
      bobRestarted.openMessage(alice.publicKey, regularMlsMsg.epoch, megolmKey1.keyCiphertext, 2)
    ).rejects.toBe('Replay')
    const ackOut = (await bobRestarted.acknowledgeDelivery(2)) as { acknowledged: boolean }
    expect(ackOut.acknowledged).toBe(true)
    await expect(
      bobRestarted.openMessage(alice.publicKey, regularMlsMsg.epoch, regularMlsMsg.ciphertext, 2)
    ).rejects.toBe('Replay')

    await carolRoom.openMessage(alice.publicKey, regularMlsMsg.epoch, regularMlsMsg.ciphertext, 2)
    // Now valid `openMegolmSessionKey` succeeds cleanly!
    await bobRestarted.openMegolmSessionKey(
      alice.publicKey,
      megolmKey1.mlsEpoch,
      megolmKey1.keyCiphertext,
      3
    )
    await carolRoom.openMegolmSessionKey(
      alice.publicKey,
      megolmKey1.mlsEpoch,
      megolmKey1.keyCiphertext,
      3
    )

    const megolmMsg1 = (await aliceRecovered.sealMegolmMessage(
      encoder.encode('megolm-epoch-1-msg')
    )) as {
      megolmEpoch: number
      sessionId: string
      ciphertext: Uint8Array
      sendRequestBody: Uint8Array
    }
    await verifyServerRelayRequest({
      operation: 'send-application',
      organisationId: ORG_ID,
      membershipId: alice.membershipId,
      roomId: ROOM_ID,
      publicKey: alice.publicKey,
      requestBody: megolmMsg1.sendRequestBody,
    })
    const bobM1 = (await bobRestarted.openMegolmMessage(
      alice.publicKey,
      megolmMsg1.megolmEpoch,
      megolmMsg1.sessionId,
      megolmMsg1.ciphertext,
      4
    )) as { plaintext: Uint8Array }
    expect(decoder.decode(bobM1.plaintext)).toBe('megolm-epoch-1-msg')
    await carolRoom.openMegolmMessage(
      alice.publicKey,
      megolmMsg1.megolmEpoch,
      megolmMsg1.sessionId,
      megolmMsg1.ciphertext,
      4
    )

    // 5. Pre-commit historical receive + Server 409 Conflict rollback:
    // Alice sends a message at epoch 1 (`seq = 5`) while Bob already staged `rotateEpoch` (`1 -> 2`).
    // Bob decrypts Alice's pre-commit epoch-1 message without losing `pendingSends`, then rolls back on 409!
    const preCommitMls = (await aliceRecovered.sealMessage(
      encoder.encode('sent-before-commit-race')
    )) as { epoch: number; ciphertext: Uint8Array }
    await carolRoom.openMessage(alice.publicKey, preCommitMls.epoch, preCommitMls.ciphertext, 5)
    const bobTentative = (await bobRestarted.rotateEpoch(fullRoster)) as {
      epoch: number
      pendingCommitId: string
    }
    expect(bobTentative.epoch).toBe(2)
    const bobHistOpened = (await bobRestarted.openMessage(
      alice.publicKey,
      preCommitMls.epoch,
      preCommitMls.ciphertext,
      5
    )) as { epoch: number; plaintext: Uint8Array }
    expect(bobHistOpened.epoch).toBe(1)
    expect(decoder.decode(bobHistOpened.plaintext)).toBe('sent-before-commit-race')
    const bobPendingStore = await bob.store.read({
      kind: 'room',
      ownerId: bob.ownerId,
      organisationId: ORG_ID,
      membershipId: bob.membershipId,
      devicePublicKey: bob.publicKeyHex,
      roomId: ROOM_ID,
    })
    expect(bobPendingStore?.pendingSends.map((p) => p.id)).toEqual([bobTentative.pendingCommitId])
    await expect(bobRestarted.abortPendingCommit(ROOM_ID, fullRoster)).rejects.toBe('Conflict')
    const bobAborted = (await bobRestarted.abortPendingCommit(
      bobTentative.pendingCommitId,
      fullRoster
    )) as { epoch: number }
    expect(bobAborted.epoch).toBe(1)
    expect(bobRestarted.epoch()).toBe(1)
    // Replaying `preCommitMls` after rollback is strictly refused because historical ratchet state was preserved!
    await expect(
      bobRestarted.openMessage(alice.publicKey, preCommitMls.epoch, preCommitMls.ciphertext, 6)
    ).rejects.toBe('Replay')

    // 6. Member removal (`removeMembers`):
    // Invalid voluntary `removeMembers` target preserves valid peers; aborting a voluntary
    // `removeMembers` when Bob is still authorised in `fullRoster` restores Bob's leaf authority.
    await expect(aliceRecovered.removeMembers([ROOM_ID], fullRoster)).rejects.toBe('InvalidInput')
    expect(aliceRecovered.exportSecret('kodera-livekit-media-v1').byteLength).toBe(32)
    expect(() =>
      aliceRecovered.createRoom(
        alice.publicKey,
        alice.generation,
        alice.sealedDevice,
        alice.seed,
        []
      )
    ).toThrow('InvalidInput')
    const abortedRemoval = (await aliceRecovered.removeMembers(
      [bob.deviceId],
      [
        { deviceId: alice.deviceId, publicKey: alice.publicKey },
        { deviceId: carol.deviceId, publicKey: carol.publicKey },
      ]
    )) as { pendingCommitId: string }
    await aliceRecovered.abortPendingCommit(abortedRemoval.pendingCommitId, fullRoster)
    expect(aliceRecovered.exportSecret('kodera-livekit-media-v1').byteLength).toBe(32)

    // Now commit `removeMembers` for real + surviving Carol installs Alice's fresh Megolm key (`epoch = 2`)!
    const postRemovalRoster = [
      { deviceId: alice.deviceId, publicKey: alice.publicKey },
      { deviceId: carol.deviceId, publicKey: carol.publicKey },
    ]
    const removed = (await aliceRecovered.removeMembers([bob.deviceId], postRemovalRoster)) as {
      epoch: number
      commit: Uint8Array
      commitRequestBody: Uint8Array
      pendingCommitId: string
    }
    // Alice never reads back her own sends at `seq = 2..5`, so this confirmation crosses a
    // gap and stays parked for late previous-epoch peer messages; her next epoch change
    // (`removeMembers` below) finalizes it instead of failing `Conflict` forever.
    await aliceRecovered.confirmPendingCommit(removed.pendingCommitId, 6)
    expect(aliceRecovered.pendingCommit()).toBeNull()
    await carolRoom.applyCommit(removed.commit, 6, postRemovalRoster)
    expect(carolRoom.epoch()).toBe(2)

    // Surviving Alice seals a fresh Megolm session key -> starts at monotonic `megolmEpoch = 2`,
    // and surviving Carol installs it and opens Alice's post-removal Megolm message!
    const megolmKey2 = (await aliceRecovered.sealMegolmSessionKey(false)) as {
      mlsEpoch: number
      megolmEpoch: number
      sessionId: string
      keyCiphertext: Uint8Array
    }
    expect(megolmKey2.megolmEpoch).toBe(2)
    expect(megolmKey2.sessionId).not.toBe(megolmKey1.sessionId)
    await carolRoom.openMegolmSessionKey(
      alice.publicKey,
      megolmKey2.mlsEpoch,
      megolmKey2.keyCiphertext,
      7
    )
    const megolmMsg2 = (await aliceRecovered.sealMegolmMessage(
      encoder.encode('post-removal-megolm-secret')
    )) as {
      megolmEpoch: number
      sessionId: string
      ciphertext: Uint8Array
    }
    const carolM2 = (await carolRoom.openMegolmMessage(
      alice.publicKey,
      megolmMsg2.megolmEpoch,
      megolmMsg2.sessionId,
      megolmMsg2.ciphertext,
      8
    )) as { plaintext: Uint8Array }
    expect(decoder.decode(carolM2.plaintext)).toBe('post-removal-megolm-secret')

    // Removed Bob cannot decrypt post-removal Megolm or MLS traffic.
    await expect(
      bobRestarted.openMegolmMessage(
        alice.publicKey,
        megolmMsg2.megolmEpoch,
        megolmMsg2.sessionId,
        megolmMsg2.ciphertext,
        8
      )
    ).rejects.toBe('EpochMismatch')

    // 7. Concurrent peer-revocation while `Busy` is queued in `deferred_roster` and applied upon
    // completion of the in-flight operation; `removeMembers` then evicts Carol, and empty `[]`
    // roster immediately quarantines the self-revoked room handle!
    // The queued revocation is known before the in-flight seal touches the ratchet, so the seal
    // is refused cleanly (no ciphertext readable by revoked Carol is released, nothing is
    // quarantined) and the revocation is applied when the operation completes.
    const aliceOnlyRoster = [{ deviceId: alice.deviceId, publicKey: alice.publicKey }]
    const genBeforeRevokedSeal = aliceRecovered.generation()
    const inflightSeal = aliceRecovered.sealMessage(encoder.encode('pre-revocation-inflight'))
    expect(() => aliceRecovered.applyCommit(new Uint8Array(4), 9, aliceOnlyRoster)).toThrow('Busy')
    await expect(inflightSeal).rejects.toBe('UnauthorisedDevice')
    expect(aliceRecovered.generation()).toBe(genBeforeRevokedSeal)
    expect(() => aliceRecovered.exportSecret('kodera-livekit-media-v1')).toThrow(
      'UnauthorisedDevice'
    )
    await expect(aliceRecovered.sealMessage(encoder.encode('blocked-until-evict'))).rejects.toBe(
      'UnauthorisedDevice'
    )
    const evictedCarol = (await aliceRecovered.removeMembers(
      [carol.deviceId],
      aliceOnlyRoster
    )) as { epoch: number; pendingCommitId: string }
    expect(evictedCarol.epoch).toBe(3)
    await aliceRecovered.confirmPendingCommit(evictedCarol.pendingCommitId, 9)
    expect(aliceRecovered.exportSecret('kodera-livekit-media-v1').byteLength).toBe(32)

    // Empty `[]` roster (self-revocation of last device) immediately quarantines `aliceRecovered` (`RestoreRequired`)
    // even when accompanied by malformed other arguments!
    expect(() => aliceRecovered.applyCommit(new Uint8Array(2), 0, [])).toThrow('UnauthorisedDevice')
    expect(() => aliceRecovered.epoch()).toThrow('RestoreRequired')

    // Busy-window key conflict against a known member (`carol` still in Carol's room) immediately
    // quarantines the in-flight operation before `cas_room_state` finishes, even if followed by omission!
    const inflightCarolSeal = carolRoom.sealMessage(encoder.encode('carol-inflight-conflict'))
    expect(() =>
      carolRoom.rotateEpoch([
        { deviceId: carol.deviceId, publicKey: carol.publicKey },
        { deviceId: alice.deviceId, publicKey: bob.publicKey },
      ])
    ).toThrow('UnauthorisedDevice')
    await expect(inflightCarolSeal).rejects.toBe('RestoreRequired')
    expect(() => carolRoom.epoch()).toThrow('RestoreRequired')

    aliceRecovered.close()
    aliceRecovered.free()
    bobRestarted.close()
    bobRestarted.free()
    carolRoom.close()
    carolRoom.free()
    alice.store.close()
    bob.store.close()
    carol.store.close()
  })

  it('quarantines BrowserConfidentialRoom when host compareAndSwapRoom fails', async () => {
    const alice = await provisionStoreBackedPeer(
      OWNER_ALICE,
      MEMBER_ALICE,
      DEVICE_ALICE,
      'alice-cas'
    )
    let failCas = false
    const room = new BrowserConfidentialRoom(
      alice.makeRoomHost(ROOM_ID, { failRoomCas: () => failCas }),
      alice.ownerId,
      ORG_ID,
      alice.membershipId,
      ROOM_ID,
      alice.deviceId
    )
    await room.createRoom(alice.publicKey, alice.generation, alice.sealedDevice, alice.seed, [])
    failCas = true
    await expect(room.sealMessage(encoder.encode('must-not-leak'))).rejects.toBe('Storage')
    expect(() => room.epoch()).toThrow('RestoreRequired')
    room.close()
    room.free()
    alice.store.close()
  })

  it('covers mid-CAS abort signal, addMembers peer conflict, out-of-order confirmPendingCommit gap, pipelined delivery receipts, and KRI1 gen-1 sole-survivor eviction', async () => {
    const alice = await provisionStoreBackedPeer(
      OWNER_ALICE,
      MEMBER_ALICE,
      DEVICE_ALICE,
      'alice-edge'
    )
    const bob = await provisionStoreBackedPeer(OWNER_BOB, MEMBER_BOB, DEVICE_BOB, 'bob-edge')
    const carol = await provisionStoreBackedPeer(
      OWNER_CAROL,
      MEMBER_CAROL,
      DEVICE_CAROL,
      'carol-edge'
    )

    const bobDev = new BrowserConfidentialDevice(
      bob.deviceHost,
      bob.ownerId,
      ORG_ID,
      bob.membershipId,
      bob.deviceId
    )
    await bobDev.openDevice(bob.publicKey, bob.generation, bob.sealedDevice, bob.seed)
    const bobKp = (await bobDev.prepareKeyPackage()) as {
      generation: number
      keyPackage: Uint8Array
      sealedDevice: Uint8Array
    }
    const carolDev = new BrowserConfidentialDevice(
      carol.deviceHost,
      carol.ownerId,
      ORG_ID,
      carol.membershipId,
      carol.deviceId
    )
    await carolDev.openDevice(carol.publicKey, carol.generation, carol.sealedDevice, carol.seed)
    const carolKp = (await carolDev.prepareKeyPackage()) as {
      generation: number
      keyPackage: Uint8Array
      sealedDevice: Uint8Array
    }
    bobDev.close()
    bobDev.free()
    carolDev.close()
    carolDev.free()

    // 1. KRI1 Generation-1 sole-survivor eviction after offline creator revocation:
    const aRoom1 = new BrowserConfidentialRoom(
      alice.makeRoomHost(ROOM_ID),
      alice.ownerId,
      ORG_ID,
      alice.membershipId,
      ROOM_ID,
      alice.deviceId
    )
    const created1 = (await aRoom1.createRoom(
      alice.publicKey,
      alice.generation,
      alice.sealedDevice,
      alice.seed,
      [{ deviceId: bob.deviceId, publicKey: bob.publicKey, keyPackage: bobKp.keyPackage }]
    )) as { welcome: Uint8Array; pendingCommitId: string }
    await aRoom1.confirmPendingCommit(created1.pendingCommitId, 1)

    const bRoom1 = new BrowserConfidentialRoom(
      bob.makeRoomHost(ROOM_ID),
      bob.ownerId,
      ORG_ID,
      bob.membershipId,
      ROOM_ID,
      bob.deviceId
    )
    const joined1 = (await bRoom1.joinRoom(
      bob.publicKey,
      bobKp.generation,
      bobKp.sealedDevice,
      bob.seed,
      '0195f000-0000-7000-8000-000000000801',
      1,
      1,
      created1.welcome,
      [
        { deviceId: alice.deviceId, publicKey: alice.publicKey },
        { deviceId: bob.deviceId, publicKey: bob.publicKey },
      ]
    )) as { generation: number; sealedRoom: Uint8Array }
    expect(joined1.generation).toBe(1)
    bRoom1.close()
    bRoom1.free()

    // Bob restarts at generation 1 (`KRI1`), and Alice was revoked offline so Bob is sole survivor!
    let midCasHook: (() => void) | undefined
    const bSoleSurvivor = new BrowserConfidentialRoom(
      bob.makeRoomHost(ROOM_ID, { onBeforeRoomStoreWrite: () => midCasHook?.() }),
      bob.ownerId,
      ORG_ID,
      bob.membershipId,
      ROOM_ID,
      bob.deviceId
    )
    const bobOnlyRoster = [{ deviceId: bob.deviceId, publicKey: bob.publicKey }]
    await bSoleSurvivor.restoreRoom(
      bob.publicKey,
      1,
      1,
      joined1.sealedRoom,
      bob.seed,
      bobOnlyRoster
    )
    expect(() => bSoleSurvivor.exportSecret('kodera-livekit-media-v1')).toThrow(
      'UnauthorisedDevice'
    )
    const soleEvict = (await bSoleSurvivor.removeMembers([alice.deviceId], bobOnlyRoster)) as {
      epoch: number
      pendingCommitId: string
    }
    expect(soleEvict.epoch).toBe(2)
    await bSoleSurvivor.confirmPendingCommit(soleEvict.pendingCommitId, 2)
    expect(bSoleSurvivor.exportSecret('kodera-livekit-media-v1').byteLength).toBe(32)

    // 2. Newly added peer conflict during `addMembers` (before CAS completes) aborts persistence:
    const bobScope: ConfidentialScope = {
      kind: 'room',
      ownerId: bob.ownerId,
      organisationId: ORG_ID,
      membershipId: bob.membershipId,
      devicePublicKey: bob.publicKeyHex,
      roomId: ROOM_ID,
    }
    const genBeforeAddConflict = (await bob.store.read(bobScope))!.generation
    const kdr1AfterEvict = (await bob.store.read(bobScope))!
    const bExtraRoster = new BrowserConfidentialRoom(
      bob.makeRoomHost(ROOM_ID),
      bob.ownerId,
      ORG_ID,
      bob.membershipId,
      ROOM_ID,
      bob.deviceId
    )
    await bExtraRoster.restoreRoom(
      bob.publicKey,
      2,
      kdr1AfterEvict.generation,
      kdr1AfterEvict.checkpoint,
      bob.seed,
      [
        { deviceId: alice.deviceId, publicKey: alice.publicKey },
        { deviceId: bob.deviceId, publicKey: bob.publicKey },
      ]
    )
    expect(() => bExtraRoster.exportSecret('kodera-livekit-media-v1')).toThrow('Conflict')
    bExtraRoster.close()
    bExtraRoster.free()
    midCasHook = () => {
      midCasHook = undefined
      expect(() =>
        bSoleSurvivor.rotateEpoch([
          { deviceId: bob.deviceId, publicKey: bob.publicKey },
          { deviceId: carol.deviceId, publicKey: alice.publicKey },
        ])
      ).toThrow('UnauthorisedDevice')
    }
    await expect(
      bSoleSurvivor.addMembers(
        [{ deviceId: carol.deviceId, publicKey: carol.publicKey, keyPackage: carolKp.keyPackage }],
        [
          { deviceId: bob.deviceId, publicKey: bob.publicKey },
          { deviceId: carol.deviceId, publicKey: carol.publicKey },
        ]
      )
    ).rejects.toBe('Storage')
    expect(midCasHook).toBeUndefined()
    // Verify host CAS was aborted via AbortSignal before IndexedDB write: stored generation & pendingSends unchanged!
    const storedAfterAbortedCas = await bob.store.read(bobScope)
    expect(storedAfterAbortedCas?.generation).toBe(genBeforeAddConflict)
    expect(storedAfterAbortedCas?.pendingSends).toEqual([])
    expect(() => bSoleSurvivor.epoch()).toThrow('RestoreRequired')
    bSoleSurvivor.close()
    bSoleSurvivor.free()

    // The same conflict raised after the host already handed the checkpoint and the signed
    // commit + Welcome to storage (store write in flight, host no longer looking at the signal)
    // is still fenced by the store itself: IndexedDB keeps the previous generation and outbox.
    let writeStartedHook: (() => void) | undefined
    const bRestored = new BrowserConfidentialRoom(
      bob.makeRoomHost(ROOM_ID, { onRoomStoreWriteStarted: () => writeStartedHook?.() }),
      bob.ownerId,
      ORG_ID,
      bob.membershipId,
      ROOM_ID,
      bob.deviceId
    )
    const storedBeforeRetry = (await bob.store.read(bobScope))!
    await bRestored.restoreRoom(
      bob.publicKey,
      2,
      storedBeforeRetry.generation,
      storedBeforeRetry.checkpoint,
      bob.seed,
      bobOnlyRoster
    )
    writeStartedHook = () => {
      writeStartedHook = undefined
      expect(() =>
        bRestored.rotateEpoch([
          { deviceId: bob.deviceId, publicKey: bob.publicKey },
          { deviceId: carol.deviceId, publicKey: alice.publicKey },
        ])
      ).toThrow('UnauthorisedDevice')
    }
    await expect(
      bRestored.addMembers(
        [{ deviceId: carol.deviceId, publicKey: carol.publicKey, keyPackage: carolKp.keyPackage }],
        [
          { deviceId: bob.deviceId, publicKey: bob.publicKey },
          { deviceId: carol.deviceId, publicKey: carol.publicKey },
        ]
      )
    ).rejects.toBe('Storage')
    expect(writeStartedHook).toBeUndefined()
    const storedAfterInflightAbort = await bob.store.read(bobScope)
    expect(storedAfterInflightAbort?.generation).toBe(genBeforeAddConflict)
    expect(toHex(storedAfterInflightAbort!.checkpoint)).toBe(toHex(storedBeforeRetry.checkpoint))
    expect(storedAfterInflightAbort?.pendingSends).toEqual([])
    expect(() => bRestored.epoch()).toThrow('RestoreRequired')
    bRestored.close()
    bRestored.free()

    // 3. Out-of-order `confirmPendingCommit` gap (`seq = 6` confirmed while `last_sequence == 1` before
    // earlier `epoch = 1` messages `seq = 2` and `seq = 3`) + pipelined unacknowledged delivery receipts!
    // Re-join a fresh room `ROOM_ID_2` for Alice + Carol to test pipelined receipts + confirm gap cleanly.
    const ROOM_2 = '0195f000-0000-7000-8000-000000000999'
    const carolDev2 = new BrowserConfidentialDevice(
      carol.deviceHost,
      carol.ownerId,
      ORG_ID,
      carol.membershipId,
      carol.deviceId
    )
    const carolCurrentVault = await carol.store.read({
      kind: 'device-vault',
      ownerId: carol.ownerId,
      organisationId: ORG_ID,
      membershipId: carol.membershipId,
      devicePublicKey: carol.publicKeyHex,
    })
    await carolDev2.openDevice(
      carol.publicKey,
      carolCurrentVault!.generation,
      carolCurrentVault!.checkpoint,
      null
    )
    const carolKp2 = (await carolDev2.prepareKeyPackage()) as {
      generation: number
      keyPackage: Uint8Array
      sealedDevice: Uint8Array
    }
    carolDev2.close()
    carolDev2.free()

    const aliceVault2 = await alice.store.read({
      kind: 'device-vault',
      ownerId: alice.ownerId,
      organisationId: ORG_ID,
      membershipId: alice.membershipId,
      devicePublicKey: alice.publicKeyHex,
    })
    const aRoom2 = new BrowserConfidentialRoom(
      alice.makeRoomHost(ROOM_2),
      alice.ownerId,
      ORG_ID,
      alice.membershipId,
      ROOM_2,
      alice.deviceId
    )
    const created2 = (await aRoom2.createRoom(
      alice.publicKey,
      aliceVault2!.generation,
      aliceVault2!.checkpoint,
      null,
      [{ deviceId: carol.deviceId, publicKey: carol.publicKey, keyPackage: carolKp2.keyPackage }]
    )) as { welcome: Uint8Array; pendingCommitId: string }
    const acRoster = [
      { deviceId: alice.deviceId, publicKey: alice.publicKey },
      { deviceId: carol.deviceId, publicKey: carol.publicKey },
    ]
    await aRoom2.confirmPendingCommit(created2.pendingCommitId, 1)

    const cRoom2 = new BrowserConfidentialRoom(
      carol.makeRoomHost(ROOM_2),
      carol.ownerId,
      ORG_ID,
      carol.membershipId,
      ROOM_2,
      carol.deviceId
    )
    await cRoom2.joinRoom(
      carol.publicKey,
      carolKp2.generation,
      carolKp2.sealedDevice,
      carol.seed,
      '0195f000-0000-7000-8000-000000000802',
      1,
      1,
      created2.welcome,
      acRoster
    )

    // Carol sends two epoch-1 messages (`seq = 2` and `seq = 3`) BEFORE Alice's `rotateEpoch` commit (`seq = 4`),
    // AND Alice receives HTTP 201 confirmation (`seq = 4`) BEFORE consuming `seq = 2` and `seq = 3`!
    const cMsg2 = (await cRoom2.sealMessage(encoder.encode('first-pipelined'))) as {
      epoch: number
      ciphertext: Uint8Array
    }
    const cMsg3 = (await cRoom2.sealMessage(encoder.encode('second-pipelined'))) as {
      epoch: number
      ciphertext: Uint8Array
    }
    const aRot = (await aRoom2.rotateEpoch(acRoster)) as {
      commit: Uint8Array
      pendingCommitId: string
    }
    await aRoom2.confirmPendingCommit(aRot.pendingCommitId, 4)
    expect(aRoom2.pendingCommit()).toBeNull()
    // Confirmed commit cannot be rolled back!
    await expect(aRoom2.abortPendingCommit(aRot.pendingCommitId, acRoster)).rejects.toBe('Conflict')

    // Alice opens BOTH `seq = 2` and `seq = 3` without acknowledging `seq = 2` yet, then crashes & restores!
    const opened2 = (await aRoom2.openMessage(
      carol.publicKey,
      cMsg2.epoch,
      cMsg2.ciphertext,
      2
    )) as {
      plaintext: Uint8Array
    }
    const opened3 = (await aRoom2.openMessage(
      carol.publicKey,
      cMsg3.epoch,
      cMsg3.ciphertext,
      3
    )) as {
      plaintext: Uint8Array
      generation: number
      sealedRoom: Uint8Array
    }
    expect(decoder.decode(opened2.plaintext)).toBe('first-pipelined')
    expect(decoder.decode(opened3.plaintext)).toBe('second-pipelined')

    aRoom2.close()
    aRoom2.free()
    const aRoom2Restored = new BrowserConfidentialRoom(
      alice.makeRoomHost(ROOM_2),
      alice.ownerId,
      ORG_ID,
      alice.membershipId,
      ROOM_2,
      alice.deviceId
    )
    await aRoom2Restored.restoreRoom(
      alice.publicKey,
      2,
      opened3.generation,
      opened3.sealedRoom,
      alice.seed,
      acRoster
    )

    // BOTH unacknowledged receipts (`seq = 2` and `seq = 3`) survive crash & restore!
    const rec2 = (await aRoom2Restored.openMessage(
      carol.publicKey,
      cMsg2.epoch,
      cMsg2.ciphertext,
      2
    )) as { plaintext: Uint8Array }
    const rec3 = (await aRoom2Restored.openMessage(
      carol.publicKey,
      cMsg3.epoch,
      cMsg3.ciphertext,
      3
    )) as { plaintext: Uint8Array }
    expect(decoder.decode(rec2.plaintext)).toBe('first-pipelined')
    expect(decoder.decode(rec3.plaintext)).toBe('second-pipelined')

    // Acknowledging `seq = 2` clears ONLY `seq = 2`; `seq = 3` remains recoverable until acknowledged!
    expect(
      ((await aRoom2Restored.acknowledgeDelivery(2)) as { acknowledged: boolean }).acknowledged
    ).toBe(true)
    await expect(
      aRoom2Restored.openMessage(carol.publicKey, cMsg2.epoch, cMsg2.ciphertext, 2)
    ).rejects.toBe('Replay')
    const rec3Still = (await aRoom2Restored.openMessage(
      carol.publicKey,
      cMsg3.epoch,
      cMsg3.ciphertext,
      3
    )) as { plaintext: Uint8Array }
    expect(decoder.decode(rec3Still.plaintext)).toBe('second-pipelined')
    expect(
      ((await aRoom2Restored.acknowledgeDelivery(3)) as { acknowledged: boolean }).acknowledged
    ).toBe(true)

    aRoom1.close()
    aRoom1.free()
    aRoom2Restored.close()
    aRoom2Restored.free()
    cRoom2.close()
    cRoom2.free()
    alice.store.close()
    bob.store.close()
    carol.store.close()
  })

  it('keeps a parked commit through a failed add, withholds a recovered commit from a revoked recipient, and withholds send output after a revocation queued during CAS', async () => {
    const alice = await provisionStoreBackedPeer(
      OWNER_ALICE,
      MEMBER_ALICE,
      DEVICE_ALICE,
      'alice-r2'
    )
    const bob = await provisionStoreBackedPeer(OWNER_BOB, MEMBER_BOB, DEVICE_BOB, 'bob-r2')
    const carol = await provisionStoreBackedPeer(
      OWNER_CAROL,
      MEMBER_CAROL,
      DEVICE_CAROL,
      'carol-r2'
    )
    const keyPackageOf = async (peer: Awaited<ReturnType<typeof provisionStoreBackedPeer>>) => {
      const dev = new BrowserConfidentialDevice(
        peer.deviceHost,
        peer.ownerId,
        ORG_ID,
        peer.membershipId,
        peer.deviceId
      )
      await dev.openDevice(peer.publicKey, peer.generation, peer.sealedDevice, peer.seed)
      const kp = (await dev.prepareKeyPackage()) as {
        generation: number
        keyPackage: Uint8Array
        sealedDevice: Uint8Array
      }
      dev.close()
      dev.free()
      return kp
    }
    const bobKp = await keyPackageOf(bob)
    const carolKp = await keyPackageOf(carol)

    const ROOM_R2 = '0195f000-0000-7000-8000-000000000a01'
    const aliceScope: ConfidentialScope = {
      kind: 'room',
      ownerId: alice.ownerId,
      organisationId: ORG_ID,
      membershipId: alice.membershipId,
      devicePublicKey: alice.publicKeyHex,
      roomId: ROOM_R2,
    }
    const acRoster = [
      { deviceId: alice.deviceId, publicKey: alice.publicKey },
      { deviceId: carol.deviceId, publicKey: carol.publicKey },
    ]
    const abcRoster = [...acRoster, { deviceId: bob.deviceId, publicKey: bob.publicKey }]
    const aliceOnlyRoster = [{ deviceId: alice.deviceId, publicKey: alice.publicKey }]
    const newAliceRoom = (opts?: Parameters<typeof alice.makeRoomHost>[1]) =>
      new BrowserConfidentialRoom(
        alice.makeRoomHost(ROOM_R2, opts),
        alice.ownerId,
        ORG_ID,
        alice.membershipId,
        ROOM_R2,
        alice.deviceId
      )

    const aRoom = newAliceRoom()
    const created = (await aRoom.createRoom(
      alice.publicKey,
      alice.generation,
      alice.sealedDevice,
      alice.seed,
      [{ deviceId: carol.deviceId, publicKey: carol.publicKey, keyPackage: carolKp.keyPackage }]
    )) as { welcome: Uint8Array; pendingCommitId: string }
    await aRoom.confirmPendingCommit(created.pendingCommitId, 1)
    const cRoom = new BrowserConfidentialRoom(
      carol.makeRoomHost(ROOM_R2),
      carol.ownerId,
      ORG_ID,
      carol.membershipId,
      ROOM_R2,
      carol.deviceId
    )
    await cRoom.joinRoom(
      carol.publicKey,
      carolKp.generation,
      carolKp.sealedDevice,
      carol.seed,
      '0195f000-0000-7000-8000-000000000a02',
      1,
      1,
      created.welcome,
      acRoster
    )

    // 1. A failed epoch change leaves a parked confirmed commit exactly as it was.
    // Carol's epoch-1 message (`seq = 2`) is still unread when Alice's rotation is confirmed
    // at `seq = 3`, so the commit stays parked behind the gap.
    const cMsg = (await cRoom.sealMessage(encoder.encode('unread-before-rotation'))) as {
      epoch: number
      ciphertext: Uint8Array
    }
    const aRot = (await aRoom.rotateEpoch(acRoster)) as { pendingCommitId: string }
    await aRoom.confirmPendingCommit(aRot.pendingCommitId, 3)
    expect(aRoom.pendingCommit()).toBeNull()
    const genBeforeFailedAdd = aRoom.generation()
    const storedBeforeFailedAdd = (await alice.store.read(aliceScope))!
    // Bob's key package with its signature corrupted fails inside the staged MLS add.
    const tamperedKp = new Uint8Array(bobKp.keyPackage)
    tamperedKp[tamperedKp.length - 1] = tamperedKp[tamperedKp.length - 1]! ^ 0x01
    await expect(
      aRoom.addMembers(
        [{ deviceId: bob.deviceId, publicKey: bob.publicKey, keyPackage: tamperedKp }],
        abcRoster
      )
    ).rejects.toBe('Crypto')
    expect(aRoom.generation()).toBe(genBeforeFailedAdd)
    expect(aRoom.epoch()).toBe(2)
    const storedAfterFailedAdd = (await alice.store.read(aliceScope))!
    expect(storedAfterFailedAdd.generation).toBe(storedBeforeFailedAdd.generation)
    expect(toHex(storedAfterFailedAdd.checkpoint)).toBe(toHex(storedBeforeFailedAdd.checkpoint))
    // The commit is still parked (confirmed, so not abortable) and the gap still opens.
    await expect(aRoom.abortPendingCommit(aRot.pendingCommitId, acRoster)).rejects.toBe('Conflict')
    const openedGap = (await aRoom.openMessage(
      carol.publicKey,
      cMsg.epoch,
      cMsg.ciphertext,
      2
    )) as {
      plaintext: Uint8Array
    }
    expect(decoder.decode(openedGap.plaintext)).toBe('unread-before-rotation')
    expect(((await aRoom.acknowledgeDelivery(2)) as { acknowledged: boolean }).acknowledged).toBe(
      true
    )

    // 2. A recovered pending commit is never released to a recipient the fresh roster omits.
    const added = (await aRoom.addMembers(
      [{ deviceId: bob.deviceId, publicKey: bob.publicKey, keyPackage: bobKp.keyPackage }],
      abcRoster
    )) as { epoch: number; pendingCommitId: string }
    expect(added.epoch).toBe(3)
    aRoom.close()
    aRoom.free()
    const storedWithPending = (await alice.store.read(aliceScope))!
    expect(storedWithPending.pendingSends).toHaveLength(1)

    const aStillAuthorised = newAliceRoom()
    const restoredFull = (await aStillAuthorised.restoreRoom(
      alice.publicKey,
      3,
      storedWithPending.generation,
      storedWithPending.checkpoint,
      alice.seed,
      abcRoster
    )) as { hasPendingCommit: boolean }
    expect(restoredFull.hasPendingCommit).toBe(true)
    const releasable = aStillAuthorised.pendingCommit() as {
      id: string
      welcome: Uint8Array | null
    } | null
    expect(releasable?.id).toBe(added.pendingCommitId)
    expect(releasable?.welcome?.byteLength).toBeGreaterThan(0)
    aStillAuthorised.close()
    aStillAuthorised.free()

    const aBobRevoked = newAliceRoom()
    const restoredRevoked = (await aBobRevoked.restoreRoom(
      alice.publicKey,
      3,
      storedWithPending.generation,
      storedWithPending.checkpoint,
      alice.seed,
      acRoster
    )) as { hasPendingCommit: boolean }
    expect(restoredRevoked.hasPendingCommit).toBe(true)
    expect(() => aBobRevoked.pendingCommit()).toThrow('UnauthorisedDevice')
    // Withholding is a clean refusal: the handle stays usable and the host aborts the commit.
    expect(aBobRevoked.epoch()).toBe(3)
    await aBobRevoked.abortPendingCommit(added.pendingCommitId, acRoster)
    expect(aBobRevoked.pendingCommit()).toBeNull()
    expect(aBobRevoked.epoch()).toBe(2)
    aBobRevoked.close()
    aBobRevoked.free()

    // 3. A revocation queued while the send's CAS is in flight withholds the output. The ratchet
    // advance is already durable and stands; the handle applies the revocation and stays usable.
    let revokeDuringWrite: (() => void) | undefined
    const sends: [string, (room: BrowserConfidentialRoom) => Promise<unknown>][] = [
      ['mls', (room) => room.sealMessage(encoder.encode('withheld-mls'))],
      ['megolm-key', (room) => room.sealMegolmSessionKey(false)],
      ['megolm-message', (room) => room.sealMegolmMessage(encoder.encode('withheld-megolm'))],
    ]
    for (const [label, send] of sends) {
      const stored = (await alice.store.read(aliceScope))!
      const room = newAliceRoom({ onRoomStoreWriteStarted: () => revokeDuringWrite?.() })
      await room.restoreRoom(
        alice.publicKey,
        2,
        stored.generation,
        stored.checkpoint,
        alice.seed,
        acRoster
      )
      revokeDuringWrite = () => {
        revokeDuringWrite = undefined
        expect(() => room.rotateEpoch(aliceOnlyRoster)).toThrow('Busy')
      }
      await expect(send(room), label).rejects.toBe('UnauthorisedDevice')
      expect(revokeDuringWrite, label).toBeUndefined()
      expect((await alice.store.read(aliceScope))!.generation, label).toBe(stored.generation + 1)
      expect(room.generation(), label).toBe(stored.generation + 1)
      expect(room.epoch(), label).toBe(2)
      room.close()
      room.free()
    }

    // The same holds for an epoch change: the staged commit is durable in the outbox, but neither
    // the commit nor its signed request leaves WASM, `pendingCommit()` refuses it, and the host
    // aborts it by the outbox id.
    const storedBeforeRotation = (await alice.store.read(aliceScope))!
    const aRotating = newAliceRoom({ onRoomStoreWriteStarted: () => revokeDuringWrite?.() })
    await aRotating.restoreRoom(
      alice.publicKey,
      2,
      storedBeforeRotation.generation,
      storedBeforeRotation.checkpoint,
      alice.seed,
      acRoster
    )
    revokeDuringWrite = () => {
      revokeDuringWrite = undefined
      expect(() => aRotating.rotateEpoch(aliceOnlyRoster)).toThrow('Busy')
    }
    await expect(aRotating.rotateEpoch(acRoster)).rejects.toBe('UnauthorisedDevice')
    expect(revokeDuringWrite).toBeUndefined()
    const storedWithheldRotation = (await alice.store.read(aliceScope))!
    expect(storedWithheldRotation.generation).toBe(storedBeforeRotation.generation + 1)
    expect(storedWithheldRotation.pendingSends).toHaveLength(1)
    expect(aRotating.epoch()).toBe(3)
    expect(() => aRotating.pendingCommit()).toThrow('UnauthorisedDevice')
    await aRotating.abortPendingCommit(storedWithheldRotation.pendingSends[0]!.id, aliceOnlyRoster)
    expect(aRotating.pendingCommit()).toBeNull()
    expect(aRotating.epoch()).toBe(2)
    aRotating.close()
    aRotating.free()

    cRoom.close()
    cRoom.free()
    alice.store.close()
    bob.store.close()
    carol.store.close()
  })

  it('gates every publishable output after its last host callback and keeps a superseded parked commit through an aborted epoch change and a restart', async () => {
    const alice = await provisionStoreBackedPeer(
      OWNER_ALICE,
      MEMBER_ALICE,
      DEVICE_ALICE,
      'alice-r3'
    )
    const bob = await provisionStoreBackedPeer(OWNER_BOB, MEMBER_BOB, DEVICE_BOB, 'bob-r3')
    const carol = await provisionStoreBackedPeer(
      OWNER_CAROL,
      MEMBER_CAROL,
      DEVICE_CAROL,
      'carol-r3'
    )
    const keyPackageOf = async (peer: Awaited<ReturnType<typeof provisionStoreBackedPeer>>) => {
      const dev = new BrowserConfidentialDevice(
        peer.deviceHost,
        peer.ownerId,
        ORG_ID,
        peer.membershipId,
        peer.deviceId
      )
      await dev.openDevice(peer.publicKey, peer.generation, peer.sealedDevice, peer.seed)
      const kp = (await dev.prepareKeyPackage()) as {
        generation: number
        keyPackage: Uint8Array
        sealedDevice: Uint8Array
      }
      dev.close()
      dev.free()
      return kp
    }
    const bobKp = await keyPackageOf(bob)
    const carolKp = await keyPackageOf(carol)
    const ROOM_R3 = '0195f000-0000-7000-8000-000000000b01'
    const ROOM_R3_CREATE = '0195f000-0000-7000-8000-000000000b02'
    const aliceScope = (roomId: string): ConfidentialScope => ({
      kind: 'room',
      ownerId: alice.ownerId,
      organisationId: ORG_ID,
      membershipId: alice.membershipId,
      devicePublicKey: alice.publicKeyHex,
      roomId,
    })
    const acRoster = [
      { deviceId: alice.deviceId, publicKey: alice.publicKey },
      { deviceId: carol.deviceId, publicKey: carol.publicKey },
    ]
    const abcRoster = [...acRoster, { deviceId: bob.deviceId, publicKey: bob.publicKey }]
    const aliceOnlyRoster = [{ deviceId: alice.deviceId, publicKey: alice.publicKey }]
    // One-shot hooks: `onHostCheck` runs inside the host's `checkCurrent` callback after
    // `hostChecksToSkip` earlier calls, `onWrite` once the room CAS has reached the store. The
    // synchronous reads call `checkCurrent` twice (opening and final fence); skipping one makes the
    // hook run in the final callback, the last host code before the result is returned.
    let onHostCheck: (() => void) | undefined
    let hostChecksToSkip = 0
    let onWrite: (() => void) | undefined
    const newAliceRoom = (roomId: string) =>
      new BrowserConfidentialRoom(
        alice.makeRoomHost(roomId, {
          current: () => {
            if (onHostCheck && hostChecksToSkip > 0) {
              hostChecksToSkip -= 1
              return true
            }
            const hook = onHostCheck
            onHostCheck = undefined
            hook?.()
            return true
          },
          onRoomStoreWriteStarted: () => {
            const hook = onWrite
            onWrite = undefined
            hook?.()
          },
        }),
        alice.ownerId,
        ORG_ID,
        alice.membershipId,
        roomId,
        alice.deviceId
      )
    const restoreAlice = async (roomId: string, epoch: number, roster: typeof acRoster) => {
      const stored = (await alice.store.read(aliceScope(roomId)))!
      const room = newAliceRoom(roomId)
      await room.restoreRoom(
        alice.publicKey,
        epoch,
        stored.generation,
        stored.checkpoint,
        alice.seed,
        roster
      )
      return room
    }

    // A. `createRoom(peers)`: a peer revoked while the second (room) CAS is in flight never receives
    // the Welcome or the signed commit; the staged creation commit is aborted by its outbox id.
    const vaultBeforeCreate = (await alice.store.read({
      kind: 'device-vault',
      ownerId: alice.ownerId,
      organisationId: ORG_ID,
      membershipId: alice.membershipId,
      devicePublicKey: alice.publicKeyHex,
    }))!
    const aCreate = newAliceRoom(ROOM_R3_CREATE)
    onWrite = () => {
      expect(() => aCreate.rotateEpoch(aliceOnlyRoster)).toThrow('Busy')
    }
    await expect(
      aCreate.createRoom(
        alice.publicKey,
        vaultBeforeCreate.generation,
        vaultBeforeCreate.checkpoint,
        null,
        [{ deviceId: carol.deviceId, publicKey: carol.publicKey, keyPackage: carolKp.keyPackage }]
      )
    ).rejects.toBe('UnauthorisedDevice')
    expect(onWrite).toBeUndefined()
    const storedWithheldCreate = (await alice.store.read(aliceScope(ROOM_R3_CREATE)))!
    expect(storedWithheldCreate.generation).toBe(2)
    expect(storedWithheldCreate.pendingSends).toHaveLength(1)
    expect(aCreate.epoch()).toBe(1)
    expect(() => aCreate.pendingCommit()).toThrow('UnauthorisedDevice')
    await aCreate.abortPendingCommit(storedWithheldCreate.pendingSends[0]!.id, aliceOnlyRoster)
    expect(aCreate.pendingCommit()).toBeNull()
    expect(aCreate.epoch()).toBe(0)
    aCreate.close()
    aCreate.free()

    // Room for B-D: Alice creates with Carol and Bob; both join from the Welcome.
    const vaultBeforeRoom = (await alice.store.read({
      kind: 'device-vault',
      ownerId: alice.ownerId,
      organisationId: ORG_ID,
      membershipId: alice.membershipId,
      devicePublicKey: alice.publicKeyHex,
    }))!
    let aRoom = newAliceRoom(ROOM_R3)
    const created = (await aRoom.createRoom(
      alice.publicKey,
      vaultBeforeRoom.generation,
      vaultBeforeRoom.checkpoint,
      null,
      [
        { deviceId: carol.deviceId, publicKey: carol.publicKey, keyPackage: carolKp.keyPackage },
        { deviceId: bob.deviceId, publicKey: bob.publicKey, keyPackage: bobKp.keyPackage },
      ]
    )) as { welcome: Uint8Array; pendingCommitId: string }
    await aRoom.confirmPendingCommit(created.pendingCommitId, 1)
    const cRoom = new BrowserConfidentialRoom(
      carol.makeRoomHost(ROOM_R3),
      carol.ownerId,
      ORG_ID,
      carol.membershipId,
      ROOM_R3,
      carol.deviceId
    )
    await cRoom.joinRoom(
      carol.publicKey,
      carolKp.generation,
      carolKp.sealedDevice,
      carol.seed,
      '0195f000-0000-7000-8000-000000000b03',
      1,
      1,
      created.welcome,
      abcRoster
    )

    // B. `exportSecret`: an omission queued during its final host check withholds the media secret.
    expect(aRoom.exportSecret('kodera-livekit-media-v1').byteLength).toBe(32)
    hostChecksToSkip = 1
    onHostCheck = () => {
      expect(() => aRoom.rotateEpoch(acRoster)).toThrow('Busy')
    }
    expect(() => aRoom.exportSecret('kodera-livekit-media-v1')).toThrow('UnauthorisedDevice')
    expect(onHostCheck).toBeUndefined()
    // The revocation was applied cleanly: the handle is usable, and with Bob still a leaf nothing
    // keyed to this epoch is released any more.
    expect(aRoom.epoch()).toBe(1)
    expect(() => aRoom.exportSecret('kodera-livekit-media-v1')).toThrow('UnauthorisedDevice')
    aRoom.close()
    aRoom.free()

    // C. Superseded parked commit. Carol's epoch-1 message (`seq = 2`) is unread when Alice's
    // rotation is confirmed at `seq = 3`, so it parks. Alice then rotates again; Bob is revoked
    // while that rotation's CAS is in flight, so its output is withheld.
    aRoom = await restoreAlice(ROOM_R3, 1, abcRoster)
    const cMsg = (await cRoom.sealMessage(encoder.encode('still-unread'))) as {
      epoch: number
      ciphertext: Uint8Array
    }
    const parkedRot = (await aRoom.rotateEpoch(abcRoster)) as { pendingCommitId: string }
    await aRoom.confirmPendingCommit(parkedRot.pendingCommitId, 3)
    onWrite = () => {
      expect(() => aRoom.rotateEpoch(acRoster)).toThrow('Busy')
    }
    await expect(aRoom.rotateEpoch(abcRoster)).rejects.toBe('UnauthorisedDevice')
    expect(onWrite).toBeUndefined()
    expect(aRoom.epoch()).toBe(3)
    // Reads wait while the staged rotation carries the parked commit: the cursor does not move.
    await expect(aRoom.openMessage(carol.publicKey, cMsg.epoch, cMsg.ciphertext, 2)).rejects.toBe(
      'Conflict'
    )
    // The worker restarts before aborting: the superseded commit and its checkpoint survive in KDR1.
    aRoom.close()
    aRoom.free()
    const storedWithheld = (await alice.store.read(aliceScope(ROOM_R3)))!
    expect(storedWithheld.pendingSends).toHaveLength(1)
    aRoom = await restoreAlice(ROOM_R3, 3, acRoster)
    expect(() => aRoom.pendingCommit()).toThrow('UnauthorisedDevice')
    await aRoom.abortPendingCommit(storedWithheld.pendingSends[0]!.id, acRoster)
    expect(aRoom.epoch()).toBe(2)
    // The parked commit is back exactly: still confirmed (not abortable) and its gap still opens.
    await expect(aRoom.abortPendingCommit(parkedRot.pendingCommitId, acRoster)).rejects.toBe(
      'Conflict'
    )
    const opened = (await aRoom.openMessage(carol.publicKey, cMsg.epoch, cMsg.ciphertext, 2)) as {
      plaintext: Uint8Array
    }
    expect(decoder.decode(opened.plaintext)).toBe('still-unread')
    aRoom.close()
    aRoom.free()

    // D. `pendingCommit()`: an omission queued during its final host check withholds the commit and
    // Welcome even though the roster authorised every recipient when the result was built.
    aRoom = await restoreAlice(ROOM_R3, 2, abcRoster)
    const rotAll = (await aRoom.rotateEpoch(abcRoster)) as { pendingCommitId: string }
    aRoom.close()
    aRoom.free()
    aRoom = await restoreAlice(ROOM_R3, 3, abcRoster)
    expect((aRoom.pendingCommit() as { id: string } | null)?.id).toBe(rotAll.pendingCommitId)
    hostChecksToSkip = 1
    onHostCheck = () => {
      expect(() => aRoom.rotateEpoch(acRoster)).toThrow('Busy')
    }
    expect(() => aRoom.pendingCommit()).toThrow('UnauthorisedDevice')
    expect(onHostCheck).toBeUndefined()
    expect(aRoom.epoch()).toBe(3)
    expect(() => aRoom.pendingCommit()).toThrow('UnauthorisedDevice')
    await aRoom.abortPendingCommit(rotAll.pendingCommitId, acRoster)
    expect(aRoom.pendingCommit()).toBeNull()
    aRoom.close()
    aRoom.free()

    // E. `removeMembers` and `addMembers`: a revocation queued while the CAS is in flight withholds
    // the commit (and Welcome); the staged commit is aborted by its outbox id.
    aRoom = await restoreAlice(ROOM_R3, 2, acRoster)
    onWrite = () => {
      expect(() => aRoom.rotateEpoch(aliceOnlyRoster)).toThrow('Busy')
    }
    await expect(aRoom.removeMembers([bob.deviceId], acRoster)).rejects.toBe('UnauthorisedDevice')
    expect(onWrite).toBeUndefined()
    const storedWithheldRemoval = (await alice.store.read(aliceScope(ROOM_R3)))!
    expect(storedWithheldRemoval.pendingSends).toHaveLength(1)
    expect(() => aRoom.pendingCommit()).toThrow('UnauthorisedDevice')
    await aRoom.abortPendingCommit(storedWithheldRemoval.pendingSends[0]!.id, aliceOnlyRoster)
    aRoom.close()
    aRoom.free()
    aRoom = await restoreAlice(ROOM_R3, 2, acRoster)
    const removedBob = (await aRoom.removeMembers([bob.deviceId], acRoster)) as {
      epoch: number
      pendingCommitId: string
    }
    await aRoom.confirmPendingCommit(removedBob.pendingCommitId, 4)
    const bobVault = (await bob.store.read({
      kind: 'device-vault',
      ownerId: bob.ownerId,
      organisationId: ORG_ID,
      membershipId: bob.membershipId,
      devicePublicKey: bob.publicKeyHex,
    }))!
    const bobDev2 = new BrowserConfidentialDevice(
      bob.deviceHost,
      bob.ownerId,
      ORG_ID,
      bob.membershipId,
      bob.deviceId
    )
    await bobDev2.openDevice(bob.publicKey, bobVault.generation, bobVault.checkpoint, null)
    const bobKp2 = (await bobDev2.prepareKeyPackage()) as { keyPackage: Uint8Array }
    bobDev2.close()
    bobDev2.free()
    onWrite = () => {
      expect(() => aRoom.rotateEpoch(aliceOnlyRoster)).toThrow('Busy')
    }
    await expect(
      aRoom.addMembers(
        [{ deviceId: bob.deviceId, publicKey: bob.publicKey, keyPackage: bobKp2.keyPackage }],
        abcRoster
      )
    ).rejects.toBe('UnauthorisedDevice')
    expect(onWrite).toBeUndefined()
    const storedWithheldAdd = (await alice.store.read(aliceScope(ROOM_R3)))!
    expect(storedWithheldAdd.pendingSends).toHaveLength(1)
    expect(() => aRoom.pendingCommit()).toThrow('UnauthorisedDevice')
    await aRoom.abortPendingCommit(storedWithheldAdd.pendingSends[0]!.id, aliceOnlyRoster)
    expect(aRoom.epoch()).toBe(removedBob.epoch)
    aRoom.close()
    aRoom.free()

    cRoom.close()
    cRoom.free()
    alice.store.close()
    bob.store.close()
    carol.store.close()
  })

  it('validates rosters against every binding a superseded parked commit retains, live during CAS, on restore and while a restore opens', async () => {
    const alice = await provisionStoreBackedPeer(
      OWNER_ALICE,
      MEMBER_ALICE,
      DEVICE_ALICE,
      'alice-r4'
    )
    const bob = await provisionStoreBackedPeer(OWNER_BOB, MEMBER_BOB, DEVICE_BOB, 'bob-r4')
    const carol = await provisionStoreBackedPeer(
      OWNER_CAROL,
      MEMBER_CAROL,
      DEVICE_CAROL,
      'carol-r4'
    )
    // A second key for Bob's device ID: a roster binding it contradicts Bob's retained binding.
    const bobOtherKey = await provisionStoreBackedPeer(
      OWNER_BOB,
      MEMBER_BOB,
      DEVICE_BOB,
      'bob-r4-other'
    )
    expect(toHex(bobOtherKey.publicKey)).not.toBe(toHex(bob.publicKey))
    const keyPackageOf = async (peer: Awaited<ReturnType<typeof provisionStoreBackedPeer>>) => {
      const dev = new BrowserConfidentialDevice(
        peer.deviceHost,
        peer.ownerId,
        ORG_ID,
        peer.membershipId,
        peer.deviceId
      )
      await dev.openDevice(peer.publicKey, peer.generation, peer.sealedDevice, peer.seed)
      const kp = (await dev.prepareKeyPackage()) as {
        generation: number
        keyPackage: Uint8Array
        sealedDevice: Uint8Array
      }
      dev.close()
      dev.free()
      return kp
    }
    const bobKp = await keyPackageOf(bob)
    const carolKp = await keyPackageOf(carol)
    const ROOM_R4 = '0195f000-0000-7000-8000-000000000c01'
    const aliceScope: ConfidentialScope = {
      kind: 'room',
      ownerId: alice.ownerId,
      organisationId: ORG_ID,
      membershipId: alice.membershipId,
      devicePublicKey: alice.publicKeyHex,
      roomId: ROOM_R4,
    }
    const acRoster = [
      { deviceId: alice.deviceId, publicKey: alice.publicKey },
      { deviceId: carol.deviceId, publicKey: carol.publicKey },
    ]
    const abcRoster = [...acRoster, { deviceId: bob.deviceId, publicKey: bob.publicKey }]
    const reboundRoster = [
      ...acRoster,
      { deviceId: bob.deviceId, publicKey: bobOtherKey.publicKey },
    ]
    let onWrite: (() => void) | undefined
    // One-shot hook in the host's next `checkCurrent` callback (for `restoreRoom`, its opening
    // fence: the first host code to run, before the actor has finished opening the room).
    let onHostCheck: (() => void) | undefined
    const newAliceRoom = () =>
      new BrowserConfidentialRoom(
        alice.makeRoomHost(ROOM_R4, {
          current: () => {
            const hook = onHostCheck
            onHostCheck = undefined
            hook?.()
            return true
          },
          onRoomStoreWriteStarted: () => {
            const hook = onWrite
            onWrite = undefined
            hook?.()
          },
        }),
        alice.ownerId,
        ORG_ID,
        alice.membershipId,
        ROOM_R4,
        alice.deviceId
      )
    const restoreAlice = async (epoch: number, roster: typeof acRoster) => {
      const stored = (await alice.store.read(aliceScope))!
      const room = newAliceRoom()
      await room.restoreRoom(
        alice.publicKey,
        epoch,
        stored.generation,
        stored.checkpoint,
        alice.seed,
        roster
      )
      return room
    }

    let aRoom = newAliceRoom()
    const created = (await aRoom.createRoom(
      alice.publicKey,
      alice.generation,
      alice.sealedDevice,
      alice.seed,
      [
        { deviceId: carol.deviceId, publicKey: carol.publicKey, keyPackage: carolKp.keyPackage },
        { deviceId: bob.deviceId, publicKey: bob.publicKey, keyPackage: bobKp.keyPackage },
      ]
    )) as { welcome: Uint8Array; pendingCommitId: string }
    await aRoom.confirmPendingCommit(created.pendingCommitId, 1)
    const cRoom = new BrowserConfidentialRoom(
      carol.makeRoomHost(ROOM_R4),
      carol.ownerId,
      ORG_ID,
      carol.membershipId,
      ROOM_R4,
      carol.deviceId
    )
    await cRoom.joinRoom(
      carol.publicKey,
      carolKp.generation,
      carolKp.sealedDevice,
      carol.seed,
      '0195f000-0000-7000-8000-000000000c02',
      1,
      1,
      created.welcome,
      abcRoster
    )

    // Alice removes Bob while Carol's `seq = 2` is unread; the removal is confirmed at `seq = 3`
    // and parks. From here on Bob's ID/key binding survives only in that parked commit's rollback
    // directories (the live roster and leaf directory are Alice + Carol).
    const cMsg = (await cRoom.sealMessage(encoder.encode('unread-before-removal'))) as {
      epoch: number
      ciphertext: Uint8Array
    }
    const removal = (await aRoom.removeMembers([bob.deviceId], acRoster)) as {
      pendingCommitId: string
    }
    await aRoom.confirmPendingCommit(removal.pendingCommitId, 3)

    // 1. Live: a rotation stages over the parked removal, so the removal moves into the staged
    // commit. A roster that rebinds Bob's ID, arriving while that rotation's CAS is in flight,
    // contradicts a retained binding: it quarantines at once and aborts the write.
    const storedBeforeRotation = (await alice.store.read(aliceScope))!
    // What the contradicting roster sync returned, recorded inside the store callback: it must
    // quarantine at once (`UnauthorisedDevice`), not be queued (`Busy`) behind the write.
    let duringWrite: string | undefined
    onWrite = () => {
      try {
        aRoom.rotateEpoch(reboundRoster)
        duringWrite = 'accepted'
      } catch (err) {
        duringWrite = String(err)
      }
    }
    await expect(aRoom.rotateEpoch(acRoster)).rejects.toBe('Storage')
    expect(duringWrite).toBe('UnauthorisedDevice')
    const storedAfterAbortedRotation = (await alice.store.read(aliceScope))!
    expect(storedAfterAbortedRotation.generation).toBe(storedBeforeRotation.generation)
    expect(toHex(storedAfterAbortedRotation.checkpoint)).toBe(
      toHex(storedBeforeRotation.checkpoint)
    )
    expect(storedAfterAbortedRotation.pendingSends).toEqual([])
    expect(() => aRoom.epoch()).toThrow('RestoreRequired')
    aRoom.close()
    aRoom.free()

    // 2. Restart: stage the rotation over the parked removal, then restore. The fresh roster is
    // checked against the parked removal's bindings too, exactly as the live actor checks it.
    aRoom = await restoreAlice(2, acRoster)
    const rotation = (await aRoom.rotateEpoch(acRoster)) as { pendingCommitId: string }
    aRoom.close()
    aRoom.free()
    const stored = (await alice.store.read(aliceScope))!
    const rebound = newAliceRoom()
    await expect(
      rebound.restoreRoom(
        alice.publicKey,
        3,
        stored.generation,
        stored.checkpoint,
        alice.seed,
        reboundRoster
      )
    ).rejects.toBe('UnauthorisedDevice')
    rebound.close()
    rebound.free()

    // 3. Restart under the consistent roster, with roster syncs racing the restore: a sync that
    // rebinds Bob's ID, then one that omits Bob. Bob's binding exists only in the checkpoint's
    // nested rollback directories, so it must be in the busy binding view before any host code
    // runs: the rebinding sync quarantines at once (`UnauthorisedDevice`, not a queued `Busy` that
    // the omission would then erase), and the restore never publishes the staged rotation.
    const syncRacingRestore = (room: BrowserConfidentialRoom) => {
      const results: string[] = []
      for (const roster of [reboundRoster, acRoster]) {
        try {
          room.rotateEpoch(roster).catch(() => undefined)
          results.push('accepted')
        } catch (err) {
          results.push(String(err))
        }
      }
      return results
    }
    // a. Inside the restore's opening `checkCurrent` callback.
    const racedInFence = newAliceRoom()
    let inFence: string[] = []
    onHostCheck = () => {
      inFence = syncRacingRestore(racedInFence)
    }
    await expect(
      racedInFence.restoreRoom(
        alice.publicKey,
        3,
        stored.generation,
        stored.checkpoint,
        alice.seed,
        acRoster
      )
    ).rejects.toBe('RestoreRequired')
    expect(onHostCheck).toBeUndefined()
    expect(inFence[0]).toBe('UnauthorisedDevice')
    expect(() => racedInFence.pendingCommit()).toThrow('RestoreRequired')
    racedInFence.close()
    racedInFence.free()
    // b. Synchronously, after `restoreRoom` returns and before its body runs.
    const racedAfterCall = newAliceRoom()
    const restoring = racedAfterCall.restoreRoom(
      alice.publicKey,
      3,
      stored.generation,
      stored.checkpoint,
      alice.seed,
      acRoster
    )
    const afterCall = syncRacingRestore(racedAfterCall)
    await expect(restoring).rejects.toBe('RestoreRequired')
    expect(afterCall[0]).toBe('UnauthorisedDevice')
    expect(() => racedAfterCall.pendingCommit()).toThrow('RestoreRequired')
    racedAfterCall.close()
    racedAfterCall.free()
    const storedAfterRacedRestores = (await alice.store.read(aliceScope))!
    expect(storedAfterRacedRestores.generation).toBe(stored.generation)
    expect(toHex(storedAfterRacedRestores.checkpoint)).toBe(toHex(stored.checkpoint))

    // Positive control: the same checkpoint restores under a consistent roster and releases.
    aRoom = await restoreAlice(3, acRoster)
    expect((aRoom.pendingCommit() as { id: string } | null)?.id).toBe(rotation.pendingCommitId)
    // The live actor refuses the rebinding roster the same way (synchronous roster ingestion).
    expect(() => aRoom.abortPendingCommit(rotation.pendingCommitId, reboundRoster)).toThrow(
      'UnauthorisedDevice'
    )
    aRoom.close()
    aRoom.free()
    aRoom = await restoreAlice(3, acRoster)
    await aRoom.abortPendingCommit(rotation.pendingCommitId, acRoster)
    const opened = (await aRoom.openMessage(carol.publicKey, cMsg.epoch, cMsg.ciphertext, 2)) as {
      plaintext: Uint8Array
    }
    expect(decoder.decode(opened.plaintext)).toBe('unread-before-removal')
    aRoom.close()
    aRoom.free()

    cRoom.close()
    cRoom.free()
    alice.store.close()
    bob.store.close()
    carol.store.close()
    bobOtherKey.store.close()
  })
})
