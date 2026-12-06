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
  type ConfidentialHaltObligation,
  type ConfidentialRoomTerminal,
  type ConfidentialRoomRelay,
  type VerifiedDevices,
} from './confidential-room-controller'
import {
  base64,
  base64Bytes,
  type ConfidentialEnvelopePage,
  type ConfidentialEpochCommitted,
  type ConfidentialKeyPackageClaim,
  type ConfidentialOperationOutcome,
} from './confidential-room-http'
import type { RoomEnvelope, RoomReply, RoomRequest } from './confidential-room-protocol'
import {
  ConfidentialRoomEngine,
  historyScopeRoomId,
  marksScopeRoomId,
  unwrapRoomCheckpoint,
} from './confidential-room.worker-core'
import { ConfidentialDeviceUnavailableError } from './confidential-channel-room'
import { decodeDeviceHttpRecord } from './device-http-record'
import {
  CONFIDENTIAL_STATE_DATABASE,
  initializeConfidentialState,
  type ConfidentialStateStore,
} from './local-state'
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
/** Core refusing before its idempotency store: an expired session, a missing permission. */
function unauthenticated(): ApiProblem {
  return new ApiProblem({
    type: 'https://kodera.io/problems/unauthenticated',
    status: 401,
    title: 'Unauthorized',
  })
}
function forbidden(): ApiProblem {
  return new ApiProblem({
    type: 'https://kodera.io/problems/forbidden',
    status: 403,
    title: 'Forbidden',
  })
}
function notFound(type: 'https://kodera.io/problems/not-found' | null): ApiProblem {
  return new ApiProblem({ type, status: 404, title: 'Not Found' })
}
/** Core's stored answer to a key, served again (`Idempotency-Replayed: true`). */
function replayOf(problem: ApiProblem): ApiProblem {
  return new ApiProblem({
    type: problem.type,
    status: problem.status,
    title: problem.title,
    replayed: true,
  })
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
async function provision(
  n: number,
  name: string,
  packages = 1,
  /** Another device of this member: same owner and membership, in the same origin. */
  member?: Peer
): Promise<Peer> {
  const ownerId = member?.ownerId ?? uuid(0xb0 + n),
    membershipId = member?.membershipId ?? uuid(0xc0 + n),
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
  /**
   * `network`: refused before Core accepts it (nothing recorded); `lost`: accepted and
   * recorded, then the response is lost; `409`: Core runs it and records its refusal.
   */
  failNextCommit: 'network' | 'lost' | 409 | null = null
  /** Refusals Core makes before its idempotency store, one per POST: never stored. */
  readonly earlyCommitFailures: ApiProblem[] = []
  /**
   * The writer is muted in the channel: Core refuses its commits and claims at admission (403)
   * and records the refusal of each signed request, so its outcome reads `refused`.
   */
  muted = false
  /** Claims are refused at admission (403), recorded for the claim's key. */
  mutedClaims = false
  /** Commit 2xx answers name other bytes or another epoch (a corrupted or misrouted answer). */
  forgeCommitted: 'sha' | 'epoch' | null = null
  /** Commit POSTs Core received (replays included). */
  commitCalls = 0
  /** Outcome reads the controller made. */
  outcomeReads = 0
  /** The next outcome reads fail before Core answers (a network error). */
  outcomeFailures = 0
  /**
   * Commit outcomes name other bytes or another epoch (accepted), or another operation or
   * request epoch (any answer): a corrupted or misrouted answer.
   */
  forgeOutcome: 'sha' | 'epoch' | 'operation' | 'request-epoch' | 'room-epoch' | null = null
  /** The next outcome read answers `superseded` (derived), whatever Core holds. */
  supersededOnce = false
  /** Discovery calls (verification refreshes included). */
  verifies = 0
  /** Feed page size (Core serves 100). */
  pageSize = 100
  /** Devices Core no longer admits (revoked): a commit naming one is refused with 404. */
  readonly revoked = new Set<string>()
  /** Errors the next claims throw before Core's idempotency store, in order (never stored). */
  readonly claimFailures: unknown[] = []
  /** The next claim is run and stored, then its answer is lost. */
  claimLostOnce = false
  /** Claims Core ran (replays excluded). */
  claimExecutions = 0
  /** Claim requests the controller made (replays and refusals included). */
  claimCalls = 0
  /** Runs when a claim request arrives, before Core answers it (another tab acting meanwhile). */
  onClaim: (() => void | Promise<void>) | null = null
  /**
   * Runs once the adapter holds the claim slot and signed the request, before its last check
   * and before anything is sent (a stop found by another tab during those waits).
   */
  beforeClaimSent: (() => void) | null = null
  /** Send attempts that reached the relay (failed ones included). */
  sendCalls = 0
  /** Errors the next send attempts throw before Core answers (nothing delivered). */
  readonly sendFailures: unknown[] = []
  /** Runs when a send attempt arrives, before Core answers it. */
  onSend: (() => void) | null = null
  /** Commit answers carry no roster: Core holds no accepted roster evidence for the commit. */
  omitsCommitRoster = false
  /** Core's recorded claim outcomes per claimant and retained key, until the key is settled. */
  readonly #claims = new Map<string, unknown>()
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
  /** Feed reads served fresh before `staleLists` begins. */
  freshLists = 0
  /** A stale page reports this head epoch (a lagging read), instead of the current one. */
  staleHead: number | null = null
  /** The next claim answers 404 (the target has not published a package yet). */
  claimMissingOnce = false
  /** The next claim answers 410: accepted at an epoch the room passed, its package gone. */
  /** How many claims Core answers 410 `package-unavailable` (accepted, package gone). */
  claimGone = 0
  /**
   * Epochs whose claim slot is spent: Core accepted a claim there and its package expired, so
   * every claim at that epoch, under any key, is answered 410 until the room moves on.
   */
  readonly spentEpochs = new Set<number>()
  readonly settled: string[] = []
  /** Discovery returns this master key instead of the device's own (a replaced bundle). */
  readonly masterKeys = new Map<string, string>()
  /** Core's stored answer per operation key, replayed while its replay window lasts. */
  readonly #commits = new Map<string, ConfidentialEpochCommitted | ApiProblem>()
  /** The signed request each operation key names (another under that key is a conflict). */
  readonly #keyBytes = new Map<string, string>()
  /** Core's recorded refusals of signed commit requests, by sender and exact bytes. */
  readonly #refusals = new Map<string, ApiProblem>()
  /** Every commit request the controller published, with its operation key, in order. */
  readonly published: { readonly body: Uint8Array; readonly key: string }[] = []
  /**
   * How many commits Core answers 429 `operation-cap`: the device already holds the most
   * refusals Core keeps, so a refusal is neither recorded nor given and nothing runs.
   */
  capped = 0
  /** Whether Core recorded a refusal of exactly these signed commit bytes from `deviceId`. */
  refusedBytes(deviceId: string, body: Uint8Array): boolean {
    return this.#refusals.has(`${deviceId}:${hex(body)}`)
  }
  #failNextList = false
  verified = new Map<string, 'signed' | 'missing'>()
  #sequence = 0
  #ids = 0x9000

  /**
   * Core's replay window for these keys ended: a commit it accepted is then answered from its
   * signed envelope, a refusal from its record.
   */
  pruneOutcomes(): void {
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
  #forged(response: ConfidentialEpochCommitted): ConfidentialEpochCommitted {
    if (this.omitsCommitRoster) {
      const { deviceIds: _roster, ...without } = response
      return without
    }
    if (this.forgeCommitted === 'sha') return { ...response, commitSha256: 'f'.repeat(64) }
    if (this.forgeCommitted === 'epoch') return { ...response, epoch: response.epoch + 1 }
    return response
  }
  relay(peer: Peer): ConfidentialRoomRelay {
    return {
      list: async (after: number): Promise<ConfidentialEnvelopePage> => {
        this.lists += 1
        if (this.#failNextList) {
          this.#failNextList = false
          throw new TypeError('network')
        }
        const fresh = this.freshLists > 0
        if (fresh) this.freshLists -= 1
        const stale = !fresh && this.staleLists > 0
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
          epoch: stale && this.staleHead !== null ? this.staleHead : this.epoch,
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
        this.sendCalls += 1
        this.onSend?.()
        const failure = this.sendFailures.shift()
        if (failure !== undefined) throw failure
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
        this.published.push({ body, key })
        // Authentication and authorisation run before the idempotency store.
        const early = this.earlyCommitFailures.shift()
        if (early) throw early
        const bytes = hex(body)
        const recorded = `${peer.deviceId}:${bytes}`
        const refusal = this.#refusals.get(recorded)
        const parsed = JSON.parse(decoder.decode(body)) as Record<string, unknown>
        expect(parsed.deviceId).toBe(peer.deviceId)
        // A recorded refusal of these signed bytes holds under any key.
        const record = (problem: ApiProblem): never => {
          if ((parsed.epoch as number) >= this.epoch) this.#refusals.set(recorded, problem)
          throw problem
        }
        // Past its bound of kept refusals Core gives no refusal: a retryable 429, nothing run,
        // nothing stored for the key.
        if (this.capped > 0 && !refusal) {
          this.capped -= 1
          throw new ApiProblem({
            type: 'https://kodera.io/problems/operation-cap',
            status: 429,
            title: 'Too Many Requests',
          })
        }
        // A mute refuses at admission; Core records it for the proven signed request.
        if (this.muted) {
          if (refusal) throw refusal
          record(forbidden())
        }
        // One key names one signed request.
        const bound = this.#keyBytes.get(key)
        if (bound !== undefined && bound !== bytes) throw conflict()
        this.#keyBytes.set(key, bytes)
        // Core replays the stored answer of an operation by its idempotency key.
        const stored = this.#commits.get(key)
        if (stored instanceof ApiProblem) throw replayOf(stored)
        if (stored) return this.#forged(stored)
        const ciphertext = base64Bytes(parsed.ciphertext, 16, 262_144)
        const digest = await sha(ciphertext)
        // A commit Core accepted is recognised by its signed envelope, under any key.
        const adopted = this.envelopes.find(
          (e) =>
            e.kind === 'commit' &&
            e.senderDeviceId === peer.deviceId &&
            e.epoch === (parsed.epoch as number) + 1 &&
            hex(e.ciphertext) === hex(ciphertext)
        )
        if (adopted) {
          const response = {
            epoch: adopted.epoch,
            commitEnvelopeId: adopted.id,
            commitSequence: adopted.sequence,
            headSequence: this.#sequence,
            // The roster the signed request names, which Core checked when accepting it.
            deviceIds: [...(parsed.deviceIds as string[])].sort(),
            commitSha256: digest,
          }
          this.#commits.set(key, response)
          return this.#forged(response)
        }
        if (refusal) throw refusal
        const failure = this.failNextCommit
        if (failure !== null && failure !== 'lost') {
          this.failNextCommit = null
          if (failure === 'network') throw new TypeError('network')
        }
        // Core runs the operation once: a refusal is stored for the key and recorded for the
        // signed bytes while they could still be accepted.
        const refuse = (problem: ApiProblem): never => {
          this.#commits.set(key, problem)
          return record(problem)
        }
        if (failure === 409) refuse(conflict())
        if (parsed.epoch !== this.epoch) refuse(conflict())
        const ids = parsed.deviceIds as string[]
        if (ids.some((id) => this.revoked.has(id)))
          refuse(notFound('https://kodera.io/problems/not-found'))
        const added = ids.filter((id) => !this.roster.has(id))
        this.epoch += 1
        this.#rosters.set(this.epoch, [...ids])
        const commitSequence = this.#append('commit', peer.deviceId, ciphertext, null)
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
          commitSha256: digest,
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
        return this.#forged(response)
      },
      outcome: async (key, body): Promise<ConfidentialOperationOutcome> => {
        this.outcomeReads += 1
        if (this.outcomeFailures > 0) {
          this.outcomeFailures -= 1
          throw new TypeError('network')
        }
        expect(typeof key).toBe('string')
        // Core verifies the presented request is this device's own signed commit.
        const parsed = JSON.parse(decoder.decode(body)) as Record<string, unknown>
        expect(parsed.deviceId).toBe(peer.deviceId)
        const epoch = parsed.epoch as number
        const about = {
          operation: this.forgeOutcome === 'operation' ? ('claim' as const) : ('commit' as const),
          requestEpoch: this.forgeOutcome === 'request-epoch' ? epoch + 1 : epoch,
          roomEpoch: this.forgeOutcome === 'room-epoch' ? epoch : this.epoch,
        }
        if (this.supersededOnce) {
          this.supersededOnce = false
          return { ...about, outcome: 'refused', reason: 'superseded', status: null }
        }
        const refusal = this.#refusals.get(`${peer.deviceId}:${hex(body)}`)
        if (refusal)
          return { ...about, outcome: 'refused', reason: 'refused', status: refusal.status }
        const ciphertext = base64Bytes(parsed.ciphertext, 16, 262_144)
        const envelope = this.envelopes.find(
          (e) =>
            e.kind === 'commit' &&
            e.senderDeviceId === peer.deviceId &&
            e.epoch === epoch + 1 &&
            hex(e.ciphertext) === hex(ciphertext)
        )
        if (envelope)
          return {
            ...about,
            outcome: 'accepted',
            operation: 'commit',
            epoch: this.forgeOutcome === 'epoch' ? envelope.epoch + 1 : envelope.epoch,
            commitSequence: envelope.sequence,
            commitSha256: this.forgeOutcome === 'sha' ? 'f'.repeat(64) : await sha(ciphertext),
          } as ConfidentialOperationOutcome
        // Superseded only through the commit Core holds for the next epoch; otherwise Core's
        // uniform 404, which the adapter reads as unknown.
        if (
          this.epoch > epoch &&
          this.envelopes.some((e) => e.kind === 'commit' && e.epoch === epoch + 1)
        )
          return { ...about, outcome: 'refused', reason: 'superseded', status: null }
        return { ...about, outcome: 'unknown' }
      },
      claimOutcome: async (target, epoch): Promise<ConfidentialOperationOutcome | null> => {
        this.outcomeReads += 1
        if (this.outcomeFailures > 0) {
          this.outcomeFailures -= 1
          throw new TypeError('network')
        }
        const about = {
          operation: this.forgeOutcome === 'operation' ? ('commit' as const) : ('claim' as const),
          requestEpoch: this.forgeOutcome === 'request-epoch' ? epoch + 1 : epoch,
          roomEpoch: this.forgeOutcome === 'room-epoch' ? epoch : this.epoch,
        }
        const stored = this.#claims.get(`${peer.deviceId}:${target}@${epoch}`)
        if (stored instanceof ApiProblem)
          return { ...about, outcome: 'refused', reason: 'refused', status: stored.status }
        if (stored)
          return {
            ...about,
            outcome: 'accepted',
            operation: 'claim',
            epoch,
            targetDeviceId: target,
          } as ConfidentialOperationOutcome
        if (this.epoch > epoch)
          return { ...about, outcome: 'refused', reason: 'superseded', status: null }
        return { ...about, outcome: 'unknown' }
      },
      claim: async (target, epoch, ready) => {
        // The adapter's last check runs before anything is sent: a refusal sends nothing.
        this.beforeClaimSent?.()
        await ready?.()
        this.claimCalls += 1
        expect(epoch).toBe(this.epoch)
        await this.onClaim?.()
        if (this.claimFailures.length > 0) throw this.claimFailures.shift()
        // The adapter retains one key per target and epoch until it is settled: Core replays.
        const slot = `${peer.deviceId}:${target}@${epoch}`
        if (this.revoked.has(target)) throw notFound('https://kodera.io/problems/not-found')
        if (this.claimGone > 0 || this.spentEpochs.has(epoch)) {
          if (!this.spentEpochs.has(epoch)) this.claimGone -= 1
          throw new ApiProblem({
            type: 'https://kodera.io/problems/package-unavailable',
            status: 410,
            title: 'Gone',
          })
        }
        // A mute refuses at admission, recorded for the claim's key.
        if (this.mutedClaims && !this.#claims.has(slot)) {
          const refused = forbidden()
          this.#claims.set(slot, refused)
          throw refused
        }
        if (this.#claims.has(slot)) {
          const stored = this.#claims.get(slot)
          if (stored instanceof ApiProblem) throw replayOf(stored)
          return stored as ConfidentialKeyPackageClaim
        }
        this.claimExecutions += 1
        if (this.claimMissingOnce) {
          // The target has not published a package yet: Core runs the claim and refuses it.
          this.claimMissingOnce = false
          const missing = notFound('https://kodera.io/problems/not-found')
          this.#claims.set(slot, missing)
          throw missing
        }
        const p = peers.get(target)!
        const keyPackage = p.keyPackages[this.#consumed.get(target) ?? 0] ?? p.keyPackage
        const claimed = { deviceId: target, publicKey: p.publicKey, keyPackage, epoch }
        this.#claims.set(slot, claimed)
        if (this.claimLostOnce) {
          this.claimLostOnce = false
          throw new TypeError('network')
        }
        return claimed
      },
      settleClaim: async (target, epoch) => {
        this.settled.push(`${target}@${epoch}`)
        this.#claims.delete(`${peer.deviceId}:${target}@${epoch}`)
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
        this.verifies += 1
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
/**
 * One stored room-scope record, read, put back (`value`) or deleted (`null`) directly in
 * IndexedDB: what anything with this browser's storage can do, below the store's checks.
 */
async function rawRecord(peer: Peer, scopeRoomId: string, value?: unknown): Promise<unknown> {
  const id = JSON.stringify([
    peer.ownerId,
    ORG,
    peer.membershipId,
    peer.publicKeyHex,
    'room',
    scopeRoomId,
  ])
  const db = await new Promise<IDBDatabase>((resolve, reject) => {
    const opening = indexedDB.open(CONFIDENTIAL_STATE_DATABASE)
    opening.onsuccess = () => resolve(opening.result)
    opening.onerror = () => reject(opening.error)
  })
  try {
    return await new Promise((resolve, reject) => {
      const tx = db.transaction('records', value === undefined ? 'readonly' : 'readwrite')
      const records = tx.objectStore('records')
      const request =
        value === undefined
          ? records.get(id)
          : value === null
            ? records.delete(id)
            : records.put(value)
      request.onsuccess = () => resolve(request.result)
      tx.onerror = () => reject(tx.error)
    })
  } finally {
    db.close()
  }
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
    obligation?: ConfidentialHaltObligation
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
    ...(extra.obligation === undefined ? {} : { obligation: extra.obligation }),
  })
}
/** A halt obligation kept outside any one controller, as this browser's storage keeps it. */
function browserObligation(): ConfidentialHaltObligation & { writes: number } {
  let owed: ReturnType<ConfidentialHaltObligation['read']> = null
  return {
    writes: 0,
    read: () => owed,
    write(stop) {
      this.writes += 1
      owed = stop
      return true
    },
    clear: () => void (owed = null),
  }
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

  it('keeps a change parked while Core no longer admits its target, publishes it once admitted or after a lost response, and aborts on 409', async () => {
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

    // The commit POST fails before Core records anything, and bob's device is revoked
    // meanwhile. The engine withholds the staged add on restore (Core's roster no longer
    // authorises bob), Core knows nothing about it, and Core no longer admits bob: nothing is
    // widened or published, and the change stays staged (retryable). Before main's engine,
    // the add was published again and aborted on Core's 404; it now never reaches Core.
    core.failNextCommit = 'network'
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(core.epoch).toBe(0)
    core.revoked.add(bob.deviceId)
    ops.length = 0
    const commits = core.commitCalls
    expect((await room.sync()).failure).toBe('network')
    expect(ops[0]).toBe('restore')
    expect(ops).not.toContain('abort')
    expect(ops).not.toContain('confirm')
    expect(core.commitCalls).toBe(commits)
    expect(core.envelopes.filter((e) => e.kind === 'commit')).toHaveLength(0)
    expect(await room.send('while parked')).toBe(false)
    // Once Core admits bob again, the same staged change is restored with bob, published under
    // its own operation ID and confirmed; the room is usable again.
    core.revoked.delete(bob.deviceId)
    expect((await room.sync()).phase).toBe('ready')
    expect(core.epoch).toBe(1)
    expect(await room.send('after retry')).toBe(true)

    // Core accepts the next change but its response is lost, and so is the outcome read. A
    // fresh worker restores, republishes under the same operation ID, and Core answers it
    // with the outcome it recorded: the change is confirmed.
    core.failNextCommit = 'lost'
    core.outcomeFailures = 1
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

    // Core runs the next change and records its refusal: the controller reads that outcome and
    // aborts the change by ID.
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

  it('stops for good when an older Welcome cannot be checked, and recovers with a new device', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    // Bob's second device (same person and membership), set up after the stop.
    const bobNew = await provision(5, 'bob, another browser', 1, bob)
    for (const p of [alice, bob, carol, bobNew]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    // A migrated room: Core has no accepted roster for these epochs.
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
    const bobOps: RoomRequest['op'][] = []
    const bobRoom = controllerFor(bob, engineFor(bob), core, { ops: bobOps })
    expect(await bobRoom.sync()).toMatchObject({ phase: 'error', failure: 'catch-up-required' })
    expect(bobRoom.halted).toBe(true)
    // No retry can bring the roster back: later polls and steps touch neither relay nor room.
    const lists = core.lists
    bobOps.length = 0
    expect(await bobRoom.sync()).toMatchObject({ phase: 'error', failure: 'catch-up-required' })
    expect(await bobRoom.send('never')).toBe(false)
    expect(await bobRoom.addDevice(carol.deviceId)).toBe(false)
    expect(bobRoom.getSnapshot().failure).toBe('catch-up-required')
    expect(core.lists).toBe(lists)
    expect(bobOps).toEqual([])
    // The stop is durable: a restart refuses at restore and never tries the Welcome again.
    const restartOps: RoomRequest['op'][] = []
    const bobRestarted = controllerFor(bob, engineFor(bob), core, { ops: restartOps })
    expect(await bobRestarted.sync()).toMatchObject({
      phase: 'error',
      failure: 'catch-up-required',
    })
    expect(restartOps).toContain('restore')
    expect(restartOps).not.toContain('join')
    // The documented recovery: bob sets up a new device, an owner adds it, and bob talks again.
    expect(await aliceRoom.addDevice(bobNew.deviceId)).toBe(true)
    const bobNewRoom = controllerFor(bobNew, engineFor(bobNew), core)
    expect(await bobNewRoom.sync()).toMatchObject({ phase: 'ready', failure: null })
    expect(await aliceRoom.send('hello from alice')).toBe(true)
    expect((await bobNewRoom.sync()).items.at(-1)?.message?.text).toBe('hello from alice')
    expect(await bobNewRoom.send('bob is back')).toBe(true)
    expect((await aliceRoom.sync()).items.at(-1)?.message?.text).toBe('bob is back')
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

  it('confirms from Core’s recorded outcome after a lost answer, and from the signed envelope once pruned', async () => {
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
    // Core accepts bob's add and records it, then the answer is lost: the outcome decides at
    // once, and the change is confirmed without a second POST.
    core.failNextCommit = 'lost'
    const reads = core.outcomeReads
    const posts = core.commitCalls
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    expect(core.outcomeReads).toBe(reads + 1)
    expect(core.commitCalls).toBe(posts + 1)
    expect(room.getSnapshot()).toMatchObject({ epoch: 1, failure: null })
    // Carol's add: accepted, its answer and its outcome read lost, then Core prunes the outcome.
    core.failNextCommit = 'lost'
    core.outcomeFailures = 1
    expect(await room.addDevice(carol.deviceId)).toBe(false)
    expect(core.epoch).toBe(2)
    core.pruneOutcomes()
    engine.close()
    // Published again under its ID, the commit is recognised by its signed envelope.
    const ops: RoomRequest['op'][] = []
    const restarted = controllerFor(alice, engineFor(alice), core, { ops })
    expect(await restarted.sync()).toMatchObject({ phase: 'ready', epoch: 2, failure: null })
    expect(ops).toContain('confirm')
    expect(ops).not.toContain('abort')
    expect(core.envelopes.filter((e) => e.kind === 'commit')).toHaveLength(2)
    expect(await restarted.send('kept')).toBe(true)
    const carolRoom = controllerFor(carol, engineFor(carol), core)
    expect((await carolRoom.sync()).items.at(-1)?.message?.text).toBe('kept')
  })

  it('never confirms an accepted outcome for other commit bytes or another epoch', async () => {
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
    for (const [forged, target] of [
      ['sha', bob],
      ['epoch', carol],
    ] as const) {
      // Core accepted the change, the answer is lost, and the outcome names something else.
      core.failNextCommit = 'lost'
      core.forgeOutcome = forged
      ops.length = 0
      expect(await room.addDevice(target.deviceId)).toBe(false)
      expect(ops).not.toContain('confirm')
      expect(ops).not.toContain('abort')
      // A sound answer, replayed for the same ID, confirms it.
      core.forgeOutcome = null
      expect(await room.sync()).toMatchObject({ phase: 'ready', failure: null })
      expect(ops).toContain('confirm')
      expect(ops).not.toContain('abort')
    }
    expect(core.epoch).toBe(2)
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
    // Core accepts carol's add but the response and the outcome read are lost: the label
    // drops before the POST.
    core.failNextCommit = 'lost'
    core.outcomeFailures = 1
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

  it('confirms a change Core accepted before its recipient left, and aborts a superseded one', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    const dave = await provision(4, 'dave')
    for (const p of [alice, bob, carol, dave]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    await room.sync()
    // Core accepts bob's add, the answer and the outcome read are lost, bob's device is
    // revoked and Core prunes the outcome: the republished change is recognised by its signed
    // envelope and confirmed, although bob is no longer in the roster.
    core.failNextCommit = 'lost'
    core.outcomeFailures = 1
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(core.epoch).toBe(1)
    core.roster.delete(bob.deviceId)
    core.revoked.add(bob.deviceId)
    core.pruneOutcomes()
    engine.close()
    const ops: RoomRequest['op'][] = []
    const restarted = controllerFor(alice, engineFor(alice), core, { ops })
    expect(await restarted.sync()).toMatchObject({ phase: 'ready', epoch: 1, failure: null })
    expect(ops).toContain('confirm')
    expect(ops).not.toContain('abort')
    core.revoked.delete(bob.deviceId)
    core.roster.set(bob.deviceId, bob)
    const bobRoom = controllerFor(bob, engineFor(bob), core)
    expect((await bobRoom.sync()).phase).toBe('ready')

    // Alice's add of carol never reaches Core, and the outcome read fails: staged.
    core.failNextCommit = 'network'
    core.outcomeFailures = 1
    expect(await restarted.addDevice(carol.deviceId)).toBe(false)
    expect(core.epoch).toBe(1)
    // Meanwhile bob commits first (he adds dave): epoch 2.
    expect(await bobRoom.addDevice(dave.deviceId)).toBe(true)
    expect(core.epoch).toBe(2)
    // Core recorded nothing for her ID and the room passed her epoch: superseded, so the change
    // is aborted and the room moves on. Main's engine withholds the change under Core's roster
    // (carol is not in it), so it is decided from Core's answer without being published again.
    ops.length = 0
    const commits = core.commitCalls
    expect(await restarted.sync()).toMatchObject({ phase: 'error', failure: 'conflict' })
    expect(ops).toContain('abort')
    expect(ops).not.toContain('confirm')
    expect(core.commitCalls).toBe(commits)
    expect(await restarted.sync()).toMatchObject({ phase: 'ready', epoch: 2, failure: null })
    // Carol is added from the new epoch.
    expect(await restarted.addDevice(carol.deviceId)).toBe(true)
    expect(core.epoch).toBe(3)
    expect(await restarted.send('after the superseded change')).toBe(true)
    expect((await bobRoom.sync()).items.at(-1)?.message?.text).toBe('after the superseded change')
  })

  describe('a staged add the engine withholds on restore', () => {
    /** A port that records every restore roster, by device ID. */
    const recorded = (engine: ConfidentialRoomEngine) => {
      const restores: string[][] = []
      const ops: RoomRequest['op'][] = []
      const inner = portFor(engine, ops)
      const port = async (request: RoomRequest): Promise<RoomReply> => {
        if (request.op === 'restore') restores.push(request.roster.map((e) => e.deviceId))
        return inner(request)
      }
      return { ops, restores, port }
    }

    it('discards a parked add whose target was revoked once Core decides it, and the room is usable', async () => {
      const alice = await provision(1, 'alice')
      const bob = await provision(2, 'bob')
      const carol = await provision(3, 'carol')
      const dave = await provision(4, 'dave')
      for (const p of [alice, bob, carol, dave]) peers.set(p.deviceId, p)
      const core = new FakeCore()
      core.roster.set(alice.deviceId, alice)
      const engine = engineFor(alice)
      await engine.handle({ op: 'create', roomId: ROOM })
      const { ops, restores, port } = recorded(engine)
      const room = controllerFor(alice, engine, core, { port })
      await room.sync()
      expect(await room.addDevice(carol.deviceId)).toBe(true)
      const carolRoom = controllerFor(carol, engineFor(carol), core)
      expect((await carolRoom.sync()).phase).toBe('ready')
      // Alice's add of bob never reaches Core; bob is revoked; carol moves the room on.
      core.failNextCommit = 'network'
      expect(await room.addDevice(bob.deviceId)).toBe(false)
      core.revoked.add(bob.deviceId)
      expect(await carolRoom.addDevice(dave.deviceId)).toBe(true)
      expect(core.epoch).toBe(2)
      // Withheld under Core's roster, decided superseded by Core's answer: aborted, unpublished.
      ops.length = 0
      restores.length = 0
      const commits = core.commitCalls
      expect(await room.sync()).toMatchObject({ phase: 'error', failure: 'conflict' })
      expect(ops).toContain('abort')
      expect(ops).not.toContain('confirm')
      expect(core.commitCalls).toBe(commits)
      expect(restores.flat()).not.toContain(bob.deviceId)
      // The room is usable again at Core's head.
      expect(await room.sync()).toMatchObject({ phase: 'ready', epoch: 2, failure: null })
      expect(await room.send('after the discarded add')).toBe(true)
      expect((await carolRoom.sync()).items.at(-1)?.message?.text).toBe('after the discarded add')
    })

    it('keeps a parked add whose target was revoked stopped while Core cannot decide it, and widens nothing', async () => {
      const alice = await provision(1, 'alice')
      const bob = await provision(2, 'bob')
      for (const p of [alice, bob]) peers.set(p.deviceId, p)
      const core = new FakeCore()
      core.roster.set(alice.deviceId, alice)
      const engine = engineFor(alice)
      await engine.handle({ op: 'create', roomId: ROOM })
      const { ops, restores, port } = recorded(engine)
      const room = controllerFor(alice, engine, core, { port })
      await room.sync()
      core.failNextCommit = 'network'
      expect(await room.addDevice(bob.deviceId)).toBe(false)
      core.revoked.add(bob.deviceId)
      const commits = core.commitCalls
      const published = core.published.length
      for (let attempt = 0; attempt < 2; attempt++) {
        ops.length = 0
        restores.length = 0
        expect((await room.sync()).failure).toBe('network')
        expect(ops).not.toContain('abort')
        expect(ops).not.toContain('confirm')
        // Every restore names only Core's roster: bob is never authorised again.
        expect(restores.length).toBeGreaterThan(0)
        expect(restores.flat()).not.toContain(bob.deviceId)
        expect(await room.send('while parked')).toBe(false)
      }
      expect(core.commitCalls).toBe(commits)
      expect(core.published).toHaveLength(published)
      expect(core.sent).toHaveLength(0)
      expect(core.epoch).toBe(0)
    })

    it('never takes a package to decide a withheld change this device holds no claim for', async () => {
      const alice = await provision(1, 'alice')
      const carol = await provision(3, 'carol')
      for (const p of [alice, carol]) peers.set(p.deviceId, p)
      const core = new FakeCore()
      core.roster.set(alice.deviceId, alice)
      const engine = engineFor(alice)
      await engine.handle({ op: 'create', roomId: ROOM })
      const { restores, port } = recorded(engine)
      const room = controllerFor(alice, engine, core, { port })
      await room.sync()
      // A change staged in the worker with no claim of carol by this device at this epoch.
      const staged = await engine.handle({
        op: 'add',
        roomId: ROOM,
        peers: [
          { deviceId: carol.deviceId, publicKey: carol.publicKey, keyPackage: carol.keyPackage },
        ],
        roster: [alice, carol].map((p) => ({ deviceId: p.deviceId, publicKey: p.publicKey })),
      })
      expect(staged.kind).toBe('state')
      engine.close()
      const again = recorded(engineFor(alice))
      const reopened = controllerFor(alice, engineFor(alice), core, { port: again.port })
      const claims = core.claimCalls
      expect((await reopened.sync()).failure).toBe('network')
      expect(core.claimCalls).toBe(claims)
      expect(core.claimExecutions).toBe(0)
      expect(again.restores.flat()).not.toContain(carol.deviceId)
      expect(restores.flat()).not.toContain(carol.deviceId)
      expect(core.published).toHaveLength(0)
    })

    it('restores an accepted add under the roster Core recorded for the epoch it produced', async () => {
      const alice = await provision(1, 'alice')
      const bob = await provision(2, 'bob')
      for (const p of [alice, bob]) peers.set(p.deviceId, p)
      const core = new FakeCore()
      core.roster.set(alice.deviceId, alice)
      const engine = engineFor(alice)
      await engine.handle({ op: 'create', roomId: ROOM })
      const room = controllerFor(alice, engine, core)
      await room.sync()
      // Core accepts the add; the answer and the first outcome read are lost; bob then leaves
      // Core's head roster, so the engine withholds the change under it.
      core.failNextCommit = 'lost'
      core.outcomeFailures = 1
      expect(await room.addDevice(bob.deviceId)).toBe(false)
      expect(core.epoch).toBe(1)
      core.roster.delete(bob.deviceId)
      engine.close()
      const { ops, restores, port } = recorded(engineFor(alice))
      const restarted = controllerFor(alice, engineFor(alice), core, { port })
      const commits = core.commitCalls
      expect(await restarted.sync()).toMatchObject({ phase: 'ready', epoch: 1, failure: null })
      // First under Core's head roster (withheld), then under the roster Core recorded with the
      // commit of epoch 1, which names bob: confirmed at Core's sequence, never published again.
      const feed = await core.relay(alice).list(0)
      const recordedRoster = feed.envelopes.find((e) => e.kind === 'commit' && e.epoch === 1)
      expect(recordedRoster?.roster?.map((e) => e.deviceId).sort()).toEqual(
        [alice.deviceId, bob.deviceId].sort()
      )
      expect(restores[0]).toEqual([alice.deviceId])
      expect([...restores[1]!].sort()).toEqual([alice.deviceId, bob.deviceId].sort())
      expect(ops).toContain('confirm')
      expect(ops).not.toContain('abort')
      expect(core.commitCalls).toBe(commits)
    })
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
    // In-flight, or an edge answering 409 to the POST and again when it is asked once more.
    for (const [failures, target] of [
      [[inFlight()], bob],
      [[edgeConflict()], carol],
    ] as const) {
      const epoch = core.epoch
      core.earlyCommitFailures.push(...failures)
      ops.length = 0
      const reads = core.outcomeReads
      expect(await room.addDevice(target.deviceId)).toBe(false)
      // Core recorded nothing and the room is still at the epoch: unknown, so it stays staged.
      expect(core.outcomeReads).toBe(reads + 1)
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

  it('finishes a change staged in the worker before reading again when an ingest answers conflict', async () => {
    // The shipped wasm ingests a peer message at the epoch of a staged change without a
    // conflict, so the port answers `conflict` here: the branch stays for a native refusal.
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    const carol = await provision(3, 'carol')
    for (const p of [alice, bob, carol]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const ops: RoomRequest['op'][] = []
    const inner = portFor(engine, ops)
    let conflicts = 0
    const port = async (request: RoomRequest): Promise<RoomReply> => {
      if (request.op === 'ingest' && conflicts > 0) {
        conflicts -= 1
        ops.push('ingest')
        return { kind: 'refused', code: 'conflict' }
      }
      return inner(request)
    }
    const aliceRoom = controllerFor(alice, engine, core, { port })
    await aliceRoom.sync()
    expect(await aliceRoom.addDevice(bob.deviceId)).toBe(true)
    const bobRoom = controllerFor(bob, engineFor(bob), core)
    expect((await bobRoom.sync()).phase).toBe('ready')
    // No change staged: the ingest is tried once more and the message is read.
    expect(await bobRoom.send('first')).toBe(true)
    conflicts = 1
    ops.length = 0
    expect(await aliceRoom.sync()).toMatchObject({ phase: 'ready', epoch: 1, failure: null })
    expect(ops.slice(0, 3)).toEqual(['ingest', 'restore', 'ingest'])
    expect(aliceRoom.getSnapshot().items.map((item) => item.message?.text)).toContain('first')
    // A change staged in alice's worker outside this controller (another tab of this browser),
    // from alice's claim of carol at this epoch, as every add is.
    const claimed = await core.relay(alice).claim(carol.deviceId, 1)
    const roster = [alice, bob, carol].map((p) => ({
      deviceId: p.deviceId,
      publicKey: p.publicKey,
    }))
    const staged = await engine.handle({
      op: 'add',
      roomId: ROOM,
      peers: [
        { deviceId: carol.deviceId, publicKey: carol.publicKey, keyPackage: claimed.keyPackage },
      ],
      roster,
    })
    expect(staged.kind).toBe('state')
    expect(await bobRoom.send('parked')).toBe(true)
    conflicts = 1
    ops.length = 0
    const published = core.published.length
    // The staged change is published and confirmed first; the room then reopens over a fresh
    // page with Core's current roster and reads the parked message. Main's engine withholds the
    // change under that roster (carol is not in it yet): Core knows nothing about it, still holds
    // alice's claim of carol at this epoch and admits carol, so it is restored again with carol
    // (the second `restore`) and published.
    expect(await aliceRoom.sync()).toMatchObject({ phase: 'ready', epoch: 2, failure: null })
    expect(ops.slice(0, 7)).toEqual([
      'ingest',
      'restore',
      'restore',
      'confirm',
      'restore',
      'marks',
      'history',
    ])
    expect(core.published).toHaveLength(published + 1)
    expect(core.epoch).toBe(2)
    expect(aliceRoom.getSnapshot().items.map((item) => item.message?.text)).toEqual([
      'first',
      'parked',
    ])
    expect(await bobRoom.sync()).toMatchObject({ phase: 'ready', epoch: 2 })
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

  it('refuses replayed or missing sealed marks instead of lowering the watermark', async () => {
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
    const marksId = await marksScopeRoomId(ROOM)
    // Authentic marks from before bob's add (watermark 0), kept aside.
    const earlier = await rawRecord(alice, marksId)
    expect(earlier).toBeTruthy()
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    engine.close()

    // The earlier record is put back beside the newer checkpoint, and the relay serves stale
    // terminal pages: a lowered watermark would let the room open and authorise an add.
    await rawRecord(alice, marksId, earlier)
    core.staleLists = 8
    const before = core.envelopes.length
    const replayed = controllerFor(alice, engineFor(alice), core)
    expect(await replayed.sync()).toMatchObject({ phase: 'error', failure: 'storage' })
    expect(await replayed.addDevice(carol.deviceId)).toBe(false)
    expect(replayed.getSnapshot().failure).toBe('storage')
    // Missing marks beside a stored room fail closed the same way.
    await rawRecord(alice, marksId, null)
    const missing = controllerFor(alice, engineFor(alice), core)
    expect(await missing.sync()).toMatchObject({ phase: 'error', failure: 'storage' })
    expect(await missing.addDevice(carol.deviceId)).toBe(false)
    expect(core.envelopes).toHaveLength(before)
    expect(core.epoch).toBe(1)
  })

  it('refuses a checkpoint write over replayed marks instead of rebinding them', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    await room.sync()
    const marksId = await marksScopeRoomId(ROOM)
    const earlier = await rawRecord(alice, marksId)
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    // While the room is open, the earlier marks are put back: the next checkpoint write (a
    // send) refuses instead of binding them to the new checkpoint.
    await rawRecord(alice, marksId, earlier)
    const sent = core.sent.length
    expect(await room.send('over replayed marks')).toBe(false)
    expect(core.sent).toHaveLength(sent)
    engine.close()
    const restarted = controllerFor(alice, engineFor(alice), core)
    expect(await restarted.sync()).toMatchObject({ phase: 'error', failure: 'storage' })
  })

  it('keeps a change staged while Core answers unknown, and publishes it again under its ID', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const ops: RoomRequest['op'][] = []
    const room = controllerFor(alice, engine, core, { ops })
    await room.sync()
    // The POST never reaches Core: nothing is recorded and the room is still at epoch 0, so the
    // outcome is unknown. The change stays staged and the failure offers a retry.
    for (const outcomeFails of [0, 1]) {
      core.failNextCommit = 'network'
      core.outcomeFailures = outcomeFails
      expect(await room.addDevice(bob.deviceId)).toBe(false)
      expect(room.getSnapshot().failure).toBe('network')
      expect(room.halted).toBe(false)
      expect(ops).not.toContain('abort')
      expect(core.epoch).toBe(0)
    }
    // Retry: the same operation ID is published again and Core decides it.
    const posts = core.commitCalls
    expect(await room.sync()).toMatchObject({ phase: 'ready', epoch: 1, failure: null })
    expect(core.commitCalls).toBe(posts + 1)
    expect(ops).toContain('confirm')
    expect(core.envelopes.filter((e) => e.kind === 'commit')).toHaveLength(1)
    expect(await room.send('decided')).toBe(true)
    const bobRoom = controllerFor(bob, engineFor(bob), core)
    expect((await bobRoom.sync()).items.at(-1)?.message?.text).toBe('decided')
  })

  it('keeps a claim key on uncertain answers, Core refusing before its idempotency store included', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    await room.sync()
    // Core runs bob's claim, then its answer is lost: the key must survive what follows.
    core.claimLostOnce = true
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(core.claimExecutions).toBe(1)
    // An expired session (401) or a missing permission (403) is refused before Core records
    // anything; in-flight, an edge 409 and a network error decide nothing either. Core's
    // outcome for the kept key is its accepted claim, so the key is never settled.
    core.claimFailures.push(
      unauthenticated(),
      unauthenticated(),
      forbidden(),
      forbidden(),
      inFlight(),
      edgeConflict(),
      edgeConflict(),
      new TypeError('network')
    )
    for (let i = 0; i < 8; i++) expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(core.claimFailures).toHaveLength(0)
    expect(core.settled).toEqual([])
    // The adapter refuses to claim without a durable key: `storage`, and nothing is settled.
    core.claimFailures.push(new ConfidentialDeviceUnavailableError('storage'))
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('storage')
    expect(core.settled).toEqual([])
    // The kept key replays the claim Core ran: bob is added, and the key is settled once.
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    expect(core.claimExecutions).toBe(1)
    expect(core.settled).toEqual([`${bob.deviceId}@0`])
  })

  it('aborts a change only on Core’s recorded refusal, never on a refusal made before recording', async () => {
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
    // Core refuses before recording anything (401, 403, an unregistered 404): unknown.
    for (const early of [unauthenticated(), forbidden(), notFound(null)]) {
      core.earlyCommitFailures.push(early)
      expect(await room.addDevice(bob.deviceId)).toBe(false)
      expect(core.earlyCommitFailures).toHaveLength(0)
      expect(core.epoch).toBe(0)
    }
    expect(ops).not.toContain('abort')
    // Once Core runs it, the same staged change is accepted and confirmed.
    expect(await room.sync()).toMatchObject({ phase: 'ready', epoch: 1, failure: null })
    expect(core.envelopes.filter((e) => e.kind === 'commit')).toHaveLength(1)

    // Core records a refusal of carol's add, but the outcome read fails: nothing is aborted.
    core.failNextCommit = 409
    core.outcomeFailures = 1
    ops.length = 0
    expect(await room.addDevice(carol.deviceId)).toBe(false)
    expect(ops).not.toContain('abort')
    // The next publication meets the recorded refusal, and the outcome confirms it: aborted.
    expect(await room.sync()).toMatchObject({ phase: 'error', failure: 'conflict' })
    expect(ops).toContain('abort')
    expect(ops).not.toContain('confirm')
    expect(core.epoch).toBe(1)
    expect(await room.sync()).toMatchObject({ phase: 'ready', epoch: 1, failure: null })
    expect(await room.addDevice(carol.deviceId)).toBe(true)
  })

  it('never takes a lagging head for the head when deciding an add', async () => {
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
    const bobOps: RoomRequest['op'][] = []
    const bobRoom = controllerFor(bob, engineFor(bob), core, { ops: bobOps, pageBudget: 1 })
    expect((await bobRoom.sync()).phase).toBe('ready')
    expect(await aliceRoom.send('one')).toBe(true)
    expect(await aliceRoom.send('two')).toBe(true)
    expect(await aliceRoom.addDevice(carol.deviceId)).toBe(true)
    // Bob reads one envelope (head 2), then a lagging read reports head 1 with nothing more:
    // his group is at epoch 1, but the head he saw is 2, so the add is refused unclaimed.
    core.pageSize = 1
    expect((await bobRoom.sync()).items.at(-1)?.message?.text).toBe('one')
    core.staleLists = 3
    core.staleHead = 1
    const claims = core.claimCalls
    bobOps.length = 0
    expect(await bobRoom.addDevice(dave.deviceId)).toBe(false)
    expect(bobRoom.getSnapshot().failure).toBe('not-ready')
    expect(core.claimCalls).toBe(claims)
    expect(bobOps).not.toContain('add')
  })

  it('stops for good on a re-admission, across stale polls and restarts, and recovers with a new device', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob', 2)
    const carol = await provision(3, 'carol')
    // Bob's second device (same person and membership), set up after the stop.
    const bobNew = await provision(5, 'bob, another browser', 1, bob)
    for (const p of [alice, bob, carol, bobNew]) peers.set(p.deviceId, p)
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
    // A second tab of bob's browser, open on the same stored room.
    const bobTab = controllerFor(bob, engineFor(bob), core)
    expect((await bobTab.sync()).phase).toBe('ready')
    // Bob stages an add Core never receives: his old group holds a change to publish.
    core.failNextCommit = 'network'
    expect(await bobRoom.addDevice(carol.deviceId)).toBe(false)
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
    const commits = core.commitCalls
    const bobOps: RoomRequest['op'][] = []
    const bobBack = controllerFor(bob, engineFor(bob), core, { ops: bobOps })
    expect(await bobBack.sync()).toMatchObject({
      phase: 'error',
      failure: 're-admission-required',
    })
    expect(bobBack.halted).toBe(true)
    for (const op of ['ingest', 'history', 'confirm', 'abort', 'acknowledge'] as const)
      expect(bobOps).not.toContain(op)
    // No pin and no verification refresh from a copy that stopped for good.
    expect(bobBack.trustDevice(alice.deviceId)).toBe(false)
    const verifies = core.verifies
    await bobBack.refreshVerification()
    expect(core.verifies).toBe(verifies)
    expect(bobOps).toContain('halt')
    // The other tab still holds the old group open over stale pages: its next step meets the
    // stop the worker sealed, and it stops for good too, sending nothing.
    core.staleLists = 3
    const sent = core.sent.length
    expect(await bobTab.send('from the other tab')).toBe(false)
    expect(bobTab.halted).toBe(true)
    expect(bobTab.getSnapshot()).toMatchObject({
      phase: 'error',
      failure: 're-admission-required',
    })
    expect(core.sent).toHaveLength(sent)
    core.staleLists = 0
    // A later poll reads a stale page without that Welcome: nothing of the old group is used,
    // and nothing is read from the relay or the worker.
    core.staleLists = 3
    const lists = core.lists
    bobOps.length = 0
    expect(await bobBack.sync()).toMatchObject({
      phase: 'error',
      failure: 're-admission-required',
    })
    expect(await bobBack.send('stale group')).toBe(false)
    expect(await bobBack.addDevice(carol.deviceId)).toBe(false)
    expect(bobBack.getSnapshot().failure).toBe('re-admission-required')
    expect(bobOps).toEqual([])
    expect(core.lists).toBe(lists)
    // A restart that reads only stale pages stops too: the stop is sealed in the room's marks.
    core.staleLists = 3
    bobOps.length = 0
    const bobRestarted = controllerFor(bob, engineFor(bob), core, { ops: bobOps })
    expect(await bobRestarted.sync()).toMatchObject({
      phase: 'error',
      failure: 're-admission-required',
    })
    for (const op of ['ingest', 'history', 'confirm', 'abort', 'acknowledge', 'add'] as const)
      expect(bobOps).not.toContain(op)
    // The old group's staged change was never published again.
    expect(core.commitCalls).toBe(commits)

    // The documented recovery: bob sets up a new device, an owner adds it, and bob talks again.
    core.staleLists = 0
    expect(await aliceAgain.addDevice(bobNew.deviceId)).toBe(true)
    const bobNewRoom = controllerFor(bobNew, engineFor(bobNew), core)
    expect(await bobNewRoom.sync()).toMatchObject({ phase: 'ready', failure: null })
    expect(await aliceAgain.send('welcome back')).toBe(true)
    expect((await bobNewRoom.sync()).items.at(-1)?.message?.text).toBe('welcome back')
    expect(await bobNewRoom.send('glad to be back')).toBe(true)
    expect((await aliceAgain.sync()).items.at(-1)?.message?.text).toBe('glad to be back')
  })

  it('aborts a muted change only on Core’s recorded refusal of its bytes, and Retry recovers once allowed', async () => {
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
    // Alice is muted: Core refuses her commit at admission (403) and records that refusal of
    // these signed bytes. Her outcome read says so: the change is aborted, shown as forbidden
    // (never as a network failure that stays unknown), and the claim key is retired.
    core.muted = true
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('forbidden')
    expect(room.halted).toBe(false)
    expect(ops).toContain('abort')
    expect(ops).not.toContain('confirm')
    expect(core.settled).toEqual([`${bob.deviceId}@0`])
    expect(core.envelopes.filter((e) => e.kind === 'commit')).toHaveLength(0)
    // Still muted: Retry reads the room, and a new change is refused and aborted the same way.
    expect((await room.sync()).phase).toBe('ready')
    ops.length = 0
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('forbidden')
    expect(ops).toContain('abort')
    // The outcome read fails while muted: nothing decides the change, so it stays staged.
    core.outcomeFailures = 1
    ops.length = 0
    expect(await room.addDevice(carol.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('forbidden')
    expect(ops).not.toContain('abort')
    // Unmuted: Retry publishes the staged bytes again; Core's refusal of those bytes stands
    // under any key, so they are aborted on its record; the next Retry adds carol for real.
    core.muted = false
    ops.length = 0
    expect(await room.sync()).toMatchObject({ phase: 'error', failure: 'forbidden' })
    expect(ops).toContain('abort')
    expect(core.epoch).toBe(0)
    expect((await room.sync()).phase).toBe('ready')
    expect(await room.addDevice(carol.deviceId)).toBe(true)
    expect(core.epoch).toBe(1)
    // A muted claim is refused and recorded for its key: the key is retired, nothing staged.
    core.mutedClaims = true
    const settled = core.settled.length
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('forbidden')
    expect(core.settled.slice(settled)).toEqual([`${bob.deviceId}@1`])
    core.mutedClaims = false
    expect(await room.addDevice(bob.deviceId)).toBe(true)
  })

  it('walks a mute end to end: recorded refusal, forbidden and aborted, then fresh bytes succeed and the old ones stay refused', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const ops: RoomRequest['op'][] = []
    const room = controllerFor(alice, engine, core, { ops })
    await room.sync()
    // 1. Alice is muted.
    core.muted = true
    // 2. Her commit is refused at admission, and Core records the refusal of those bytes.
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(core.published).toHaveLength(1)
    const old = core.published[0]!
    expect(core.refusedBytes(alice.deviceId, old.body)).toBe(true)
    expect(core.envelopes.filter((e) => e.kind === 'commit')).toHaveLength(0)
    // 3. The client shows forbidden (with Retry, not halted) and aborted the staged change.
    expect(room.getSnapshot().failure).toBe('forbidden')
    expect(room.halted).toBe(false)
    expect(ops).toContain('abort')
    expect(ops).not.toContain('confirm')
    // 4. The mute is lifted.
    core.muted = false
    // 5. Retry stages fresh bytes, under a fresh key, and Core accepts them.
    ops.length = 0
    expect((await room.sync()).phase).toBe('ready')
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    const fresh = core.published.at(-1)!
    expect(hex(fresh.body)).not.toBe(hex(old.body))
    expect(fresh.key).not.toBe(old.key)
    expect(core.epoch).toBe(1)
    expect(ops).toContain('confirm')
    // 6. The old bytes replayed, under their key or any other, are refused again.
    const relay = core.relay(alice)
    await expect(relay.commit(old.body, old.key)).rejects.toMatchObject({ status: 403 })
    await expect(relay.commit(old.body, crypto.randomUUID())).rejects.toMatchObject({
      status: 403,
    })
    expect(core.epoch).toBe(1)
    expect(core.envelopes.filter((e) => e.kind === 'commit')).toHaveLength(1)
  })

  it('keeps a change staged on a refusal Core could not record (429), and the same bytes succeed later', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const ops: RoomRequest['op'][] = []
    const room = controllerFor(alice, engine, core, { ops })
    await room.sync()
    // Past its bound Core answers 429 operation-cap: nothing ran and nothing is recorded, so
    // the outcome read knows nothing and the change stays staged, retryable.
    core.capped = 1
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    // Shown as Core's cap, never as a network failure.
    expect(room.getSnapshot().failure).toBe('operation-cap')
    expect(room.halted).toBe(false)
    expect(ops).not.toContain('abort')
    expect(core.refusedBytes(alice.deviceId, core.published[0]!.body)).toBe(false)
    expect(core.epoch).toBe(0)
    // Retry publishes the same bytes under the same key, and Core accepts them.
    ops.length = 0
    expect((await room.sync()).phase).toBe('ready')
    expect(ops).not.toContain('abort')
    expect(core.published).toHaveLength(2)
    expect(hex(core.published[1]!.body)).toBe(hex(core.published[0]!.body))
    expect(core.published[1]!.key).toBe(core.published[0]!.key)
    expect(core.epoch).toBe(1)
    expect(await room.send('after the cap')).toBe(true)
  })

  it('confirms or aborts only on an answer about the staged bytes, operation and epoch', async () => {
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
    // A 2xx naming other bytes or another epoch confirms nothing by itself: Core's record of
    // the signed request decides, and it holds the staged bytes.
    for (const forged of ['sha', 'epoch'] as const) {
      core.forgeCommitted = forged
      const target = forged === 'sha' ? bob : carol
      const reads = core.outcomeReads
      ops.length = 0
      expect(await room.addDevice(target.deviceId)).toBe(true)
      expect(core.outcomeReads).toBe(reads + 1)
      expect(ops).toContain('confirm')
    }
    core.forgeCommitted = null
    expect(core.epoch).toBe(2)
    // Both the 2xx and the record name other bytes: nothing is confirmed or aborted.
    const dave = await provision(4, 'dave')
    peers.set(dave.deviceId, dave)
    core.forgeCommitted = 'sha'
    core.forgeOutcome = 'sha'
    ops.length = 0
    expect(await room.addDevice(dave.deviceId)).toBe(false)
    expect(ops).not.toContain('confirm')
    expect(ops).not.toContain('abort')
    core.forgeCommitted = null
    core.forgeOutcome = null
    expect(await room.sync()).toMatchObject({ phase: 'ready', epoch: 3 })
    // A recorded refusal answered about another operation or another request epoch aborts
    // nothing; the same refusal about this commit at its epoch aborts it.
    const erin = await provision(6, 'erin')
    peers.set(erin.deviceId, erin)
    core.failNextCommit = 409
    core.forgeOutcome = 'operation'
    ops.length = 0
    expect(await room.addDevice(erin.deviceId)).toBe(false)
    expect(ops).not.toContain('abort')
    core.forgeOutcome = 'request-epoch'
    expect(await room.sync()).toMatchObject({ phase: 'error' })
    expect(ops).not.toContain('abort')
    core.forgeOutcome = null
    expect(await room.sync()).toMatchObject({ phase: 'error', failure: 'conflict' })
    expect(ops).toContain('abort')
    expect(core.epoch).toBe(3)
  })

  it('starts no claim at the next epoch while the self-update is refused or undecided', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const ops: RoomRequest['op'][] = []
    const room = controllerFor(alice, engine, core, { ops })
    await room.sync()
    core.spentEpochs.add(0)
    // Refused: Core records its refusal of the self-update (a mute). It is aborted on that
    // record, like any staged change, and no claim follows at epoch 1.
    core.muted = true
    let calls = core.claimCalls
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('forbidden')
    expect(core.claimCalls - calls).toBe(1)
    expect(ops.filter((op) => op === 'rotate')).toHaveLength(1)
    expect(ops).toContain('abort')
    expect(core.epoch).toBe(0)
    expect(core.settled).toEqual([`${bob.deviceId}@0`])
    // Undecided: the POST never reaches Core and its record answers `unknown`. The self-update
    // stays staged, shown as any staged change, and no claim follows.
    core.muted = false
    core.failNextCommit = 'network'
    ops.length = 0
    calls = core.claimCalls
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('network')
    expect(core.claimCalls - calls).toBe(1)
    expect(ops).toContain('rotate')
    expect(ops).not.toContain('abort')
    expect(core.epoch).toBe(0)
    // The next sync publishes the same self-update and Core accepts it; it claims nothing.
    calls = core.claimCalls
    expect(await room.sync()).toMatchObject({ phase: 'ready', epoch: 1, failure: null })
    expect(core.claimCalls).toBe(calls)
    expect(core.published.at(-1)!.key).toBe(core.published.at(-2)!.key)
    // Only the next add claims, at epoch 1.
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    expect(core.claimCalls - calls).toBe(1)
    expect(core.settled.at(-1)).toBe(`${bob.deviceId}@1`)
    expect(core.epoch).toBe(2)
  })

  it('settles a claim whose package expired, self-updates to the next epoch and adds there, in one add', async () => {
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
    // Core accepted a claim for bob at epoch 0 and its package expired: the slot stays held, so
    // every claim at epoch 0, under any key, is 410. The add settles that key, publishes a
    // self-update (alice's roster, no Welcome), and claims bob again at epoch 1.
    core.spentEpochs.add(0)
    const reads = core.outcomeReads
    const calls = core.claimCalls
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    expect(room.getSnapshot().failure).toBeNull()
    expect(core.claimCalls - calls).toBe(2)
    expect(core.outcomeReads).toBe(reads)
    expect(ops.filter((op) => op === 'rotate')).toHaveLength(1)
    const [rotation, addition] = core.published.map(
      ({ body }) => JSON.parse(decoder.decode(body)) as Record<string, unknown>
    )
    expect(rotation).toMatchObject({ epoch: 0, deviceIds: [alice.deviceId] })
    expect(rotation!.welcome).toBeUndefined()
    // An ordinary staged commit: published under its own UUID operation key.
    expect(core.published[0]!.key).toMatch(
      /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/
    )
    expect(addition).toMatchObject({ epoch: 1 })
    expect(typeof addition!.welcome).toBe('string')
    expect(core.settled).toEqual([`${bob.deviceId}@0`, `${bob.deviceId}@1`])
    expect(core.epoch).toBe(2)
    expect([...core.roster.keys()]).toContain(bob.deviceId)
    // Bob joins at epoch 2 and reads alice.
    const bobRoom = controllerFor(bob, engineFor(bob), core)
    expect(await bobRoom.sync()).toMatchObject({ phase: 'ready', epoch: 2 })
    expect(await room.send('after the self-update')).toBe(true)
    await bobRoom.sync()
    expect(bobRoom.getSnapshot().items.at(-1)?.message?.text).toBe('after the self-update')
    // Spent again at the next epoch too: one self-update only, then the add stops with Retry,
    // nothing staged or stuck, and the next attempt adds.
    core.spentEpochs.add(2)
    core.spentEpochs.add(3)
    ops.length = 0
    expect(await room.addDevice(carol.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('conflict')
    expect(room.halted).toBe(false)
    expect(ops.filter((op) => op === 'rotate')).toHaveLength(1)
    expect(core.epoch).toBe(3)
    expect(core.settled.slice(2)).toEqual([`${carol.deviceId}@2`, `${carol.deviceId}@3`])
    core.spentEpochs.clear()
    expect(await room.addDevice(carol.deviceId)).toBe(true)
    expect(core.epoch).toBe(4)
  })

  it('retires a claim key only on a refusal about that claim at its epoch', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    await room.sync()
    // Core refuses alice's claim (a mute) and records it, but the answer names another
    // operation or another epoch: the key is kept.
    core.mutedClaims = true
    core.forgeOutcome = 'request-epoch'
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    core.forgeOutcome = 'operation'
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(core.settled).toEqual([])
    expect(room.getSnapshot().failure).toBe('forbidden')
    // About this claim at its epoch: retired, and the next attempt claims under a new key.
    core.forgeOutcome = null
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(core.settled).toEqual([`${bob.deviceId}@0`])
    core.mutedClaims = false
    // A lost claim answer, and the room moved meanwhile: the read answers `superseded`. The key
    // is settled only once that answer names a room past the claim's epoch.
    const lost = async (forged: 'room-epoch' | null) => {
      core.claimFailures.push(new TypeError('network'))
      core.onClaim = () => {
        core.onClaim = null
        core.epoch += 1
      }
      core.forgeOutcome = forged
      expect(await room.addDevice(bob.deviceId)).toBe(false)
      expect(room.getSnapshot().failure).toBe('network')
      core.epoch -= 1
      core.forgeOutcome = null
    }
    await lost('room-epoch')
    expect(core.settled).toEqual([`${bob.deviceId}@0`])
    await lost(null)
    expect(core.settled).toEqual([`${bob.deviceId}@0`, `${bob.deviceId}@0`])
    expect(await room.addDevice(bob.deviceId)).toBe(true)
  })

  it('settles a claim and stops the add on a final 404, a revoked target or no package, never as network', async () => {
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
    // Bob's device was revoked: Core's 404 is final for that claim (accepted earlier or not).
    core.revoked.add(bob.deviceId)
    const reads = core.outcomeReads
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('device-unavailable')
    expect(core.settled).toEqual([`${bob.deviceId}@0`])
    expect(core.outcomeReads).toBe(reads)
    expect(core.published).toHaveLength(0)
    expect(ops).not.toContain('add')
    expect(room.halted).toBe(false)
    // An edge's 404 (no registered problem type) is not Core's answer: the key is kept.
    core.revoked.delete(bob.deviceId)
    core.claimFailures.push(notFound(null))
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('network')
    expect(core.settled).toEqual([`${bob.deviceId}@0`])
    // Carol has published no package yet: the same final stop, and a later add succeeds.
    core.claimMissingOnce = true
    expect(await room.addDevice(carol.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('device-unavailable')
    expect(core.settled).toEqual([`${bob.deviceId}@0`, `${carol.deviceId}@0`])
    expect(await room.addDevice(carol.deviceId)).toBe(true)
    expect(core.epoch).toBe(1)
  })

  it('aborts on a derived superseded answer only once the room has passed the staged epoch', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const ops: RoomRequest['op'][] = []
    const room = controllerFor(alice, engine, core, { ops })
    await room.sync()
    // The POST never reaches Core, and the read answers `superseded` while naming the staged
    // epoch as the room's: a contradictory answer, which keeps the change staged.
    core.failNextCommit = 'network'
    core.supersededOnce = true
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('network')
    expect(ops).not.toContain('abort')
    expect(core.epoch).toBe(0)
    // The next sync publishes the same bytes, and Core accepts them.
    expect(await room.sync()).toMatchObject({ phase: 'ready', epoch: 1, failure: null })
    expect(ops).not.toContain('abort')
    expect(core.epoch).toBe(1)
  })

  it("moves the room on only on Core's typed 410, and ends an add at its second spent slot", async () => {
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
    // A 410 without Core's registered type (an edge's) decides nothing: the key is kept, the
    // room is not moved on, and it reads as a network failure.
    core.claimFailures.push(new ApiProblem({ type: null, status: 410, title: 'Gone' }))
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('network')
    expect(core.settled).toEqual([])
    expect(ops).not.toContain('rotate')
    expect(core.epoch).toBe(0)
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    const bobRoom = controllerFor(bob, engineFor(bob), core)
    expect(await bobRoom.sync()).toMatchObject({ phase: 'ready', epoch: 1 })
    // Alice's claim at epoch 1 meets a spent slot, and bob moves the head on meanwhile; the
    // slot at the new head is spent too. The second spent slot ends the add in conflict, with
    // no self-update, wherever the head moved.
    core.onClaim = async () => {
      core.onClaim = null
      expect(await bobRoom.addDevice(dave.deviceId)).toBe(true)
      core.spentEpochs.add(1)
      core.spentEpochs.add(2)
    }
    ops.length = 0
    expect(await room.addDevice(carol.deviceId)).toBe(false)
    expect(room.getSnapshot().failure).toBe('conflict')
    expect(room.halted).toBe(false)
    expect(ops).not.toContain('rotate')
    expect(core.epoch).toBe(2)
    expect(core.settled.slice(-2)).toEqual([`${carol.deviceId}@1`, `${carol.deviceId}@2`])
    // Nothing is stuck: once the slots free up the next attempt adds.
    core.spentEpochs.clear()
    expect(await room.addDevice(carol.deviceId)).toBe(true)
    expect(core.epoch).toBe(3)
  })

  it('confirms an accepted commit whose answer carries no roster from its own staged commit', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    await room.sync()
    // Core holds no accepted roster evidence to answer with: it names none, never another.
    core.omitsCommitRoster = true
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    expect(room.getSnapshot()).toMatchObject({ epoch: 1, failure: null })
    expect(await controllerFor(bob, engineFor(bob), core).sync()).toMatchObject({
      phase: 'ready',
      epoch: 1,
    })
  })

  it('stops an open controller before its next claim or send once another tab found a stop it could not seal', async () => {
    // Its own device: the stop is never sealed here, so it stays latched for this device only.
    const alice = await provision(51, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    await engineFor(alice).handle({ op: 'create', roomId: ROOM })
    // Alice's tabs share the obligation; no worker can seal a stop in this test.
    const obligation = browserObligation()
    const tab = () => {
      const ops: RoomRequest['op'][] = []
      const inner = portFor(engineFor(alice), ops)
      const port = async (request: RoomRequest): Promise<RoomReply> => {
        if (request.op === 'halt') {
          ops.push('halt')
          throw new ConfidentialDeviceUnavailableError('storage')
        }
        return inner(request)
      }
      return { ops, room: controllerFor(alice, engineFor(alice), core, { obligation, port }) }
    }
    const [claiming, sending] = [tab(), tab()]
    for (const { room } of [claiming, sending]) expect((await room.sync()).phase).toBe('ready')
    // Another tab found a stop on a page these tabs never read, and could not seal it: only
    // the obligation in this browser's storage holds it.
    expect(obligation.write('catch-up-required')).toBe(true)
    const claims = core.claimCalls
    // Each open tab tries to seal the kept stop before it writes, cannot, and writes nothing.
    expect(await claiming.room.addDevice(bob.deviceId)).toBe(false)
    expect(claiming.room.getSnapshot().failure).toBe('storage')
    expect(claiming.ops).toContain('halt')
    expect(core.claimCalls).toBe(claims)
    // The third tab encrypts its message, then finds the kept stop before delivering it.
    expect(await sending.room.send('in the old group')).toBe(false)
    expect(sending.room.getSnapshot().failure).toBe('storage')
    expect(sending.ops).toContain('halt')
    expect(core.sent).toHaveLength(0)
  })

  it('honours a stop found while a claim is in flight before publishing, and stops for good once it is sealed', async () => {
    const alice = await provision(52, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    await engineFor(alice).handle({ op: 'create', roomId: ROOM })
    // Alice's tabs share the obligation; no worker can seal a stop until `sealing` is set.
    const obligation = browserObligation()
    let sealing = false
    const tab = () => {
      const ops: RoomRequest['op'][] = []
      const inner = portFor(engineFor(alice), ops)
      const port = async (request: RoomRequest): Promise<RoomReply> => {
        if (request.op === 'halt' && !sealing) {
          ops.push('halt')
          throw new ConfidentialDeviceUnavailableError('storage')
        }
        return inner(request)
      }
      return { ops, room: controllerFor(alice, engineFor(alice), core, { obligation, port }) }
    }
    // The stop is found while this tab's claim is in flight: it is honoured before the change
    // staged from that claim is published.
    const committing = tab()
    expect((await committing.room.sync()).phase).toBe('ready')
    const claims = core.claimCalls
    core.onClaim = () => {
      core.onClaim = null
      obligation.write('catch-up-required')
    }
    expect(await committing.room.addDevice(bob.deviceId)).toBe(false)
    expect(committing.room.getSnapshot().failure).toBe('storage')
    expect(core.claimCalls).toBe(claims + 1)
    expect(committing.ops).toContain('add')
    expect(committing.ops).toContain('halt')
    expect(core.published).toHaveLength(0)
    // Once a worker can seal it, the next attempt stops that tab for good, still publishing
    // nothing.
    sealing = true
    expect(await committing.room.addDevice(bob.deviceId)).toBe(false)
    expect(committing.room.halted).toBe(true)
    expect(committing.room.getSnapshot()).toMatchObject({
      phase: 'error',
      failure: 'catch-up-required',
    })
    expect(core.published).toHaveLength(0)
    expect(obligation.read()).toBeNull()
    expect(core.epoch).toBe(0)
  })

  it('shows the stop for good and publishes nothing when neither the obligation nor the seal is kept', async () => {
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
    expect((await controllerFor(bob, engineFor(bob), core).sync()).phase).toBe('ready')
    await handles
      .get(alice.deviceId)!
      .removeMembers([bob.deviceId], [{ deviceId: alice.deviceId, publicKey: alice.publicKey }])
    aliceEngine.close()
    const aliceAgain = controllerFor(alice, engineFor(alice), core)
    expect(await aliceAgain.sync()).toMatchObject({ phase: 'ready', epoch: 2 })
    expect(await aliceAgain.addDevice(bob.deviceId)).toBe(true)
    // Storage refuses the obligation and the worker refuses the seal.
    const lost: ConfidentialHaltObligation = {
      read: () => null,
      write: () => false,
      clear: () => undefined,
    }
    const ops: RoomRequest['op'][] = []
    const inner = portFor(engineFor(bob), ops)
    const port = async (request: RoomRequest): Promise<RoomReply> => {
      if (request.op === 'halt') throw new ConfidentialDeviceUnavailableError('storage')
      return inner(request)
    }
    const room = controllerFor(bob, engineFor(bob), core, { obligation: lost, port })
    expect(await room.sync()).toMatchObject({ phase: 'error', failure: 're-admission-required' })
    expect(room.halted).toBe(true)
    // Nothing more is read, opened or published by this copy.
    ops.length = 0
    const lists = core.lists
    expect(await room.sync()).toMatchObject({ phase: 'error', failure: 're-admission-required' })
    expect(await room.send('in the old group')).toBe(false)
    expect(core.lists).toBe(lists)
    for (const op of ['restore', 'history', 'confirm', 'abort', 'ingest', 'send'] as const)
      expect(ops).not.toContain(op)
    // A replacement controller of this room in this browser session (the component mounted
    // again), with storage still refusing the obligation: the stop latched in this session
    // reaches it before it reads or opens anything, and its worker seals it this time.
    const replacementOps: RoomRequest['op'][] = []
    const replacement = controllerFor(bob, engineFor(bob), core, {
      obligation: lost,
      ops: replacementOps,
    })
    expect(await replacement.sync()).toMatchObject({
      phase: 'error',
      failure: 're-admission-required',
    })
    expect(replacement.halted).toBe(true)
    expect(core.lists).toBe(lists)
    expect(replacementOps).toContain('halt')
    for (const op of ['restore', 'history', 'confirm', 'abort', 'ingest', 'send'] as const)
      expect(replacementOps).not.toContain(op)
  })

  it('stops before its next claim once another tab of this browser announces a stop', async () => {
    const alice = await provision(41, 'alice')
    const bob = await provision(42, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const room = controllerFor(alice, engine, core)
    expect((await room.sync()).phase).toBe('ready')
    // Another tab found a stop and could keep it nowhere: it announces it to this browser.
    const tab = new BroadcastChannel('kodera.confidential.room-halt')
    try {
      tab.postMessage({ deviceId: bob.deviceId, roomId: ROOM, stop: 'malformed' })
      tab.postMessage({ deviceId: alice.deviceId, roomId: ROOM, stop: 'catch-up-required' })
      await new Promise((resolve) => setTimeout(resolve, 50))
    } finally {
      tab.close()
    }
    const claims = core.claimCalls
    const lists = core.lists
    expect(await room.addDevice(bob.deviceId)).toBe(false)
    expect(room.halted).toBe(true)
    expect(room.getSnapshot()).toMatchObject({ phase: 'error', failure: 'catch-up-required' })
    expect(core.claimCalls).toBe(claims)
    expect(core.lists).toBe(lists)
    expect(core.published).toHaveLength(0)
  })

  it('treats an obligation storage cannot read as a stop for that attempt, never as none', async () => {
    const alice = await provision(1, 'alice')
    const bob = await provision(2, 'bob')
    for (const p of [alice, bob]) peers.set(p.deviceId, p)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const readable = { read: (): ConfidentialRoomTerminal | 'unreadable' | null => null }
    const obligation: ConfidentialHaltObligation = {
      read: () => readable.read(),
      write: () => true,
      clear: () => undefined,
    }
    const room = controllerFor(alice, engine, core, { obligation })
    expect((await room.sync()).phase).toBe('ready')
    // Reported unreadable, and a read that throws: nothing is claimed or sent.
    for (const read of [
      (): 'unreadable' => 'unreadable',
      (): never => {
        throw new DOMException('denied', 'SecurityError')
      },
    ]) {
      readable.read = read
      expect(await room.addDevice(bob.deviceId)).toBe(false)
      expect(room.getSnapshot().failure).toBe('storage')
      expect(await room.send('while unreadable')).toBe(false)
      expect(room.getSnapshot().failure).toBe('storage')
    }
    expect(core.claimCalls).toBe(0)
    expect(core.sendCalls).toBe(0)
    expect(core.published).toHaveLength(0)
    expect(room.halted).toBe(false)
    // Readable again, with nothing owed: the add goes ahead.
    readable.read = () => null
    expect(await room.addDevice(bob.deviceId)).toBe(true)
    expect(core.epoch).toBe(1)
  })

  it('checks for a stop found anywhere in this browser before each send attempt, claim and upload', async () => {
    const target = await provision(30, 'target')
    peers.set(target.deviceId, target)
    const open = async (n: number, onReply?: (op: RoomRequest['op']) => void) => {
      const writer = await provision(n, `writer-${n}`)
      peers.set(writer.deviceId, writer)
      const core = new FakeCore()
      core.roster.set(writer.deviceId, writer)
      const engine = engineFor(writer)
      await engine.handle({ op: 'create', roomId: ROOM })
      const inner = portFor(engine)
      const port = async (request: RoomRequest): Promise<RoomReply> => {
        const reply = await inner(request)
        onReply?.(request.op)
        return reply
      }
      const obligation = browserObligation()
      const room = controllerFor(writer, engine, core, { obligation, port, attachments: true })
      expect((await room.sync()).phase).toBe('ready')
      return { core, obligation, room }
    }
    // A send attempt fails, and another tab finds a stop meanwhile: no second attempt.
    const sending = await open(31)
    sending.core.sendFailures.push(new TypeError('network'))
    sending.core.onSend = () => {
      sending.core.onSend = null
      sending.obligation.write('catch-up-required')
    }
    expect(await sending.room.send('retried')).toBe(false)
    expect(sending.core.sendCalls).toBe(1)
    expect(sending.core.sent).toHaveLength(0)
    expect(sending.room.halted).toBe(true)
    expect(sending.room.getSnapshot().failure).toBe('catch-up-required')
    // A stop found while the adapter waited for the claim slot and signed: nothing is sent.
    const claiming = await open(32)
    claiming.core.beforeClaimSent = () => claiming.obligation.write('catch-up-required')
    expect(await claiming.room.addDevice(target.deviceId)).toBe(false)
    expect(claiming.core.claimCalls).toBe(0)
    expect(claiming.core.published).toHaveLength(0)
    expect(claiming.room.halted).toBe(true)
    // A stop found while an attachment was sealed: it is never uploaded, nor the message sent.
    const uploading = await open(33, (op) => {
      if (op === 'seal-attachment') uploading.obligation.write('catch-up-required')
    })
    expect(
      await uploading.room.send('with a file', [
        { name: 'a.txt', mime: 'text/plain', bytes: encoder.encode('quarterly numbers') },
      ])
    ).toBe(false)
    expect(uploading.core.blobs.size).toBe(0)
    expect(uploading.core.sendCalls).toBe(0)
    expect(uploading.room.halted).toBe(true)
  })

  it('stops a restored room whose sealed marks carry a stop before publishing or showing it', async () => {
    const alice = await provision(1, 'alice')
    peers.set(alice.deviceId, alice)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    await engine.handle({ op: 'create', roomId: ROOM })
    const ops: RoomRequest['op'][] = []
    const inner = portFor(engine, ops)
    // A restore that still answers (another tab sealed the stop after it read the checkpoint).
    const port = async (request: RoomRequest): Promise<RoomReply> => {
      const reply = await inner(request)
      return request.op === 'marks' && reply.kind === 'marks'
        ? { ...reply, stop: 're-admission-required' }
        : reply
    }
    const room = controllerFor(alice, engine, core, { port })
    expect(await room.sync()).toMatchObject({ phase: 'error', failure: 're-admission-required' })
    expect(room.halted).toBe(true)
    expect(ops).toContain('restore')
    expect(ops).not.toContain('history')
  })

  it('opens nothing after a failed halt, even over a later page without the newer Welcome', async () => {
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
    expect((await controllerFor(bob, bobEngine, core).sync()).phase).toBe('ready')
    bobEngine.close()
    // Alice removes bob and adds him again: a Welcome newer than bob's stored room.
    await handles
      .get(alice.deviceId)!
      .removeMembers([bob.deviceId], [{ deviceId: alice.deviceId, publicKey: alice.publicKey }])
    aliceEngine.close()
    const aliceAgain = controllerFor(alice, engineFor(alice), core)
    expect(await aliceAgain.sync()).toMatchObject({ phase: 'ready', epoch: 2 })
    expect(await aliceAgain.addDevice(bob.deviceId)).toBe(true)

    // Bob's browser meets that Welcome, but sealing the stop fails twice.
    const obligation = browserObligation()
    const ops: RoomRequest['op'][] = []
    let haltFailures = 2
    const port = (engine: ConfidentialRoomEngine) => {
      const inner = portFor(engine, ops)
      return async (request: RoomRequest): Promise<RoomReply> => {
        if (request.op === 'halt' && haltFailures-- > 0) {
          ops.push('halt')
          throw new ConfidentialDeviceUnavailableError('storage')
        }
        return inner(request)
      }
    }
    const first = controllerFor(bob, engineFor(bob), core, {
      obligation,
      port: port(engineFor(bob)),
    })
    expect(await first.sync()).toMatchObject({ phase: 'error', failure: 'storage' })
    expect(first.halted).toBe(false)
    expect(obligation.read()).toBe('re-admission-required')
    // The next poll reads a stale page that omits the Welcome: the old group is not opened.
    core.staleLists = 3
    ops.length = 0
    expect(await first.sync()).toMatchObject({ phase: 'error', failure: 'storage' })
    expect(ops[0]).toBe('halt')
    for (const op of ['restore', 'history', 'confirm', 'abort', 'ingest'] as const)
      expect(ops).not.toContain(op)
    // A reload over the same stale pages seals the kept stop before anything else.
    ops.length = 0
    const reloaded = controllerFor(bob, engineFor(bob), core, {
      obligation,
      port: port(engineFor(bob)),
    })
    expect(await reloaded.sync()).toMatchObject({
      phase: 'error',
      failure: 're-admission-required',
    })
    expect(reloaded.halted).toBe(true)
    expect(ops[0]).toBe('halt')
    for (const op of ['restore', 'history', 'confirm', 'abort', 'ingest'] as const)
      expect(ops).not.toContain(op)
    expect(obligation.read()).toBeNull()
    // Sealed: a later open meets the stop in the worker, with no obligation left.
    ops.length = 0
    const later = controllerFor(bob, engineFor(bob), core, { obligation, ops })
    expect(await later.sync()).toMatchObject({ failure: 're-admission-required' })
    expect(ops).not.toContain('history')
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

  it('reads persisted marks after a worker restart so a 503 on the first feed request still surfaces a sealed room stop', async () => {
    const alice = await provision(1, 'alice')
    peers.set(alice.deviceId, alice)
    const core = new FakeCore()
    core.roster.set(alice.deviceId, alice)
    const engine = engineFor(alice)
    const room = controllerFor(alice, engine, core)
    expect((await room.sync()).phase).toBe('ready')

    expect(
      await engine.handle({ op: 'halt', roomId: ROOM, stop: 're-admission-required' })
    ).toEqual({
      kind: 'done',
    })

    // Fresh restarted worker core (empty in-memory #rooms) still refuses an unstored room as absent,
    // while reading the persisted stop for the stored room when sync hits a headerless 503.
    const restartedEngine = engineFor(alice)
    expect(await restartedEngine.handle({ op: 'marks', roomId: uuid(0xee) })).toEqual({
      kind: 'refused',
      code: 'absent',
    })
    expect(await restartedEngine.handle({ op: 'marks', roomId: ROOM })).toEqual({
      kind: 'marks',
      confirmed: 0,
      stop: 're-admission-required',
    })

    const baseRelay = core.relay(alice)
    const relay503: ConfidentialRoomRelay = {
      ...baseRelay,
      list: async () => {
        throw new ApiProblem({
          type: 'https://kodera.io/problems/service-unavailable',
          status: 503,
          title: 'Unavailable',
        })
      },
    }
    const restartedCtrl = new ConfidentialRoomController({
      roomId: ROOM,
      deviceId: alice.deviceId,
      signingKey: alice.signingKey,
      channelId: CHANNEL,
      port: portFor(restartedEngine),
      relay: relay503,
    })
    const restartedSnapshot = await restartedCtrl.sync()
    expect(restartedCtrl.halted).toBe(true)
    expect(restartedSnapshot.phase).toBe('error')
    expect(restartedSnapshot.failure).toBe('re-admission-required')
  })
})
