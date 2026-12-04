// @vitest-environment node
// End to end over the compiled 9A WASM, real IndexedDB-backed `ConfidentialStateStore` and real
// WebCrypto: the production room engine (worker side) and controller (page side), with an
// in-memory relay that reproduces Core's ordered feed, roster and Welcome addressing.
import {
  decryptConfidentialAttachment,
  encryptConfidentialAttachment,
} from './attachment-crypto.worker'
import { webcrypto } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiProblem } from '../../api/client'
import { clearLocalSessionStorage } from '../../auth/localSession'
import { createTestVaultIndexedDb } from '../espace/matrix/testVaultIdb'
import {
  ConfidentialRoomController,
  type ConfidentialRoomRelay,
  type VerifiedDevices,
} from './confidential-room-controller'
import {
  base64,
  base64Bytes,
  type ConfidentialEnvelopePage,
  type ConfidentialEpochCommitted,
} from './confidential-room-http'
import type { RoomEnvelope, RoomReply, RoomRequest } from './confidential-room-protocol'
import {
  ConfidentialRoomEngine,
  historyScopeRoomId,
  unwrapRoomCheckpoint,
} from './confidential-room.worker-core'
import { ConfidentialDeviceUnavailableError } from './confidential-channel-room'
import { decodeDeviceHttpRecord } from './device-http-record'
import { initializeConfidentialState, type ConfidentialStateStore } from './local-state'
import initializeNative, {
  BrowserConfidentialDevice,
  BrowserConfidentialRoom,
  BrowserMlsDevice,
} from './native/kodera_rs.js'

const ORG = '01950000-0000-7000-8000-0000000000a1'
const ROOM = '01950000-0000-7000-8000-0000000000a3'
const CHANNEL = '00000000-0000-4000-8000-0000000000c1'
const encoder = new TextEncoder()
const decoder = new TextDecoder()

function hex(bytes: Uint8Array): string {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
}
async function sha(bytes: Uint8Array): Promise<string> {
  const copy = new Uint8Array(bytes)
  return hex(new Uint8Array(await webcrypto.subtle.digest('SHA-256', copy)))
}
/** Core's own registered 409 (it ran the operation and refused it). */
function conflict(): ApiProblem {
  return new ApiProblem({
    type: 'https://kodera.io/problems/conflict',
    status: 409,
    title: 'Conflict',
  })
}
/** Core's 409 for a key whose first request is still running: decides nothing. */
function inFlight(): ApiProblem {
  return new ApiProblem({
    type: 'https://kodera.io/problems/idempotency-key-in-flight',
    status: 409,
    title: 'Conflict',
  })
}
/** An unregistered 409 (an edge, not Core): decides nothing. */
function edgeConflict(): ApiProblem {
  return new ApiProblem({ type: null, status: 409, title: 'Conflict' })
}
function uuid(n: number): string {
  return `01950000-0000-7000-8000-${n.toString(16).padStart(12, '0')}`
}
function kwe1(vaultId: Uint8Array, seed: Uint8Array, kdv1: Uint8Array): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(56 + kdv1.byteLength)
  out.set(encoder.encode('KWE1'))
  out.set(vaultId, 4)
  out.set(seed, 20)
  new DataView(out.buffer).setUint32(52, kdv1.byteLength)
  out.set(kdv1, 56)
  return out
}
function kdh1(record: object): Uint8Array<ArrayBuffer> {
  const body = encoder.encode(JSON.stringify(record))
  const out = new Uint8Array(8 + body.length)
  out.set(encoder.encode('KDH1'))
  new DataView(out.buffer).setUint32(4, body.length)
  out.set(body, 8)
  return out
}

interface Peer {
  readonly name: string
  readonly ownerId: string
  readonly membershipId: string
  readonly deviceId: string
  readonly publicKey: Uint8Array<ArrayBuffer>
  readonly publicKeyHex: string
  readonly signingKey: string
  readonly store: ConfidentialStateStore
  readonly keyPackage: Uint8Array<ArrayBuffer>
  /** Every KeyPackage the device prepared, in order (a re-admission claims the next one). */
  readonly keyPackages: readonly Uint8Array<ArrayBuffer>[]
}

/** Device created, admitted and holding one KeyPackage, stored as the device worker stores it. */
async function provision(n: number, name: string, packages = 1): Promise<Peer> {
  const ownerId = uuid(0xb0 + n),
    membershipId = uuid(0xc0 + n),
    deviceId = uuid(0xd0 + n)
  const store = await initializeConfidentialState(ownerId)
  const seed = webcrypto.getRandomValues(new Uint8Array(32))
  const vaultId = webcrypto.getRandomValues(new Uint8Array(16))
  vaultId[6] = ((vaultId[6] ?? 0) & 0x0f) | 0x40
  vaultId[8] = ((vaultId[8] ?? 0) & 0x3f) | 0x80
  let initial: Uint8Array | null = null
  const bootstrap = {
    checkCurrent: () => true,
    async compareAndSwapDevice(text: string, sealed: Uint8Array) {
      const meta = JSON.parse(text) as {
        expectedGeneration: number
        generation: number
        devicePublicKey: string
      }
      initial = new Uint8Array(sealed)
      const digest = new Uint8Array(
        await webcrypto.subtle.digest('SHA-256', new Uint8Array(sealed))
      )
      const ack = new Uint8Array(192)
      let offset = 0
      const put = (chunk: Uint8Array) => {
        ack.set(chunk, offset)
        offset += chunk.byteLength
      }
      put(encoder.encode('KDA1'))
      put(encoder.encode(ownerId))
      put(encoder.encode(ORG))
      put(encoder.encode(membershipId))
      put(Buffer.from(meta.devicePublicKey, 'hex'))
      const gens = new DataView(new ArrayBuffer(16))
      gens.setBigUint64(0, BigInt(meta.expectedGeneration))
      gens.setBigUint64(8, BigInt(meta.generation))
      put(new Uint8Array(gens.buffer))
      put(digest)
      return ack
    },
  }
  const creator = new BrowserMlsDevice(bootstrap, ownerId, ORG, membershipId)
  await creator.createDevice(encoder.encode(name), seed, true)
  const publicKey = new Uint8Array(creator.publicKey() as Uint8Array)
  creator.close()
  creator.free()
  // Admission and KeyPackage preparation only capture the sealed device; storage comes after.
  let sealed: Uint8Array = initial!
  const capture = {
    checkCurrent: () => true,
    async compareAndSwapDevice(text: string, next: Uint8Array) {
      const meta = JSON.parse(text) as { deviceGeneration: number }
      sealed = new Uint8Array(next)
      return { deviceGeneration: meta.deviceGeneration, sealedDeviceSha256: await sha(next) }
    },
  }
  const device = new BrowserConfidentialDevice(capture, ownerId, ORG, membershipId, deviceId)
  const admitted = (await device.admitDevice(publicKey, 1, initial, seed)) as { generation: number }
  const prepared: { generation: number; keyPackage: Uint8Array }[] = []
  for (let i = 0; i < packages; i++)
    prepared.push(
      (await device.prepareKeyPackage()) as { generation: number; keyPackage: Uint8Array }
    )
  const pkg = prepared.at(-1)!
  device.close()
  device.free()
  const nativeGeneration = pkg.generation
  expect(nativeGeneration).toBe(admitted.generation + packages)
  const publicKeyHex = hex(publicKey)
  const recordId = uuid(0xe0 + n)
  const record = kdh1({
    version: 1,
    recordId,
    scope: [ownerId, ORG, membershipId, publicKeyHex],
    nativeGeneration,
    sealedSha256: await sha(sealed),
    admission: {
      operationId: uuid(0xf0 + n),
      bodySha256: '1'.repeat(64),
      deviceId,
      responseSha256: '2'.repeat(64),
    },
    pending: null,
    publication: null,
  })
  // Host generation G >= native generation N, as the device worker keeps it.
  const scope = {
    kind: 'device-vault' as const,
    ownerId,
    organisationId: ORG,
    membershipId,
    devicePublicKey: publicKeyHex,
  }
  for (let g = 0; g < nativeGeneration + 1; g++)
    await store.compareAndSwap([
      {
        scope,
        expectedGeneration: g,
        state: {
          checkpoint: kwe1(vaultId, seed, sealed),
          pendingSends: [{ id: recordId, ciphertext: record }],
        },
      },
    ])
  return {
    name,
    ownerId,
    membershipId,
    deviceId,
    publicKey,
    publicKeyHex,
    signingKey: base64(publicKey),
    store,
    keyPackage: new Uint8Array(prepared[0]!.keyPackage),
    keyPackages: prepared.map((item) => new Uint8Array(item.keyPackage)),
  }
}

/** Replaces the next opened plaintext: what a malicious authorised member could have sealed. */
const forge: { next: ((plaintext: Uint8Array) => Uint8Array) | null } = { next: null }
class ForgingRoom extends BrowserConfidentialRoom {
  override async openMessage(
    ...args: Parameters<BrowserConfidentialRoom['openMessage']>
  ): ReturnType<BrowserConfidentialRoom['openMessage']> {
    const opened = await super.openMessage(...args)
    const replace = forge.next
    if (replace === null) return opened
    forge.next = null
    return { ...opened, plaintext: replace(opened.plaintext) }
  }
}

/** Keeps the last native room handle per device, so a test can stage a removal directly. */
const handles = new Map<string, BrowserConfidentialRoom>()
class CapturingRoom extends BrowserConfidentialRoom {
  constructor(...args: ConstructorParameters<typeof BrowserConfidentialRoom>) {
    super(...args)
    handles.set(args[5] as string, this)
  }
}

function engineFor(
  peer: Peer,
  epochs?: number[],
  Room: typeof BrowserConfidentialRoom = BrowserConfidentialRoom,
  historyMaxItems?: number
): ConfidentialRoomEngine {
  return new ConfidentialRoomEngine({
    ...(historyMaxItems === undefined ? {} : { historyMaxItems }),
    Room,
    store: peer.store,
    scope: {
      ownerId: peer.ownerId,
      organisationId: ORG,
      membershipId: peer.membershipId,
      deviceId: peer.deviceId,
      devicePublicKey: peer.publicKeyHex,
    },
    fence: () => {},
    attachments: {
      encrypt: encryptConfidentialAttachment,
      decrypt: decryptConfidentialAttachment,
    },
    ...(epochs ? { onEpochConfirmed: (event) => epochs.push(event.epoch) } : {}),
  })
}
function portFor(engine: ConfidentialRoomEngine, log?: RoomRequest['op'][]) {
  return (request: RoomRequest): Promise<RoomReply> => {
    log?.push(request.op)
    // Structured clone, as a MessagePort would apply.
    return engine.handle(structuredClone(request))
  }
}

/** Core relay semantics needed here: ordered feed, roster, epochs, Welcome addressing. */
class FakeCore {
  /** The channel Core bound this relay to (discovery returns it). */
  channelId = CHANNEL
  readonly envelopes: (RoomEnvelope & { readonly recipient: string | null })[] = []
  readonly roster = new Map<string, Peer>()
  readonly blobs = new Map<string, Uint8Array<ArrayBuffer>>()
  readonly sent: { body: Uint8Array; key: string }[] = []
  epoch = 0
  rekeyRequired = false
  /** `network`: refused before Core accepts it; `lost`: accepted, then the response is lost. */
  failNextCommit: 'network' | 'lost' | 409 | 'in-flight' | 'edge-409' | null = null
  /** Commit POSTs Core received (replays included). */
  commitCalls = 0
  /** Feed page size (Core serves 100). */
  pageSize = 100
  /** Devices Core no longer admits (revoked): a commit naming one is refused with 404. */
  readonly revoked = new Set<string>()
  /** Errors the next claims throw, in order. */
  readonly claimFailures: unknown[] = []
  /** The epoch each device was (last) admitted at: Core's per-reader visibility. */
  readonly #joined = new Map<string, number>()
  /** KeyPackages of each device consumed by an accepted add. */
  readonly #consumed = new Map<string, number>()
  /** The next feed read after an accepted commit fails (the add's follow-up drain). */
  failListAfterCommit = false
  /** The feed never reaches its head (to exhaust the page budget). */
  endless = false
  verifyFails = false
  verifiedRoomId = ROOM
  lists = 0
  /** Core records the roster accepted at each epoch and serves it on commits and Welcomes. */
  servesRosters = true
  readonly #rosters = new Map<number, string[]>()
  /** The next feed reads return a terminal page with nothing past the cursor (stale). */
  staleLists = 0
  /** The next claim answers 404 (the target has not published a package yet). */
  claimMissingOnce = false
  readonly settled: string[] = []
  /** Discovery returns this master key instead of the device's own (a replaced bundle). */
  readonly masterKeys = new Map<string, string>()
  readonly #commits = new Map<string, ConfidentialEpochCommitted>()
  #failNextList = false
  verified = new Map<string, 'signed' | 'missing'>()
  #sequence = 0
  #ids = 0x9000

  /** Core's idempotency window expired: an accepted commit no longer replays by its key. */
  forgetReplays(): void {
    this.#commits.clear()
  }
  #rosterOf(epoch: number) {
    if (!this.servesRosters) return undefined
    const ids = this.#rosters.get(epoch)
    if (ids === undefined) return undefined
    return ids.map((id) => {
      const p = peers.get(id)!
      return { deviceId: p.deviceId, publicKey: p.publicKey, signingKey: p.signingKey }
    })
  }
  #append(
    kind: RoomEnvelope['kind'],
    sender: string,
    ciphertext: Uint8Array,
    recipient: string | null
  ) {
    this.envelopes.push({
      id: uuid(++this.#ids),
      kind,
      epoch: this.epoch,
      sequence: ++this.#sequence,
      senderDeviceId: sender,
      ciphertext: new Uint8Array(ciphertext),
      recipient,
    })
    return this.#sequence
  }
  relay(peer: Peer): ConfidentialRoomRelay {
    return {
      list: async (after: number): Promise<ConfidentialEnvelopePage> => {
        this.lists += 1
        if (this.#failNextList) {
          this.#failNextList = false
          throw new TypeError('network')
        }
        const stale = this.staleLists > 0
        if (stale) this.staleLists -= 1
        // Core shows a reader what it was admitted to: from its (latest) admission epoch on.
        const joined = this.#joined.get(peer.deviceId) ?? 0
        const visible = stale
          ? []
          : this.envelopes.filter(
              (e) =>
                e.sequence > after &&
                (e.recipient === null || e.recipient === peer.deviceId) &&
                (e.kind === 'commit' ? e.epoch > joined : e.epoch >= joined)
            )
        const page = visible.slice(0, this.pageSize)
        return {
          roomId: ROOM,
          epoch: this.epoch,
          rekeyRequired: this.rekeyRequired,
          hasMore: this.endless || visible.length > this.pageSize,
          nextAfter: page.at(-1)?.sequence ?? after,
          devices: [...this.roster.values()].map((p) => ({
            deviceId: p.deviceId,
            publicKey: p.publicKey,
            signingKey: p.signingKey,
          })),
          envelopes: page.map(({ recipient: _r, ...e }) => {
            const roster = e.kind === 'application' ? undefined : this.#rosterOf(e.epoch)
            return roster ? { ...e, roster } : e
          }),
        }
      },
      send: async (body, key) => {
        this.sent.push({ body, key })
        const parsed = JSON.parse(decoder.decode(body)) as Record<string, unknown>
        expect(Object.keys(parsed).sort()).toEqual(['ciphertext', 'deviceId', 'epoch', 'signature'])
        expect(parsed.deviceId).toBe(peer.deviceId)
        if (parsed.epoch !== this.epoch) throw conflict()
        const sequence = this.#append(
          'application',
          peer.deviceId,
          base64Bytes(parsed.ciphertext, 16, 262_144),
          null
        )
        return { envelopeId: uuid(this.#ids), sequence, epoch: this.epoch }
      },
      commit: async (body, key) => {
        this.commitCalls += 1
        // Core replays an accepted operation by its idempotency key.
        const replayed = this.#commits.get(key)
        if (replayed) return replayed
        const failure = this.failNextCommit
        if (failure !== null && failure !== 'lost') {
          this.failNextCommit = null
          if (failure === 409) throw conflict()
          if (failure === 'in-flight') throw inFlight()
          if (failure === 'edge-409') throw edgeConflict()
          throw new TypeError('network')
        }
        const parsed = JSON.parse(decoder.decode(body)) as Record<string, unknown>
        expect(parsed.deviceId).toBe(peer.deviceId)
        if (parsed.epoch !== this.epoch) throw conflict()
        const ids = parsed.deviceIds as string[]
        if (ids.some((id) => this.revoked.has(id)))
          throw new ApiProblem({
            type: 'https://kodera.io/problems/not-found',
            status: 404,
            title: 'Not Found',
          })
        const added = ids.filter((id) => !this.roster.has(id))
        this.epoch += 1
        this.#rosters.set(this.epoch, [...ids])
        const commitSequence = this.#append(
          'commit',
          peer.deviceId,
          base64Bytes(parsed.ciphertext, 16, 262_144),
          null
        )
        for (const id of added) {
          expect(typeof parsed.welcome).toBe('string')
          this.#append('welcome', peer.deviceId, base64Bytes(parsed.welcome, 16, 262_144), id)
          this.roster.set(id, peers.get(id)!)
          this.#joined.set(id, this.epoch)
          this.#consumed.set(id, (this.#consumed.get(id) ?? 0) + 1)
        }
        // A device the commit leaves out is removed from the room.
        for (const id of [...this.roster.keys()]) if (!ids.includes(id)) this.roster.delete(id)
        const response = {
          epoch: this.epoch,
          commitEnvelopeId: uuid(this.#ids),
          commitSequence,
          headSequence: this.#sequence,
          deviceIds: ids,
        }
        this.#commits.set(key, response)
        if (this.failListAfterCommit) {
          this.failListAfterCommit = false
          this.#failNextList = true
        }
        if (failure === 'lost') {
          this.failNextCommit = null
          throw new TypeError('network')
        }
        return response
      },
      claim: async (target, epoch) => {
        expect(epoch).toBe(this.epoch)
        if (this.claimMissingOnce) {
          this.claimMissingOnce = false
          throw new ApiProblem({ type: null, status: 404, title: 'Not Found' })
        }
        if (this.claimFailures.length > 0) throw this.claimFailures.shift()
        const p = peers.get(target)!
        const keyPackage = p.keyPackages[this.#consumed.get(target) ?? 0] ?? p.keyPackage
        return { deviceId: target, publicKey: p.publicKey, keyPackage, epoch }
      },
      settleClaim: (target, epoch) => {
        this.settled.push(`${target}@${epoch}`)
      },
      upload: async (ciphertext, digest) => {
        expect(await sha(ciphertext)).toBe(digest)
        const ref = uuid(++this.#ids)
        this.blobs.set(ref, new Uint8Array(ciphertext))
        return ref
      },
      download: async (ref, bytes) => {
        const blob = this.blobs.get(ref)!
        expect(blob.byteLength).toBe(bytes)
        return new Uint8Array(blob)
      },
      verify: async (): Promise<{
        roomId: string
        channelId: string
        devices: VerifiedDevices
      }> => {
        if (this.verifyFails) throw new TypeError('network')
        return {
          roomId: this.verifiedRoomId,
          channelId: this.channelId,
          devices: [...this.roster.values()].map((p) => {
            const state = this.verified.get(p.deviceId) ?? 'signed'
            return {
              deviceId: p.deviceId,
              state,
              signingKey: state === 'signed' ? p.signingKey : null,
              masterKey:
                state === 'signed' ? (this.masterKeys.get(p.deviceId) ?? masterKeyOf(p)) : null,
              code:
                state === 'signed'
                  ? ['0001', '0002', '0003', '0004', '0005', '0006', '0007', '0008']
                  : null,
            }
          }),
        }
      },
    }
  }
}
const peers = new Map<string, Peer>()
/** A stand-in public master key (canonical base64 of 32 bytes), distinct per device. */
function masterKeyOf(peer: Peer): string {
  return `M${peer.signingKey.slice(1)}`
}
function controllerFor(
  peer: Peer,
  engine: ConfidentialRoomEngine,
  core: FakeCore,
  extra: {
    ops?: RoomRequest['op'][]
    port?: (request: RoomRequest) => Promise<RoomReply>
    attachments?: boolean
    pageBudget?: number
  } = {}
): ConfidentialRoomController {
  return new ConfidentialRoomController({
    roomId: ROOM,
    channelId: CHANNEL,
    deviceId: peer.deviceId,
    signingKey: peer.signingKey,
    port: extra.port ?? portFor(engine, extra.ops),
    relay: core.relay(peer),
    attachments: extra.attachments ?? false,
    ...(extra.pageBudget === undefined ? {} : { pageBudget: extra.pageBudget }),
  })
}

describe('confidential room engine and controller over the compiled 9A WASM', () => {
  beforeAll(async () => {
    const wasm = await readFile(
      fileURLToPath(new URL('./native/kodera_rs_bg.wasm', import.meta.url))
    )
    await initializeNative({ module_or_path: wasm })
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
    peers.clear()
    handles.clear()
  })
  afterEach(() => {
    clearLocalSessionStorage()
    vi.unstubAllGlobals()
  })

  it('creates, adds a device, exchanges text and a sealed attachment, and survives a restart', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    peers.set(alice.deviceId, alice).set(bob.deviceId, bob)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)

    // Room creation rebinds the device vault atomically with the first room record.
    const deviceScope = {
      kind: 'device-vault' as const,
      ownerId: alice.ownerId,
      organisationId: ORG,
      membershipId: alice.membershipId,
      devicePublicKey: alice.publicKeyHex,
    }
    const before = (await alice.store.read(deviceScope))!
    const beforeRecord = await decodeDeviceHttpRecord(before.pendingSends[0]!.ciphertext)
    const aliceEpochs: number[] = []
    const aliceEngine = engineFor(alice, aliceEpochs)
    const created = await aliceEngine.handle({ op: 'create', roomId: ROOM })
    expect(created).toEqual({ kind: 'state', epoch: 0, pendingCommit: null, aborted: false })
    const after = (await alice.store.read(deviceScope))!
    const afterRecord = await decodeDeviceHttpRecord(after.pendingSends[0]!.ciphertext)
    expect(after.generation).toBe(before.generation + 1)
    expect(afterRecord.nativeGeneration).toBe(beforeRecord.nativeGeneration + 1)
    expect(afterRecord.sealedSha256).toBe(await sha(after.checkpoint.subarray(56)))
    expect(after.checkpoint.subarray(0, 52)).toEqual(before.checkpoint.subarray(0, 52))
    expect({ ...afterRecord, nativeGeneration: 0, sealedSha256: '' }).toEqual({
      ...beforeRecord,
      nativeGeneration: 0,
      sealedSha256: '',
    })
    const storedRoom = (await alice.store.read({ ...deviceScope, kind: 'room', roomId: ROOM }))!
    expect(unwrapRoomCheckpoint(storedRoom.checkpoint).epoch).toBe(0)

    const aliceRoom = controllerFor(alice, aliceEngine, core, { attachments: true })
    expect((await aliceRoom.sync()).phase).toBe('ready')
    // Alone in the room, with its own roster key: nothing to compare yet.
    expect(aliceRoom.getSnapshot().boundary).toBe('confidential-verified')

    // Contract: drain, claim at the current epoch, stage, publish, confirm.
    expect(await aliceRoom.addDevice(bob.deviceId)).toBe(true)
    expect(core.epoch).toBe(1)
    expect(aliceRoom.getSnapshot().epoch).toBe(1)
    expect(aliceEpochs).toEqual([0, 1])
    expect(core.envelopes.map((e) => e.kind)).toEqual(['commit', 'welcome'])

    // The new device is listed and unverified until someone compares its code.
    expect(aliceRoom.getSnapshot().boundary).toBe('confidential-unverified')

    const bobEngine = engineFor(bob, undefined, ForgingRoom)
    const bobRoom = controllerFor(bob, bobEngine, core, { attachments: true })
    const joined = await bobRoom.sync()
    expect(joined.phase).toBe('ready')
    expect(joined.epoch).toBe(1)

    // Text plus a sealed attachment: the relay only ever sees ciphertext.
    const file = encoder.encode('quarterly numbers: 42')
    expect(
      await aliceRoom.send('hello bob', [
        { name: 'q4.txt', mime: 'text/plain', bytes: new Uint8Array(file) },
      ])
    ).toBe(true)
    const own = aliceRoom.getSnapshot().items.at(-1)!
    expect(own).toMatchObject({ own: true, state: 'delivered', message: { text: 'hello bob' } })
    const [blob] = [...core.blobs.values()]
    expect(blob!.byteLength).toBe(file.byteLength + 16)
    expect(decoder.decode(blob!)).not.toContain('quarterly')
    for (const envelope of core.envelopes)
      expect(decoder.decode(envelope.ciphertext)).not.toContain('hello bob')

    const received = await bobRoom.sync()
    const message = received.items.at(-1)!
    expect(message).toMatchObject({
      own: false,
      senderDeviceId: alice.deviceId,
      state: 'delivered',
      message: { text: 'hello bob' },
    })
    const meta = message.message!.attachments[0]!
    expect(meta).toMatchObject({ name: 'q4.txt', mime: 'text/plain', size: file.byteLength })
    expect(Object.keys(meta).sort()).toEqual([
      'attachmentId',
      'attachmentRef',
      'mime',
      'name',
      'size',
    ])
    const opened = await bobRoom.openAttachment(meta.attachmentId, meta.attachmentRef, meta.size)
    expect(decoder.decode(opened)).toBe('quarterly numbers: 42')

    // A later message reusing a known attachment ID cannot substitute its key: it is skipped and
    // the original download still opens with the first descriptor.
    const evil = await encryptConfidentialAttachment({
      context: { roomId: ROOM, epoch: 1, attachmentId: meta.attachmentId },
      plaintext: encoder.encode('attacker numbers: 99'.padEnd(meta.size, '!')),
    })
    forge.next = () =>
      encoder.encode(
        JSON.stringify({
          v: 1,
          text: 'swap',
          attachments: [
            {
              attachmentId: meta.attachmentId,
              attachmentRef: uuid(9),
              name: 'q4.txt',
              mime: 'text/plain',
              size: meta.size,
              descriptor: evil.secretDescriptor,
            },
          ],
        })
      )
    expect(await aliceRoom.send('innocent')).toBe(true)
    const afterForgery = await bobRoom.sync()
    expect(forge.next).toBeNull()
    expect(afterForgery.items.map((i) => i.message?.text)).toEqual(['hello bob'])
    const reopened = await bobRoom.openAttachment(meta.attachmentId, meta.attachmentRef, meta.size)
    expect(decoder.decode(reopened)).toBe('quarterly numbers: 42')

    expect(await bobRoom.send('hi alice')).toBe(true)
    expect((await aliceRoom.sync()).items.at(-1)).toMatchObject({
      own: false,
      message: { text: 'hi alice', attachments: [] },
    })

    // Restart: a fresh engine restores from IndexedDB. Consumed sequences are not delivered
    // again; what was delivered (and this device's own sent message) comes from the encrypted
    // history the worker wrote before acknowledging.
    bobRoom.close()
    bobEngine.close()
    const bobAgain = controllerFor(bob, engineFor(bob), core, { attachments: true })
    const restored = await bobAgain.sync()
    expect(restored.items.map((i) => [i.own, i.message?.text])).toEqual([
      [false, 'hello bob'],
      [true, 'hi alice'],
    ])
    expect(restored.items[0]!.message!.attachments[0]).toEqual(meta)
    expect(await aliceRoom.send('after restart')).toBe(true)
    expect((await bobAgain.sync()).items.map((i) => i.message?.text)).toEqual([
      'hello bob',
      'hi alice',
      'after restart',
    ])
    // History is sealed at rest: no plaintext in the stored records.
    const historyScope = {
      kind: 'room' as const,
      ownerId: bob.ownerId,
      organisationId: ORG,
      membershipId: bob.membershipId,
      devicePublicKey: bob.publicKeyHex,
      roomId: await historyScopeRoomId(ROOM),
    }
    const sealedHistory = (await bob.store.read(historyScope))!
    expect(decoder.decode(sealedHistory.checkpoint)).not.toContain('hello bob')

    // A valid cross-signing bundle proves key possession only: the badge needs a person to
    // compare the security code and pin the master key.
    await bobAgain.refreshVerification()
    expect(bobAgain.getSnapshot().boundary).toBe('confidential-unverified')
    expect(bobAgain.trustDevice(bob.deviceId)).toBe(false)
    expect(bobAgain.trustDevice(alice.deviceId)).toBe(true)
    expect(bobAgain.getSnapshot().boundary).toBe('confidential-verified')
    core.verified.set(alice.deviceId, 'missing')
    await bobAgain.refreshVerification()
    expect(bobAgain.getSnapshot().boundary).toBe('confidential-unverified')
    core.rekeyRequired = true
    await bobAgain.sync()
    expect(bobAgain.getSnapshot().boundary).toBe('confidential-unverified')
    expect(await bobAgain.send('blocked')).toBe(false)
    expect(bobAgain.getSnapshot().failure).toBe('rekey-required')

    // Discovery binds the relay to another channel: refuse it for good and never send there.
    core.rekeyRequired = false
    core.channelId = uuid(10)
    const sentBefore = core.sent.length
    await bobAgain.refreshVerification()
    expect(bobAgain.getSnapshot()).toMatchObject({
      phase: 'error',
      failure: 'channel-mismatch',
      boundary: 'confidential-unavailable',
      items: [],
    })
    core.channelId = CHANNEL
    await bobAgain.sync()
    expect(await bobAgain.send('elsewhere')).toBe(false)
    expect(bobAgain.getSnapshot().failure).toBe('channel-mismatch')
    expect(core.sent.length).toBe(sentBefore)
  })

  it('aborts a stored change Core refused, republishes one whose response was lost, and aborts on 409', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    const dave = await provision(4, 'dave')
    for (const p of [alice, bob, carol, dave]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const ops: RoomRequest['op'][] = []
    const room = controllerFor(alice, engine, core, { ops })
    await room.sync()

    // The commit POST fails before Core accepts it, and bob's device is revoked meanwhile.
    // Retry restores and republishes under the same operation ID; Core refuses it (404) with
    // its head still at epoch 0: positive evidence, so the change is aborted by its ID.
    core.failNextCommit = 'network'
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(core.epoch).toBe(0)
    core.revoked.add(bob.deviceId)
    ops.length = 0
    expect((await room.sync()).failure).toBe('conflict')
    expect(ops[0]).toBe('restore')
    expect(ops).toContain('abort')
    expect(ops).not.toContain('confirm')
    expect(core.envelopes.filter((e) => e.kind === 'commit')).toHaveLength(0)
    // The room is usable again (no lingering staged change refusing sends).
    expect((await room.sync()).phase).toBe('ready')
    expect(await room.send('after retry')).toBe(true)
    core.revoked.delete(bob.deviceId)
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    expect(core.epoch).toBe(1)

    // Core accepts the next change but its response is lost. A fresh worker restores, finds
    // the recipient in the roster, republishes under the same operation ID and confirms.
    core.failNextCommit = 'lost'
    expect(await room.addDevice(carol.deviceId)).toBe(false)
    expect(core.epoch).toBe(2)
    engine.close()
    ops.length = 0
    const restarted = controllerFor(alice, engineFor(alice), core, { ops })
    const synced = await restarted.sync()
    expect(synced.phase).toBe('ready')
    expect(ops.slice(0, 3)).toEqual(['restore', 'marks', 'confirm'])
    expect(synced.epoch).toBe(2)
    expect(core.epoch).toBe(2)
    expect(await restarted.send('after republish')).toBe(true)

    // Relay refuses the next change (stale epoch): the controller aborts it by ID.
    core.failNextCommit = 409
    ops.length = 0
    expect(await restarted.addDevice(dave.deviceId)).toBe(false)
    expect(restarted.getSnapshot().failure).toBe('conflict')
    expect(ops).toContain('abort')
    expect(restarted.getSnapshot().epoch).toBe(2)
    // Nothing is left to publish after the abort.
    const engine3 = engineFor(alice)
    const state = await engine3.handle({
      op: 'restore',
      roomId: ROOM,
      roster: [...core.roster.values()].map((p) => ({
        deviceId: p.deviceId,
        publicKey: p.publicKey,
      })),
    })
    expect(state).toMatchObject({ kind: 'state', epoch: 2, pendingCommit: null })
  })

  it('reads an envelope again after a refused step, and adds only after reaching the head', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    for (const p of [alice, bob, carol]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const aliceEngine = engineFor(alice)
    await aliceEngine.handle({ op: 'create', roomId: ROOM })
    const aliceRoom = controllerFor(alice, aliceEngine, core)
    await aliceRoom.sync()
    expect(await aliceRoom.addDevice(bob.deviceId)).toBe(true)
    const bobEngine = engineFor(bob)
    let refuseOnce = true
    let conflictsLeft = 0
    const bobOps: RoomRequest['op'][] = []
    const bobPort = (request: RoomRequest): Promise<RoomReply> => {
      bobOps.push(request.op)
      if (request.op === 'ingest' && refuseOnce) {
        refuseOnce = false
        return Promise.resolve({ kind: 'refused', code: 'storage' })
      }
      if (request.op === 'ingest' && conflictsLeft > 0) {
        conflictsLeft -= 1
        return Promise.resolve({ kind: 'refused', code: 'conflict' })
      }
      return bobEngine.handle(structuredClone(request))
    }
    const bobRoom = controllerFor(bob, bobEngine, core, { port: bobPort })
    expect((await bobRoom.sync()).phase).toBe('ready')
    expect(await aliceRoom.send('first')).toBe(true)
    expect(await bobRoom.sync()).toMatchObject({ phase: 'error', failure: 'storage' })
    // The cursor stayed before the refused envelope: Retry restores the handle and delivers it.
    bobOps.length = 0
    expect((await bobRoom.sync()).items.map((i) => i.message?.text)).toEqual(['first'])
    expect(bobOps[0]).toBe('restore')
    // Still `Conflict` after the restore-and-retry: the envelope is not skipped either.
    expect(await aliceRoom.send('second')).toBe(true)
    conflictsLeft = 2
    expect(await bobRoom.sync()).toMatchObject({ phase: 'error', failure: 'conflict' })
    expect((await bobRoom.sync()).items.map((i) => i.message?.text)).toEqual(['first', 'second'])

    // The page budget runs out before the head: no epoch change is staged.
    core.endless = true
    const listsBefore = core.lists
    expect(await aliceRoom.addDevice(carol.deviceId)).toBe(false)
    expect(aliceRoom.getSnapshot().failure).toBe('not-ready')
    expect(core.lists - listsBefore).toBe(1000)
    expect(core.epoch).toBe(1)
    core.endless = false

    // Core accepted the add but the follow-up read failed: the snapshot already lists the new
    // device and drops the earlier verification, so no stale "verified" badge survives.
    expect(aliceRoom.trustDevice(bob.deviceId)).toBe(true)
    await aliceRoom.sync()
    expect(aliceRoom.getSnapshot().boundary).toBe('confidential-verified')
    core.failListAfterCommit = true
    expect(await aliceRoom.addDevice(carol.deviceId)).toBe(false)
    expect(core.epoch).toBe(2)
    const snapshot = aliceRoom.getSnapshot()
    expect(snapshot.roster.map((m) => m.deviceId)).toContain(carol.deviceId)
    expect(snapshot.verification).toEqual([])
    expect(snapshot.boundary).toBe('confidential-unverified')
  })

  it('stops with catch-up-required when a relay without per-epoch rosters serves an older Welcome', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    for (const p of [alice, bob, carol]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.servesRosters = false
    core.roster.set(alice.deviceId, alice)
    const aliceEngine = engineFor(alice)
    await aliceEngine.handle({ op: 'create', roomId: ROOM })
    const aliceRoom = controllerFor(alice, aliceEngine, core)
    await aliceRoom.sync()
    expect(await aliceRoom.addDevice(bob.deviceId)).toBe(true)
    expect(await aliceRoom.addDevice(carol.deviceId)).toBe(true)
    // Bob first reads after both adds: Core serves only the current roster (with carol), so
    // the epoch-1 Welcome cannot be checked against the members it really had.
    const bobRoom = controllerFor(bob, engineFor(bob), core)
    expect(await bobRoom.sync()).toMatchObject({ phase: 'error', failure: 'catch-up-required' })
    expect(await bobRoom.send('never')).toBe(false)
    // Carol joined at the head and is unaffected.
    const carolRoom = controllerFor(carol, engineFor(carol), core)
    expect((await carolRoom.sync()).phase).toBe('ready')
  })

  it('applies missed membership changes with the roster of each epoch, for members and joiners', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    const dave = await provision(4, 'dave')
    for (const p of [alice, bob, carol, dave]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const aliceEngine = engineFor(alice)
    await aliceEngine.handle({ op: 'create', roomId: ROOM })
    const aliceRoom = controllerFor(alice, aliceEngine, core)
    await aliceRoom.sync()
    expect(await aliceRoom.addDevice(bob.deviceId)).toBe(true)
    const bobRoom = controllerFor(bob, engineFor(bob), core)
    expect((await bobRoom.sync()).phase).toBe('ready')
    // Bob is away while alice adds carol, then dave: two membership changes to apply offline.
    expect(await aliceRoom.addDevice(carol.deviceId)).toBe(true)
    expect(await aliceRoom.addDevice(dave.deviceId)).toBe(true)
    expect(await aliceRoom.send('all four of us')).toBe(true)
    expect(await bobRoom.sync()).toMatchObject({ phase: 'ready', epoch: 3, failure: null })
    expect(bobRoom.getSnapshot().items.at(-1)?.message?.text).toBe('all four of us')
    // Carol first reads after dave's add: her epoch-2 Welcome is checked with the epoch-2 roster.
    const carolRoom = controllerFor(carol, engineFor(carol), core)
    expect(await carolRoom.sync()).toMatchObject({ phase: 'ready', epoch: 3 })
    expect(carolRoom.getSnapshot().items.at(-1)?.message?.text).toBe('all four of us')
    expect(await carolRoom.send('carol here')).toBe(true)
    expect((await bobRoom.sync()).items.at(-1)?.message?.text).toBe('carol here')
  })

  it('restarts past an applied peer commit while its own later change is parked', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    const dave = await provision(4, 'dave')
    for (const p of [alice, bob, carol, dave]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const aliceEngine = engineFor(alice)
    await aliceEngine.handle({ op: 'create', roomId: ROOM })
    const aliceRoom = controllerFor(alice, aliceEngine, core)
    await aliceRoom.sync()
    expect(await aliceRoom.addDevice(bob.deviceId)).toBe(true)
    const bobRoom = controllerFor(bob, engineFor(bob), core)
    await bobRoom.sync()
    // Bob adds carol: alice never sees carol's Welcome, so her next commit leaves a gap.
    expect(await bobRoom.addDevice(carol.deviceId)).toBe(true)
    expect((await aliceRoom.sync()).epoch).toBe(2)
    core.failListAfterCommit = true
    expect(await aliceRoom.addDevice(dave.deviceId)).toBe(false)
    expect(core.epoch).toBe(3)
    // A fresh page reads from sequence zero: the applied commits are replays, the parked own
    // change is finalized by its echo, and nothing loops on Conflict.
    aliceEngine.close()
    const restarted = controllerFor(alice, engineFor(alice), core)
    expect(await restarted.sync()).toMatchObject({ phase: 'ready', epoch: 3, failure: null })
    expect(await restarted.send('after the gap')).toBe(true)
    const daveRoom = controllerFor(dave, engineFor(dave), core)
    expect((await daveRoom.sync()).items.at(-1)?.message?.text).toBe('after the gap')
  })

  it('reconciles a commit Core accepted past its replay window instead of rolling it back', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    await room.sync()
    core.failNextCommit = 'lost'
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(core.epoch).toBe(1)
    // The republished body now meets the epoch check again (409): the feed proves acceptance.
    core.forgetReplays()
    engine.close()
    const ops: RoomRequest['op'][] = []
    const restarted = controllerFor(alice, engineFor(alice), core, { ops })
    expect(await restarted.sync()).toMatchObject({ phase: 'ready', epoch: 1, failure: null })
    expect(ops).toContain('confirm')
    expect(ops).not.toContain('abort')
    expect(core.envelopes.filter((e) => e.kind === 'commit')).toHaveLength(1)
    expect(await restarted.send('kept')).toBe(true)
    const bobRoom = controllerFor(bob, engineFor(bob), core)
    expect((await bobRoom.sync()).items.at(-1)?.message?.text).toBe('kept')
  })

  it('drops the verified label for an unconfirmed add and for a replaced master key', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    for (const p of [alice, bob, carol]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    await room.sync()
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    expect(room.trustDevice(bob.deviceId)).toBe(true)
    expect((await room.sync()).boundary).toBe('confidential-verified')
    // Core now serves a different master key for bob (same signing key): polling notices.
    core.masterKeys.set(bob.deviceId, `X${bob.signingKey.slice(1)}`)
    expect((await room.sync()).boundary).toBe('confidential-unverified')
    core.masterKeys.clear()
    expect((await room.sync()).boundary).toBe('confidential-verified')
    // Core accepts carol's add but the response is lost: the label drops before the POST.
    core.failNextCommit = 'lost'
    expect(await room.addDevice(carol.deviceId)).toBe(false)
    expect(room.getSnapshot().verification).toEqual([])
    expect(room.getSnapshot().boundary).not.toBe('confidential-verified')
  })

  it('refuses an add over a stale terminal page and retires a claim key Core refused', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    for (const p of [alice, bob, carol]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    await room.sync()
    // The target has not published a package yet: the 404 retires the operation key.
    core.claimMissingOnce = true
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(core.settled).toEqual([`${bob.deviceId}@0`])
    expect(core.epoch).toBe(0)
    // From here the relay serves terminal pages that never reach the commit alice confirms.
    core.staleLists = 3
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    expect(core.epoch).toBe(1)
    const before = core.envelopes.length
    expect(await room.addDevice(carol.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('not-ready')
    expect(core.envelopes).toHaveLength(before)
    expect(await room.addDevice(carol.deviceId)).toBe(true)
  })

  it('confirms a change Core accepted before its recipient left, and aborts only on evidence', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    for (const p of [alice, bob, carol]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    await room.sync()
    // Core accepts bob's add, the response is lost, bob's device is revoked and Core's replay
    // window passes: the republished change meets Core's epoch check (409), and the feed
    // proves Core accepted it, so it is confirmed although bob is no longer in the roster.
    core.failNextCommit = 'lost'
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(core.epoch).toBe(1)
    core.roster.delete(bob.deviceId)
    core.revoked.add(bob.deviceId)
    core.forgetReplays()
    engine.close()
    const ops: RoomRequest['op'][] = []
    const restarted = controllerFor(alice, engineFor(alice), core, { ops })
    expect(await restarted.sync()).toMatchObject({ phase: 'ready', epoch: 1, failure: null })
    expect(ops).toContain('confirm')
    expect(ops).not.toContain('abort')

    // Carol's add is accepted and its answer lost, then the feed serves stale terminal pages:
    // Core's head (2) is past the staged epoch (1) but no commit for epoch 2 is visible.
    // Incomplete evidence: the change stays staged, nothing is aborted.
    core.revoked.delete(bob.deviceId)
    core.roster.set(bob.deviceId, bob)
    core.failNextCommit = 'lost'
    expect(await restarted.addDevice(carol.deviceId)).toBe(false)
    expect(core.epoch).toBe(2)
    core.forgetReplays()
    core.staleLists = 2
    ops.length = 0
    const again = controllerFor(alice, engineFor(alice), core, { ops })
    expect(await again.sync()).toMatchObject({ phase: 'error', failure: 'not-ready' })
    expect(ops).not.toContain('abort')
    expect(ops).not.toContain('confirm')
    // The feed is whole again: the commit is found and confirmed.
    expect(await again.sync()).toMatchObject({ phase: 'ready', epoch: 2, failure: null })
    expect(ops).toContain('confirm')
    expect(ops).not.toContain('abort')
    expect(await again.send('after the recovered change')).toBe(true)
  })

  it('keeps a change staged on an in-flight or unregistered 409 and publishes it again', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    for (const p of [alice, bob, carol]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const ops: RoomRequest['op'][] = []
    const room = controllerFor(alice, engine, core, { ops })
    await room.sync()
    for (const [failure, target] of [
      ['in-flight', bob],
      ['edge-409', carol],
    ] as const) {
      const epoch = core.epoch
      core.failNextCommit = failure
      ops.length = 0
      expect(await room.addDevice(target.deviceId)).toBe(false)
      expect(ops).not.toContain('abort')
      expect(core.epoch).toBe(epoch)
      // The claim was used by a change that may still be accepted: its key is kept.
      expect(core.settled).not.toContain(`${target.deviceId}@${epoch}`)
      // The staged change is published again under the same operation ID and confirmed.
      expect(await room.sync()).toMatchObject({ phase: 'ready', epoch: epoch + 1 })
      expect(ops).toContain('confirm')
      expect(ops).not.toContain('abort')
    }
  })

  it('keeps the confirmed-sequence watermark across a restart', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    for (const p of [alice, bob, carol]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    await room.sync()
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    engine.close()
    // After a restart the relay serves terminal pages that stop before the commit alice
    // confirmed (same head epoch): the restored watermark still refuses the add.
    core.staleLists = 4
    const restarted = controllerFor(alice, engineFor(alice), core)
    expect((await restarted.sync()).phase).not.toBe('ready')
    const before = core.envelopes.length
    expect(await restarted.addDevice(carol.deviceId)).toBe(false)
    expect(restarted.getSnapshot().failure).toBe('not-ready')
    expect(core.envelopes).toHaveLength(before)
    core.staleLists = 0
    expect(await restarted.addDevice(carol.deviceId)).toBe(true)
    expect(core.epoch).toBe(2)
  })

  it('searches a long feed for an accepted commit across restarts from sealed progress', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    for (const p of [alice, bob, carol]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    await room.sync()
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    for (const text of ['one', 'two', 'three', 'four', 'five'])
      expect(await room.send(text)).toBe(true)
    // Core accepts carol's add, the answer is lost and Core's replay window passes.
    core.failNextCommit = 'lost'
    expect(await room.addDevice(carol.deviceId)).toBe(false)
    core.forgetReplays()
    engine.close()
    // One envelope per page and two pages per attempt: the commit is the 7th envelope alice
    // sees, so no single attempt reaches it. Each restart resumes from the sealed position.
    core.pageSize = 1
    const ops: RoomRequest['op'][] = []
    let attempts = 0
    while (!ops.includes('confirm') && attempts < 6) {
      attempts += 1
      const restarted = controllerFor(alice, engineFor(alice), core, { ops, pageBudget: 2 })
      await restarted.sync()
    }
    expect(ops).toContain('confirm')
    expect(ops).not.toContain('abort')
    expect(attempts).toBe(4)
    expect(core.envelopes.filter((e) => e.kind === 'commit')).toHaveLength(2)
  })

  it('keeps a claim key on an uncertain answer and refuses a claim it cannot retain', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    await room.sync()
    core.claimFailures.push(inFlight(), edgeConflict(), new TypeError('network'))
    for (let i = 0; i < 3; i++) expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(core.settled).toEqual([])
    // The adapter refuses to claim without a durable key: `storage`, and nothing is settled.
    core.claimFailures.push(new ConfidentialDeviceUnavailableError('storage'))
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('storage')
    expect(core.settled).toEqual([])
    expect(await room.addDevice(bob.deviceId)).toBe(true)
  })

  it('rejoins from a new Welcome after a removal and re-admission, without touching the old group', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob', 2)
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const aliceEngine = engineFor(alice, undefined, CapturingRoom)
    await aliceEngine.handle({ op: 'create', roomId: ROOM })
    const aliceRoom = controllerFor(alice, aliceEngine, core)
    await aliceRoom.sync()
    expect(await aliceRoom.addDevice(bob.deviceId)).toBe(true)
    const bobEngine = engineFor(bob)
    const bobRoom = controllerFor(bob, bobEngine, core)
    expect((await bobRoom.sync()).phase).toBe('ready')
    expect(await aliceRoom.send('before the removal')).toBe(true)
    expect((await bobRoom.sync()).items.at(-1)?.message?.text).toBe('before the removal')
    bobEngine.close()

    // Alice removes bob (a real MLS removal), and Core accepts it on her next open.
    await handles
      .get(alice.deviceId)!
      .removeMembers([bob.deviceId], [{ deviceId: alice.deviceId, publicKey: alice.publicKey }])
    aliceEngine.close()
    const aliceAgain = controllerFor(alice, engineFor(alice), core)
    expect(await aliceAgain.sync()).toMatchObject({ phase: 'ready', epoch: 2 })
    expect(core.roster.has(bob.deviceId)).toBe(false)
    expect(await aliceAgain.send('while bob is out')).toBe(true)
    // Then alice adds bob again with his next KeyPackage: a Welcome at epoch 3.
    expect(await aliceAgain.addDevice(bob.deviceId)).toBe(true)
    expect(core.epoch).toBe(3)

    // Bob's browser still holds the epoch-1 group: it stops before using it.
    const bobOps: RoomRequest['op'][] = []
    const bobBack = controllerFor(bob, engineFor(bob), core, { ops: bobOps })
    expect(await bobBack.sync()).toMatchObject({
      phase: 'error',
      failure: 're-admission-required',
    })
    for (const op of ['ingest', 'history', 'confirm', 'abort', 'acknowledge'] as const)
      expect(bobOps).not.toContain(op)
    expect(await bobBack.send('stale group')).toBe(false)
    const sentBefore = core.sent.length

    // Rejoin: a fresh local state from the new Welcome; the stored history stays.
    expect(await bobBack.rejoin(), String(bobBack.getSnapshot().failure)).toBe(true)
    expect(bobBack.getSnapshot()).toMatchObject({ phase: 'ready', epoch: 3, failure: null })
    expect(bobBack.getSnapshot().items.map((i) => i.message?.text)).toEqual(['before the removal'])
    expect(core.sent).toHaveLength(sentBefore)
    expect(await aliceAgain.send('welcome back')).toBe(true)
    expect((await bobBack.sync()).items.at(-1)?.message?.text).toBe('welcome back')
    expect(await bobBack.send('glad to be back')).toBe(true)
    expect((await aliceAgain.sync()).items.at(-1)?.message?.text).toBe('glad to be back')
    // A restart opens the rejoined state, not the old one.
    const bobRestarted = controllerFor(bob, engineFor(bob), core)
    expect(await bobRestarted.sync()).toMatchObject({ phase: 'ready', epoch: 3, failure: null })
    expect(await bobRestarted.send('still here')).toBe(true)
  })

  it('keeps an older incoming message in a full history before acknowledging it', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const aliceEngine = engineFor(alice)
    await aliceEngine.handle({ op: 'create', roomId: ROOM })
    const aliceRoom = controllerFor(alice, aliceEngine, core)
    await aliceRoom.sync()
    expect(await aliceRoom.addDevice(bob.deviceId)).toBe(true)
    const bobEngine = engineFor(bob, undefined, undefined, 3)
    const bobRoom = controllerFor(bob, bobEngine, core)
    expect((await bobRoom.sync()).phase).toBe('ready')
    // Alice's message is older than bob's three own messages, which fill his history first.
    expect(await aliceRoom.send('older but unread')).toBe(true)
    for (const text of ['one', 'two', 'three']) expect(await bobRoom.send(text)).toBe(true)
    await bobRoom.sync()
    bobEngine.close()
    const restarted = controllerFor(bob, engineFor(bob, undefined, undefined, 3), core)
    const texts = (await restarted.sync()).items.map((item) => item.message?.text)
    expect(texts).toContain('older but unread')
    expect(texts).toHaveLength(3)
  })

  it('binds the relay to the channel before reading it, and finishes an interrupted creation', async () => {
    const alice = await provision(1, 'alice')
    peers.set(alice.deviceId, alice)
    const core = new FakeCore()
    // Core created the relay for alice, but the local group was never created.
    core.roster.set(alice.deviceId, alice)
    const ops: RoomRequest['op'][] = []

    core.channelId = uuid(10)
    const wrong = controllerFor(alice, engineFor(alice), core, { ops })
    expect(await wrong.sync()).toMatchObject({ phase: 'error', failure: 'channel-mismatch' })
    expect(core.lists).toBe(0)
    expect(ops).toEqual([])

    core.channelId = CHANNEL
    core.verifyFails = true
    const offline = controllerFor(alice, engineFor(alice), core, { ops })
    expect(await offline.sync()).toMatchObject({ phase: 'error', failure: 'network' })
    expect(core.lists).toBe(0)

    core.verifyFails = false
    core.verifiedRoomId = uuid(11)
    const otherRoom = controllerFor(alice, engineFor(alice), core, { ops })
    expect(await otherRoom.sync()).toMatchObject({ phase: 'error', failure: 'channel-mismatch' })
    expect(core.lists).toBe(0)

    core.verifiedRoomId = ROOM
    const room = controllerFor(alice, engineFor(alice), core, { ops })
    expect(await room.sync()).toMatchObject({ phase: 'ready', epoch: 0 })
    expect(ops).toEqual(['restore', 'create', 'history'])
    expect(await room.send('first words')).toBe(true)
    // Sealed files are off by default: nothing is sealed or uploaded.
    expect(
      await room.send('with file', [
        { name: 'a.txt', mime: 'text/plain', bytes: new Uint8Array([1, 2, 3]) },
      ])
    ).toBe(false)
    expect(room.getSnapshot().failure).toBe('ineligible')
    expect(core.blobs.size).toBe(0)
    expect(ops).not.toContain('seal-attachment')
  })

  it('keeps attachment secrets in the worker and refuses unknown or foreign attachments', async () => {
    const alice = await provision(1, 'alice')
    peers.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const sealed = await engine.handle({
      op: 'seal-attachment',
      roomId: ROOM,
      plaintext: encoder.encode('secret file'),
    })
    expect(sealed.kind).toBe('sealed-attachment')
    if (sealed.kind !== 'sealed-attachment') return
    expect(Object.keys(sealed).sort()).toEqual([
      'attachmentId',
      'ciphertext',
      'ciphertextSha256',
      'kind',
    ])
    // Size must match the sealed descriptor; a forged size is refused before sealing.
    expect(
      await engine.handle({
        op: 'send',
        roomId: ROOM,
        text: 'x',
        attachments: [
          {
            attachmentId: sealed.attachmentId,
            attachmentRef: uuid(7),
            name: 'a',
            mime: 'text/plain',
            size: 99,
          },
        ],
      })
    ).toEqual({ kind: 'refused', code: 'invalid-input' })
    expect(
      await engine.handle({
        op: 'open-attachment',
        roomId: ROOM,
        attachmentId: uuid(8),
        ciphertext: sealed.ciphertext,
      })
    ).toEqual({ kind: 'refused', code: 'absent' })
    const tampered = new Uint8Array(sealed.ciphertext)
    tampered[0]! ^= 1
    expect(
      await engine.handle({
        op: 'open-attachment',
        roomId: ROOM,
        attachmentId: sealed.attachmentId,
        ciphertext: tampered,
      })
    ).toEqual({ kind: 'refused', code: 'crypto' })
    const reply = await engine.handle({
      op: 'send',
      roomId: ROOM,
      text: 'with file',
      attachments: [
        {
          attachmentId: sealed.attachmentId,
          attachmentRef: uuid(7),
          name: 'a.txt',
          mime: 'text/plain',
          size: 'secret file'.length,
        },
      ],
    })
    expect(reply.kind).toBe('sent')
    if (reply.kind !== 'sent') return
    // The signed relay body carries ciphertext only: no descriptor, key or file name.
    const body = decoder.decode(reply.sendRequestBody)
    expect(body).not.toContain('keyBase64')
    expect(body).not.toContain('a.txt')
    expect(JSON.stringify(reply.message)).not.toContain('keyBase64')
    // A different device (the fence) closes the engine for good.
    engine.close()
    expect(await engine.handle({ op: 'close', roomId: ROOM })).toEqual({
      kind: 'refused',
      code: 'restore-required',
    })
  })

  it('refuses rooms while the device has a pending HTTP operation or is not admitted', async () => {
    const alice = await provision(1, 'alice')
    const scope = {
      kind: 'device-vault' as const,
      ownerId: alice.ownerId,
      organisationId: ORG,
      membershipId: alice.membershipId,
      devicePublicKey: alice.publicKeyHex,
    }
    const vault = (await alice.store.read(scope))!
    const record = await decodeDeviceHttpRecord(vault.pendingSends[0]!.ciphertext)
    const body = encoder.encode('{}')
    const pending = kdh1({
      ...record,
      pending: {
        operation: 'publish-package',
        operationId: uuid(0x77),
        bodyBase64: base64(body),
        bodySha256: await sha(body),
        nativePackageId: '3'.repeat(64),
        packageWireSha256: '4'.repeat(64),
        phase: 'prepared',
        recoverySpent: 0,
        firstAttemptAtMs: null,
        retryBeforeMs: null,
      },
    })
    await alice.store.compareAndSwap([
      {
        scope,
        expectedGeneration: vault.generation,
        state: {
          checkpoint: vault.checkpoint,
          pendingSends: [{ id: record.recordId, ciphertext: pending }],
        },
      },
    ])
    const engine = engineFor(alice)
    expect(await engine.handle({ op: 'create', roomId: ROOM })).toEqual({
      kind: 'refused',
      code: 'ineligible',
    })
    expect(await alice.store.read({ ...scope, kind: 'room', roomId: ROOM })).toBeNull()
  })
})
