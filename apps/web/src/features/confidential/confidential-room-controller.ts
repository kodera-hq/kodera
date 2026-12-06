// Page-side orchestration of one confidential room. It never holds keys: every cryptographic
// step is a `RoomPort` request to the device worker, and every relay step is public HTTP.
//
// 9A host contracts honoured here (see `room-messaging.spec.md`):
// 1. The ordered feed is drained through the head before any local epoch change (`addDevice`
//    refuses unless the drain reached the head).
// 2. A stored epoch change is published only from `pendingCommit()` after a restore (the
//    worker returns it in the restore reply); never from IndexedDB `pendingSends`.
// 3. A staged epoch change is aborted by ID only on Core's durable answer about its exact signed
//    request: `refused` (a recorded refusal of those bytes, or the room passed their epoch
//    without accepting them, which counts only when the answer's room epoch is past the staged
//    one), so no copy of it can ever be accepted, and only once the answer names a commit at
//    the staged epoch. `accepted` (and a 2xx answer) confirms it at Core's
//    sequence once the accepted commit bytes and epoch are the staged ones; `unknown`, any other
//    answer or no answer leaves it staged.
// 4. Reads refused with `Conflict` during a superseded window wait for confirm/abort, then retry.
// 5. Deliveries are acknowledged only after the worker wrote them to the room's encrypted
//    history (durable handoff) and the page state holds them.
//
// The read cursor advances only past an envelope that was fully handled, so a refused or
// interrupted step is read again on the next drain. Any failure closes the local handle: the
// next sync restores from IndexedDB and publishes or aborts a staged change first.
import { ApiProblem } from '../../api/client'
import { ROOM_STOPS } from './confidential-room-protocol'
import type {
  RoomCode,
  RoomHistoryItem,
  RoomMessage,
  RoomParkedCommit,
  RoomPendingCommit,
  RoomReply,
  RoomRequest,
  RoomRosterEntry,
} from './confidential-room-protocol'
import {
  base64,
  base64Bytes,
  workerEnvelope,
  type ConfidentialEnvelopeAccepted,
  type ConfidentialEnvelopePage,
  type ConfidentialEpochCommitted,
  type ConfidentialKeyPackageClaim,
  type ConfidentialOperationOutcome,
  type RelayEnvelope,
  type RelayRosterEntry,
} from './confidential-room-http'
import {
  classifyConfidentialSession,
  type ConfidentialBoundary,
  type ConfidentialSessionEvidence,
} from './room-boundary'
import { confidentialRetryAfterS } from './retryAfter'

/** One worker round trip. Throws only when the worker itself failed (not a room refusal). */
export type RoomPort = (request: RoomRequest) => Promise<RoomReply>
/** A locally checked discovery result, with the bundle's keys and its security code. */
export type VerifiedDevice = ConfidentialSessionEvidence['devices'][number] & {
  readonly code: readonly string[] | null
}
export type VerifiedDevices = readonly VerifiedDevice[]
export interface ConfidentialRoomRelay {
  list(after: number): Promise<ConfidentialEnvelopePage>
  send(body: Uint8Array, idempotencyKey: string): Promise<ConfidentialEnvelopeAccepted>
  commit(body: Uint8Array, idempotencyKey: string): Promise<ConfidentialEpochCommitted>
  /**
   * Core's durable answer about this device's signed commit, sent under `operationId`: the read
   * presents the exact signed request, so it is answered for those bytes and this device only.
   */
  outcome(operationId: string, signedBody: Uint8Array): Promise<ConfidentialOperationOutcome>
  /**
   * Core's answer about the claim this page sent for target and epoch (signed again: Ed25519
   * is deterministic), or `null` when this page sent none.
   */
  claimOutcome(targetDeviceId: string, epoch: number): Promise<ConfidentialOperationOutcome | null>
  /**
   * Signs `claim-key-package` with this device and claims the target's package. The adapter
   * retains one operation key per room, target and epoch, so a lost response replays. `ready`
   * runs once the slot is held and the request signed, immediately before it is sent; when it
   * throws, nothing is sent.
   */
  claim(
    targetDeviceId: string,
    epoch: number,
    ready?: () => Promise<void>
  ): Promise<ConfidentialKeyPackageClaim>
  /**
   * The claim for this target and epoch was used, or Core recorded its refusal: forget its
   * operation key, unless
   * the slot already holds another one (another tab's newer claim).
   */
  settleClaim?(targetDeviceId: string, epoch: number): Promise<void>
  upload(ciphertext: Uint8Array<ArrayBuffer>, ciphertextSha256: string): Promise<string>
  download(attachmentRef: string, bytes: number): Promise<Uint8Array<ArrayBuffer>>
  /**
   * Room discovery plus local cross-signing verification, with the room and channel Core bound
   * the relay to (the page refuses a relay bound to another channel or room).
   */
  verify(): Promise<{
    readonly roomId: string
    readonly channelId: string
    readonly devices: VerifiedDevices
  }>
}
/**
 * A stop this device found but the worker has not sealed yet. It is kept before the seal is
 * attempted, so a failed seal cannot let a later open (this tab, another, or after a reload
 * over a page that no longer shows the evidence) proceed in the old group: every open retries
 * the seal first and opens nothing until it succeeds.
 */
export interface ConfidentialHaltObligation {
  /**
   * The stop owed, `null` when none is, or `'unreadable'` when storage could not be read: an
   * unreadable obligation counts as a stop for this attempt (fail closed), never as none.
   */
  read(): ConfidentialRoomTerminal | 'unreadable' | null
  /** `false` when it could not be kept durably (the in-memory obligation still holds). */
  write(stop: ConfidentialRoomTerminal): boolean
  clear(): void
}
/** Master keys a person pinned on this browser after comparing security codes. */
export interface ConfidentialTrustStore {
  read(): ReadonlyMap<string, string>
  pin(deviceId: string, masterKey: string): void
}

export type ConfidentialRoomFailure =
  | RoomCode
  | 'network'
  /**
   * Core reached but could not record a refusal for this device (its bound of refused changes
   * at this epoch): nothing was kept, and the change stays staged for a later retry.
   */
  | 'operation-cap'
  /**
   * Core refuses this device's writes in this channel (a mute or a lost permission). A staged
   * change is withdrawn only on Core's recorded refusal of it; otherwise it stays staged and is
   * decided on a later sync. Retry once permitted.
   */
  | 'forbidden'
  /**
   * The device being added cannot be claimed: it is no longer active, or it has no key package.
   * Core's answer is final for that claim, so its key is settled and the add stops.
   */
  | 'device-unavailable'
  | 'rekey-required'
  | 'not-ready'
  | 'channel-mismatch'
  /** An older membership change cannot be checked: this browser's copy stops for good. */
  | 'catch-up-required'
  /** A newer Welcome addresses this device while its stored room is older (fail closed). */
  | 're-admission-required'
/**
 * Stops no retry can lift: this browser's copy of the room never reads, publishes or sends
 * again, and the recovery is a new device (another browser or profile) added by an owner.
 */
export type ConfidentialRoomTerminal = Extract<
  ConfidentialRoomFailure,
  'catch-up-required' | 're-admission-required'
>
export function terminalFailure(
  failure: ConfidentialRoomFailure | null
): failure is ConfidentialRoomTerminal {
  return failure === 'catch-up-required' || failure === 're-admission-required'
}
export interface ConfidentialTimelineItem {
  readonly key: string
  readonly sequence: number | null
  readonly senderDeviceId: string
  readonly own: boolean
  readonly state: 'sending' | 'delivered' | 'failed' | 'undecryptable'
  readonly message: RoomMessage | null
  /** Delivered, but this device could not keep its own copy in the encrypted history. */
  readonly unsaved?: boolean
}
export interface ConfidentialRoomSnapshot {
  readonly phase: 'idle' | 'opening' | 'awaiting-welcome' | 'ready' | 'error'
  readonly failure: ConfidentialRoomFailure | null
  readonly epoch: number | null
  readonly rekeyRequired: boolean
  readonly roster: readonly { readonly deviceId: string; readonly signingKey: string }[]
  readonly verification: VerifiedDevices
  /** Pinned master keys by device ID (a pin counts only while it equals the bundle's key). */
  readonly trusted: ReadonlyMap<string, string>
  readonly boundary: ConfidentialBoundary
  readonly items: readonly ConfidentialTimelineItem[]
}
export interface OutgoingFile {
  readonly name: string
  readonly mime: string
  readonly bytes: Uint8Array<ArrayBuffer>
}

const MAX_ITEMS = 500
const MAX_PAGES = 1000
const SEND_ATTEMPTS = 3
const EMPTY: ConfidentialRoomSnapshot = Object.freeze({
  phase: 'idle',
  failure: null,
  epoch: null,
  rekeyRequired: false,
  roster: Object.freeze([]),
  verification: Object.freeze([]),
  trusted: new Map<string, string>(),
  boundary: 'confidential-unavailable',
  items: Object.freeze([]),
})

/**
 * Stops found in this browser session, by device and room. A stop is latched here before it is
 * kept or sealed anywhere, and announced to the other tabs of this browser: when neither the
 * obligation nor the worker's seal could be written, every other controller of the room in
 * this session (a sibling, or one created after a reload of the component) still stops before
 * it publishes anything.
 */
const latched = new Map<string, ConfidentialRoomTerminal>()
const HALT_CHANNEL = 'kodera.confidential.room-halt'
const haltChannel: BroadcastChannel | null = (() => {
  try {
    if (typeof BroadcastChannel !== 'function') return null
    const channel = new BroadcastChannel(HALT_CHANNEL)
    channel.onmessage = (event: MessageEvent) => {
      const data: unknown = event.data
      if (data === null || typeof data !== 'object') return
      const { deviceId, roomId, stop } = data as Record<string, unknown>
      if (typeof deviceId !== 'string' || typeof roomId !== 'string') return
      if (stop !== 'catch-up-required' && stop !== 're-admission-required') return
      latched.set(`${deviceId}:${roomId}`, stop)
    }
    // Where the runtime offers it (Node), the channel does not keep the process alive.
    ;(channel as { unref?: () => void }).unref?.()
    return channel
  } catch {
    return null
  }
})()
function latch(deviceId: string, roomId: string, stop: ConfidentialRoomTerminal): void {
  latched.set(`${deviceId}:${roomId}`, stop)
  try {
    haltChannel?.postMessage({ deviceId, roomId, stop })
  } catch {
    /* This page's latch still holds it. */
  }
}

class Stop extends Error {
  constructor(readonly failure: ConfidentialRoomFailure) {
    super(failure)
    this.name = 'ConfidentialRoomStop'
  }
}
function refusal(reply: RoomReply): never {
  throw new Stop(reply.kind === 'refused' ? reply.code : 'invalid-input')
}
/** The adapter could not keep an operation key durably, so it refused to send the request. */
function storageRefusal(error: unknown): boolean {
  return (
    error instanceof Error &&
    error.name === 'ConfidentialDeviceUnavailableError' &&
    (error as Error & { code?: unknown }).code === 'storage'
  )
}
const decoder = new TextDecoder('utf-8', { fatal: true })
/** The pre-commit epoch and MLS commit bytes of a stored signed `commit-epoch` body. */
function commitIdentity(body: Uint8Array): { epoch: number; ciphertext: string } | null {
  try {
    const parsed: unknown = JSON.parse(decoder.decode(body))
    if (parsed === null || typeof parsed !== 'object') return null
    const { epoch, ciphertext } = parsed as Record<string, unknown>
    if (typeof epoch !== 'number' || !Number.isSafeInteger(epoch) || epoch < 0) return null
    base64Bytes(ciphertext, 16, 262_144)
    return { epoch, ciphertext: ciphertext as string }
  } catch {
    return null
  }
}
function isStop(code: RoomCode): code is ConfidentialRoomTerminal {
  return ROOM_STOPS.includes(code)
}
async function sha256Hex(bytes: Uint8Array<ArrayBuffer>): Promise<string> {
  const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))
  return Array.from(digest, (b) => b.toString(16).padStart(2, '0')).join('')
}
function relayFailure(error: unknown): ConfidentialRoomFailure {
  if (error instanceof Stop) return error.failure
  if (storageRefusal(error)) return 'storage'
  if (error instanceof ApiProblem) {
    if (error.status === 409) return 'conflict'
    if (error.status === 403) return 'forbidden'
    // Core answered and kept nothing: not a network failure, and not a refusal either.
    if (error.status === 429 && error.type === 'https://kodera.io/problems/operation-cap')
      return 'operation-cap'
  }
  return 'network'
}
function memoryTrust(): ConfidentialTrustStore {
  const pins = new Map<string, string>()
  return { read: () => new Map(pins), pin: (deviceId, key) => void pins.set(deviceId, key) }
}
function memoryObligation(): ConfidentialHaltObligation {
  let owed: ConfidentialRoomTerminal | null = null
  return {
    read: () => owed,
    write: (stop) => ((owed = stop), true),
    clear: () => void (owed = null),
  }
}
/** The commit identity a 2xx or `accepted` answer must name to confirm a staged change. */
async function stagedDigest(staged: { ciphertext: string }): Promise<string> {
  return sha256Hex(base64Bytes(staged.ciphertext, 16, 262_144))
}

const isRetryableDelay = (s: number | undefined): s is number =>
  s !== undefined && Number.isFinite(s) && s >= 0 && s <= 3_600

const UNAVAILABLE_BASE_BACKOFF_MS = 30_000
const MAX_UNAVAILABLE_BACKOFF_MS = 300_000
const MAX_UNAVAILABLE_RETRIES = 3

function mergeUnavailable(
  prev: { readonly retryAfterS: number | undefined } | null,
  retryAfterS: number | undefined
): { readonly retryAfterS: number | undefined } {
  if (prev === null) return { retryAfterS }
  if (!isRetryableDelay(prev.retryAfterS)) return prev
  if (!isRetryableDelay(retryAfterS)) return { retryAfterS }
  return { retryAfterS: Math.max(prev.retryAfterS, retryAfterS) }
}

export class ConfidentialRoomController {
  readonly roomId: string
  readonly deviceId: string
  readonly channelId: string
  readonly #signingKey: string
  readonly #port: RoomPort
  readonly #relay: ConfidentialRoomRelay
  readonly #trust: ConfidentialTrustStore
  readonly #obligation: ConfidentialHaltObligation
  /** A stop found in this controller whose seal has not succeeded yet. */
  #owed: ConfidentialRoomTerminal | null = null
  readonly #attachments: boolean
  readonly #listeners = new Set<() => void>()
  #snapshot: ConfidentialRoomSnapshot = EMPTY
  #queue: Promise<unknown> = Promise.resolve()
  #opened = false
  #cursor = 0
  #headEpoch = 0
  /** The relay sequence of the last epoch change this device confirmed: drains must cover it. */
  #mustReach = 0
  /** A change was confirmed during this drain: the page in hand may predate its commit. */
  #confirmedInDrain = false
  /** An epoch change was published since the last verification. */
  #reverify = false
  #roster: readonly RelayRosterEntry[] = []
  #closed = false
  /** Core's discovery named this relay's room and channel (required before any read or send). */
  #channelBound = false
  #channelMismatch = false
  /** A stop no retry can lift: every later entry point refuses before touching the room. */
  #terminal: ConfidentialRoomTerminal | null = null
  /** The highest head epoch Core reported (a page reporting an older one is stale). */
  #maxHead = 0
  /** Most recent 503 unavailability signal from Core, cleared at the start and success of sync. */
  #lastUnavailable: { readonly retryAfterS: number | undefined } | null = null
  #syncRetryNotBefore = 0
  #syncRetryHalted = false
  #unavailableStreak = 0
  #opUnavailable: { readonly retryAfterS: number | undefined } | null = null
  #verifyBackoffUntil = 0
  #verifyUnavailableStreak = 0
  #verifyHalted = false
  readonly #pageBudget: number

  constructor(options: {
    roomId: string
    deviceId: string
    /** This device's canonical base64 signing key, from the worker's `identity` reply. */
    signingKey: string
    channelId: string
    port: RoomPort
    relay: ConfidentialRoomRelay
    trust?: ConfidentialTrustStore
    /** Where a stop is kept until the worker seals it (durable across reloads and tabs). */
    obligation?: ConfidentialHaltObligation
    /** Sealed files. Off until the worker reads `File` bytes and applies the file preflight. */
    attachments?: boolean
    /** Feed pages one drain reads before it yields (lower only in tests). */
    pageBudget?: number
  }) {
    this.roomId = options.roomId
    this.deviceId = options.deviceId
    this.channelId = options.channelId
    this.#signingKey = options.signingKey
    this.#port = options.port
    this.#relay = options.relay
    this.#trust = options.trust ?? memoryTrust()
    this.#obligation = options.obligation ?? memoryObligation()
    this.#attachments = options.attachments ?? false
    this.#pageBudget = options.pageBudget ?? MAX_PAGES
    this.#snapshot = Object.freeze({ ...EMPTY, trusted: this.#trust.read() })
  }

  get attachmentsEnabled(): boolean {
    return this.#attachments
  }
  get unavailableRetry(): { readonly retryAfterS: number | undefined } | null {
    return this.#lastUnavailable
  }
  get syncRetryDelayMs(): number | null | undefined {
    if (this.#syncRetryHalted) return null
    if (this.#syncRetryNotBefore > 0) {
      const remaining = this.#syncRetryNotBefore - Date.now()
      if (remaining > 0) return remaining
    }
    return undefined
  }
  #syncPollingSuspended(): boolean {
    return this.#syncRetryHalted || Date.now() < this.#syncRetryNotBefore
  }
  #clearUnavailable(): void {
    this.#lastUnavailable = null
    this.#syncRetryNotBefore = 0
    this.#syncRetryHalted = false
    this.#unavailableStreak = 0
    this.#opUnavailable = null
  }
  #recordUnavailable(retryAfterS: number | undefined): void {
    this.#opUnavailable = mergeUnavailable(this.#opUnavailable, retryAfterS)
  }
  #commitUnavailable(countAutomatic = true): void {
    if (this.#opUnavailable === null) return
    const op = this.#opUnavailable
    this.#opUnavailable = null
    this.#lastUnavailable = mergeUnavailable(this.#lastUnavailable, op.retryAfterS)
    if (!isRetryableDelay(op.retryAfterS)) {
      this.#syncRetryHalted = true
    } else if (!this.#syncRetryHalted) {
      if (countAutomatic) {
        this.#unavailableStreak += 1
        if (this.#unavailableStreak > MAX_UNAVAILABLE_RETRIES) {
          this.#syncRetryHalted = true
        }
      } else {
        this.#unavailableStreak = Math.max(1, this.#unavailableStreak)
      }
      if (!this.#syncRetryHalted) {
        const backoff = Math.min(
          MAX_UNAVAILABLE_BACKOFF_MS,
          UNAVAILABLE_BASE_BACKOFF_MS * 2 ** (this.#unavailableStreak - 1)
        )
        const delayMs = Math.max(op.retryAfterS * 1_000, backoff)
        this.#syncRetryNotBefore = Math.max(this.#syncRetryNotBefore, Date.now() + delayMs)
      }
    }
    if (this.#snapshot.verification.length > 0) {
      this.#set({ verification: Object.freeze([]) })
    }
  }
  /** This browser's copy of the room stopped for good: polling it again is pointless. */
  get halted(): boolean {
    return this.#terminal !== null
  }
  /** Show the terminal stop again (an entry point was used after it); `true` if stopped. */
  #refuseHalted(): boolean {
    if (this.#terminal === null) return false
    this.#opened = false
    this.#set({ phase: 'error', failure: this.#terminal })
    return true
  }
  /** The worker holds the stop durably: this copy never reads, publishes or sends again. */
  #stop(failure: ConfidentialRoomTerminal): never {
    this.#terminal = failure
    this.#opened = false
    this.#set({ phase: 'error', failure })
    throw new Stop(failure)
  }
  /**
   * Seal the stop in the worker (the room's checkpoint and marks, in one transaction) before
   * this controller treats it as final. The stop is first kept as an obligation, so a refused
   * or failed seal still opens nothing: it is a storage failure, and every later open retries
   * the seal before it reads the room, whatever the page then shows.
   */
  async #halt(stop: ConfidentialRoomTerminal): Promise<never> {
    // Latched first: every controller of this room in this browser session stops from here on,
    // whatever the writes below manage to keep.
    latch(this.deviceId, this.roomId, stop)
    this.#owed = stop
    const kept = this.#obligation.write(stop)
    let reply: RoomReply | null = null
    try {
      reply = await this.#call({ op: 'halt', roomId: this.roomId, stop })
    } catch (error) {
      // The room already holds another durable stop: that one stands.
      if (error instanceof Stop && this.#terminal !== null) {
        this.#settleObligation()
        throw error
      }
    }
    if (reply?.kind === 'done') {
      this.#settleObligation()
      this.#stop(stop)
    }
    // Neither the obligation nor the seal was kept: nothing durable remembers the stop, so this
    // copy stops here for good and shows it. A retry could otherwise open the old group.
    if (!kept) this.#stop(stop)
    throw new Stop('storage')
  }
  #settleObligation(): void {
    // The worker's seal now holds the stop, and every open of the room reads it there first.
    latched.delete(`${this.deviceId}:${this.roomId}`)
    this.#owed = null
    this.#obligation.clear()
  }
  /**
   * A stop found earlier and not sealed yet: seal it now, before anything is opened or
   * published. It is read again from this browser's storage every time, so a stop another tab
   * found stops this open controller before its next publish.
   */
  async #honourObligation(): Promise<void> {
    if (this.#terminal !== null) throw new Stop(this.#terminal)
    let owed: ConfidentialRoomTerminal | 'unreadable' | null =
      this.#owed ?? latched.get(`${this.deviceId}:${this.roomId}`) ?? null
    if (owed === null) {
      try {
        owed = this.#obligation.read()
      } catch {
        owed = 'unreadable'
      }
    }
    // An obligation that cannot be read may hold a stop: nothing is opened or published.
    if (owed === 'unreadable') throw new Stop('storage')
    if (owed !== null) await this.#halt(owed)
  }
  getSnapshot = (): ConfidentialRoomSnapshot => this.#snapshot
  subscribe = (listener: () => void): (() => void) => {
    this.#listeners.add(listener)
    return () => this.#listeners.delete(listener)
  }
  #set(patch: Partial<ConfidentialRoomSnapshot>): void {
    if (this.#closed) return
    const next = { ...this.#snapshot, ...patch }
    const boundary = classifyConfidentialSession({
      sessionReady: next.phase === 'ready',
      rekeyRequired: next.rekeyRequired,
      roster: next.roster,
      devices: this.#syncPollingSuspended() ? [] : next.verification,
      trusted: next.trusted,
      own: { deviceId: this.deviceId, signingKey: this.#signingKey },
    })
    this.#snapshot = Object.freeze({ ...next, boundary })
    for (const listener of [...this.#listeners]) listener()
  }
  #push(item: ConfidentialTimelineItem): void {
    const items = [...this.#snapshot.items.filter((entry) => entry.key !== item.key), item]
    this.#set({ items: Object.freeze(items.slice(-MAX_ITEMS)) })
  }
  #serial<T>(task: () => Promise<T>): Promise<T> {
    const run = this.#queue.then(task, task)
    this.#queue = run.catch(() => undefined)
    return run
  }
  async #call(request: RoomRequest): Promise<RoomReply> {
    if (this.#closed) throw new Stop('restore-required')
    const reply = await this.#port(request)
    if (reply.kind === 'refused' && reply.code === 'restore-required') this.#opened = false
    // The worker already holds a durable stop for this room (this tab's or another's).
    if (reply.kind === 'refused' && isStop(reply.code)) this.#stop(reply.code)
    return reply
  }
  #rosterRequest(roster: readonly RelayRosterEntry[] = this.#roster): readonly RoomRosterEntry[] {
    return roster.map((entry) => ({ deviceId: entry.deviceId, publicKey: entry.publicKey }))
  }

  async #honourLocalStop(): Promise<void> {
    await this.#honourObligation()
    const reply = await this.#call({ op: 'marks', roomId: this.roomId })
    if (reply.kind === 'marks' && reply.stop !== null) this.#stop(reply.stop)
    if (reply.kind === 'refused' && reply.code === 'storage') throw new Stop('storage')
  }

  /** Check browser-local stop obligations and sealed worker marks without contacting the relay. */
  checkLocalStop(): Promise<void> {
    return this.#serial(async () => {
      if (this.#channelMismatch || this.#refuseHalted()) return
      try {
        await this.#honourLocalStop()
      } catch (error) {
        this.#opened = false
        this.#set({ phase: 'error', failure: relayFailure(error) })
      }
    })
  }

  /** Bind the relay to this channel, then drain the ordered feed, opening or joining first. */
  sync(options?: { manual?: boolean }): Promise<ConfidentialRoomSnapshot> {
    return this.#serial(async () => {
      if (this.#channelMismatch || this.#refuseHalted()) return this.#snapshot
      const manual = Boolean(options?.manual)
      const blocked = this.#syncRetryHalted || Date.now() < this.#syncRetryNotBefore
      if (!manual && blocked) {
        try {
          await this.#honourLocalStop()
        } catch (error) {
          this.#opened = false
          this.#set({ phase: 'error', failure: relayFailure(error) })
        }
        return this.#snapshot
      }
      if (!manual && !blocked) {
        this.#lastUnavailable = null
        this.#syncRetryNotBefore = 0
      }
      this.#opUnavailable = null
      try {
        // A stop found anywhere in this browser is honoured before anything is read.
        await this.#honourObligation()
        const bound = this.#channelBound
        await this.#catchUp(manual)
        this.#clearUnavailable()
        // Every poll re-reads discovery: a replaced bundle (new master key, same signing key)
        // or a roster change invalidates the verified label without waiting for a reopen.
        if (bound || this.#reverify) await this.#verify(manual)
      } catch (error) {
        const relayUnavailable = error instanceof ApiProblem && error.status === 503
        if (relayUnavailable) {
          this.#recordUnavailable(confidentialRetryAfterS(error))
          try {
            await this.#honourLocalStop()
          } catch (stopError) {
            this.#opened = false
            this.#set({
              phase: 'error',
              failure: relayFailure(stopError),
              verification: Object.freeze([]),
            })
            this.#commitUnavailable(!manual)
            return this.#snapshot
          }
        } else if (!manual && !blocked && this.#opUnavailable === null) {
          this.#unavailableStreak = 0
        }
        // The next sync restores from IndexedDB: a staged change is published or aborted first.
        this.#opened = false
        this.#set({
          phase: 'error',
          failure: relayFailure(error),
          ...(relayUnavailable ? { verification: Object.freeze([]) } : {}),
        })
      }
      this.#commitUnavailable(!manual)
      return this.#snapshot
    })
  }

  /** `true` only when the drain consumed the feed through the relay's head. */
  async #catchUp(manual = false): Promise<boolean> {
    if (this.#channelMismatch) throw new Stop('channel-mismatch')
    // Nothing from the relay is read, opened or shown before Core binds it to this channel.
    if (!this.#channelBound && !(await this.#verify(manual)))
      throw new Stop(this.#channelMismatch ? 'channel-mismatch' : 'network')
    return this.#drain()
  }

  async #drain(): Promise<boolean> {
    if (!this.#opened) this.#set({ phase: 'opening', failure: null })
    this.#confirmedInDrain = false
    for (let pages = 0; pages < this.#pageBudget; pages++) {
      const page = await this.#relay.list(this.#cursor)
      if (page.roomId !== this.roomId) throw new Stop('channel-mismatch')
      this.#roster = page.devices
      this.#headEpoch = page.epoch
      this.#maxHead = Math.max(this.#maxHead, page.epoch)
      this.#set({
        rekeyRequired: page.rekeyRequired,
        roster: Object.freeze(
          page.devices.map((d) => ({ deviceId: d.deviceId, signingKey: d.signingKey }))
        ),
      })
      const opened = this.#opened || (await this.#open(page))
      // A staged change was published while the room opened: the page in hand predates it, so
      // the room is read again and restored with the roster Core accepted for it.
      if (opened === 'reread') continue
      if (!opened) {
        if (page.hasMore) {
          this.#cursor = page.nextAfter
          continue
        }
        this.#set({ phase: 'awaiting-welcome' })
        return false
      }
      const local = this.#snapshot.epoch
      if (local !== null) await this.#stopOnReadmission(page, local, this.#cursor)
      // Core accepted the local epoch, so its head is never below it.
      this.#maxHead = Math.max(this.#maxHead, local ?? 0)
      let reread = false
      for (const envelope of page.envelopes) {
        if (envelope.sequence <= this.#cursor) continue
        if ((await this.#ingest(envelope)) === 'reread') {
          reread = true
          break
        }
      }
      // A parked window finished our staged change: the room reopens over a fresh page, with
      // the roster Core accepted for it, from the envelope that was parked.
      if (reread) continue
      this.#cursor = Math.max(this.#cursor, page.nextAfter)
      if (!page.hasMore) {
        // A terminal page must cover the last epoch change this device confirmed; otherwise the
        // page is stale and a parked window may still be unread. A change confirmed while this
        // page was in hand gets one fresh read; a relay that is still behind stops the drain.
        if (this.#cursor < this.#mustReach) {
          if (!this.#confirmedInDrain) return false
          this.#confirmedInDrain = false
          continue
        }
        // A head older than one already seen comes from a lagging read: not the head.
        if (page.epoch < this.#maxHead) return false
        this.#set({ phase: 'ready', failure: null })
        return true
      }
    }
    // The page budget ran out before the head: the next sync continues from the cursor.
    return false
  }

  /**
   * A Welcome to this device newer than its stored room means Core admitted it again (after a
   * removal) while this browser still holds the older group: it cannot follow, and using the
   * old state would read, publish or send in a group Core no longer delivers to. Stop before
   * anything is processed, for good: the worker seals the stop with the room's checkpoint, so
   * another tab, a later poll or a restart over a page without that Welcome stops too. The
   * recovery is a new device, added by an owner.
   */
  async #stopOnReadmission(
    page: ConfidentialEnvelopePage,
    local: number,
    after: number
  ): Promise<void> {
    const welcome = page.envelopes.some(
      (e) => e.kind === 'welcome' && e.sequence > after && e.epoch > local
    )
    if (!welcome) return
    await this.#halt('re-admission-required')
  }

  /**
   * Restore from IndexedDB, else join from this device's Welcome, else finish a creation.
   * `reread`: a staged change was published (confirmed or aborted) on restore; the room is
   * closed again so it reopens over a fresh page with Core's current roster.
   */
  async #open(page: ConfidentialEnvelopePage): Promise<boolean | 'reread'> {
    await this.#honourObligation()
    const restored = await this.#call({
      op: 'restore',
      roomId: this.roomId,
      roster: this.#rosterRequest(),
    })
    if (restored.kind === 'withheld') {
      // Restore only read: the feed is checked before the withheld change is decided.
      await this.#stopOnReadmission(page, restored.epoch, this.#cursor)
      await this.#settleWithheld(restored.parked)
      this.#opened = false
      return 'reread'
    }
    if (restored.kind === 'state') {
      // Restore only reads, and a stopped room never restores. The feed is checked before a
      // staged change is published or the history shown.
      const marks = await this.#marks()
      // A sealed stop is final whatever the page shows: nothing is published or shown.
      if (marks.stop !== null) this.#stop(marks.stop)
      await this.#stopOnReadmission(page, restored.epoch, this.#cursor)
      // The confirmed-sequence watermark survives restarts in the worker's sealed marks.
      this.#mustReach = Math.max(this.#mustReach, marks.confirmed)
      this.#opened = true
      this.#set({ epoch: restored.epoch })
      if (restored.pendingCommit) {
        await this.#publish(restored.pendingCommit)
        this.#opened = false
        return 'reread'
      }
      await this.#loadHistory()
      return true
    }
    if (restored.kind !== 'refused' || restored.code !== 'absent') refusal(restored)
    // The newest Welcome on the page: a re-admission supersedes an older one.
    const welcome = page.envelopes.findLast((envelope) => envelope.kind === 'welcome')
    if (!welcome) {
      // Core created the relay for this device alone and nothing changed since: the local group
      // was never created (a lost response or a refused local step). Create it now.
      const solo =
        this.#cursor === 0 &&
        page.epoch === 0 &&
        page.devices.length === 1 &&
        page.devices[0]!.deviceId === this.deviceId &&
        page.devices[0]!.signingKey === this.#signingKey &&
        !page.envelopes.some((envelope) => envelope.kind !== 'application')
      if (!solo) return false
      const created = await this.#call({ op: 'create', roomId: this.roomId })
      if (created.kind !== 'state') refusal(created)
      this.#opened = true
      this.#set({ epoch: created.epoch })
      await this.#loadHistory()
      return true
    }
    const joined = await this.#call({
      op: 'join',
      roomId: this.roomId,
      welcome: workerEnvelope(welcome),
      // The roster Core accepted at the Welcome's epoch; the head roster only for a relay that
      // does not record it (then a Welcome older than the head cannot be checked).
      roster: this.#rosterRequest(welcome.roster),
    })
    if (joined.kind !== 'state') {
      // Core no longer has the roster of an older Welcome (it never had it for a migrated
      // epoch): no retry can bring it back.
      if (joined.kind === 'refused' && !welcome.roster && welcome.epoch < page.epoch)
        await this.#halt('catch-up-required')
      refusal(joined)
    }
    this.#opened = true
    // New devices receive no pre-admission history.
    this.#cursor = welcome.sequence
    this.#set({ epoch: joined.epoch })
    await this.#loadHistory()
    return true
  }

  /** Show what this device already received and stored, decrypted by the worker. */
  async #loadHistory(): Promise<void> {
    const reply = await this.#call({ op: 'history', roomId: this.roomId })
    if (reply.kind !== 'history') refusal(reply)
    const stored = reply.items.map((item: RoomHistoryItem): ConfidentialTimelineItem => ({
      key: `seq:${item.sequence}`,
      sequence: item.sequence,
      senderDeviceId: item.senderDeviceId,
      own: item.own,
      state: 'delivered',
      message: item.message,
    }))
    const known = new Set(stored.map((item) => item.key))
    const sequences = new Set(stored.map((item) => item.sequence))
    const kept = this.#snapshot.items.filter(
      (item) => !known.has(item.key) && (item.sequence === null || !sequences.has(item.sequence))
    )
    this.#set({ items: Object.freeze([...stored, ...kept].slice(-MAX_ITEMS)) })
  }

  /**
   * Publish a stored or fresh epoch change under its own operation ID, then confirm it at the
   * relay's sequence once Core's answer names the staged commit bytes and epoch. Otherwise
   * (no answer, a refusal, a 5xx, or an answer about other bytes) Core's durable answer about
   * the exact signed request decides: `accepted` confirms it, a recorded refusal (or a passed
   * epoch) of that commit at the staged epoch aborts it, and anything else leaves it staged
   * for the next sync, which publishes it again under the same ID.
   */
  async #publish(pending: RoomPendingCommit): Promise<void> {
    await this.#honourObligation()
    // The membership may change from here on, whatever the POST answers (a lost response can
    // still mean Core admitted the device): the verified label waits for the next verification.
    this.#reverify = true
    this.#set({ verification: Object.freeze([]) })
    const staged = commitIdentity(pending.commitRequestBody)
    let failure: unknown
    try {
      const committed = await this.#relay.commit(pending.commitRequestBody, pending.id)
      if (
        staged !== null &&
        committed.epoch === staged.epoch + 1 &&
        committed.commitSha256 === (await stagedDigest(staged))
      ) {
        this.#maxHead = Math.max(this.#maxHead, committed.epoch)
        await this.#confirm(pending, committed.commitSequence)
        return
      }
      // A success about other bytes or another epoch confirms nothing: Core's record decides.
      failure = new Stop('conflict')
    } catch (error) {
      failure = error
    }
    const decision = await this.#decide(pending)
    if (typeof decision === 'number') {
      await this.#confirm(pending, decision)
      return
    }
    if (decision !== null) {
      const aborted = await this.#call({
        op: 'abort',
        roomId: this.roomId,
        pendingCommitId: pending.id,
        roster: this.#rosterRequest(),
      })
      if (aborted.kind !== 'state') refusal(aborted)
      this.#set({ epoch: aborted.epoch })
      // A mute or lost permission: aborted (Core recorded that it never accepts these bytes);
      // the person retries once permitted, as a new change.
      throw new Stop(decision.status === 403 ? 'forbidden' : 'conflict')
    }
    // Undecided: staged for the next sync. A refusal Core has not recorded is still shown.
    if (failure instanceof Stop && failure.failure === 'conflict') throw new Stop('network')
    throw failure
  }
  /**
   * A staged change the engine withheld on restore: the roster in hand no longer authorises
   * every recipient of its epoch (a device it adds was revoked, or has not been admitted yet).
   * Core's answer about the parked record decides it before anything is published:
   * - accepted: restored again under the roster Core recorded for the epoch it produced, and
   *   confirmed at Core's sequence;
   * - refused (recorded) or superseded (the room passed its epoch): aborted under Core's roster;
   * - unknown: restored again with its own added devices only while Core still admits each of
   *   them for this room (it answers this device's claim of that device at the staged epoch),
   *   then published as any staged change. Otherwise nothing is widened or published, the change
   *   stays staged, and the attempt fails as retryable (`network`).
   * Without a parked record nothing can be decided: the room stays closed (`unauthorised`).
   */
  async #settleWithheld(parked: RoomParkedCommit | null): Promise<void> {
    await this.#honourObligation()
    if (parked === null) throw new Stop('unauthorised')
    const staged = commitIdentity(parked.commitRequestBody)
    if (staged === null) throw new Stop('unauthorised')
    this.#reverify = true
    this.#set({ verification: Object.freeze([]) })
    const pending: RoomPendingCommit = {
      id: parked.id,
      commitRequestBody: parked.commitRequestBody,
      welcome: null,
    }
    const decision = await this.#decide(pending)
    if (typeof decision === 'number') {
      const roster = await this.#recordedRoster(decision, staged.epoch + 1)
      if (roster === null) throw new Stop('not-ready')
      const restored = await this.#call({
        op: 'restore',
        roomId: this.roomId,
        roster: this.#rosterRequest(roster),
      })
      if (restored.kind !== 'state') throw new Stop('not-ready')
      if (restored.pendingCommit?.id !== parked.id) throw new Stop('conflict')
      await this.#confirm(restored.pendingCommit, decision)
      await this.#settleTargets(parked, staged.epoch)
      return
    }
    if (decision !== null) {
      const aborted = await this.#call({
        op: 'abort',
        roomId: this.roomId,
        pendingCommitId: parked.id,
        roster: this.#rosterRequest(),
      })
      if (aborted.kind !== 'state') refusal(aborted)
      this.#set({ epoch: aborted.epoch })
      await this.#settleTargets(parked, staged.epoch)
      throw new Stop(decision.status === 403 ? 'forbidden' : 'conflict')
    }
    const admitted = await this.#admittedTargets(parked, staged.epoch)
    if (admitted === null) throw new Stop('network')
    const restored = await this.#call({
      op: 'restore',
      roomId: this.roomId,
      roster: [...this.#rosterRequest(), ...admitted],
    })
    if (restored.kind !== 'state') throw new Stop('network')
    if (restored.pendingCommit?.id !== parked.id) throw new Stop('conflict')
    await this.#publish(restored.pendingCommit)
    await this.#settleTargets(parked, staged.epoch)
  }
  /** The claims a decided change used are retired, as an add retires its own. */
  async #settleTargets(parked: RoomParkedCommit, epoch: number): Promise<void> {
    for (const target of parked.targets)
      await this.#relay.settleClaim?.(target.deviceId, epoch)?.catch(() => undefined)
  }
  /** The roster Core recorded with the commit at `sequence` (of epoch `epoch`), or `null`. */
  async #recordedRoster(
    sequence: number,
    epoch: number
  ): Promise<readonly RelayRosterEntry[] | null> {
    try {
      const page = await this.#relay.list(sequence - 1)
      const envelope = page.envelopes.find((e) => e.sequence === sequence)
      if (envelope?.kind !== 'commit' || envelope.epoch !== epoch || !envelope.roster) return null
      return envelope.roster
    } catch (error) {
      if (error instanceof ApiProblem && error.status === 503)
        this.#recordUnavailable(confidentialRetryAfterS(error))
      return null
    }
  }
  /**
   * The parked change's added devices not in the roster in hand, each only while Core still
   * admits it for this room. The room must still be at the staged epoch, and Core must hold
   * this device's accepted claim of that device at that epoch (read first, without effect);
   * only then is that claim sent again, which Core answers from the claim it holds, under
   * current admission: a device no longer admitted is refused, and no other package can be
   * taken. `null` when any device is not admitted or Core gives no such answer.
   */
  async #admittedTargets(
    parked: RoomParkedCommit,
    epoch: number
  ): Promise<readonly RoomRosterEntry[] | null> {
    const missing = parked.targets.filter(
      (t) => !this.#roster.some((entry) => entry.deviceId === t.deviceId)
    )
    if (missing.length === 0 || this.#headEpoch !== epoch) return null
    const admitted: RoomRosterEntry[] = []
    for (const target of missing) {
      let held: ConfidentialOperationOutcome | null
      try {
        held = await this.#relay.claimOutcome(target.deviceId, epoch)
      } catch (error) {
        if (error instanceof ApiProblem && error.status === 503)
          this.#recordUnavailable(confidentialRetryAfterS(error))
        return null
      }
      if (
        held?.outcome !== 'accepted' ||
        held.operation !== 'claim' ||
        held.epoch !== epoch ||
        held.targetDeviceId !== target.deviceId
      )
        return null
      let claim: ConfidentialKeyPackageClaim
      try {
        claim = await this.#relay.claim(target.deviceId, epoch, () => this.#honourObligation())
      } catch (error) {
        if (storageRefusal(error) || error instanceof Stop) throw error
        if (error instanceof ApiProblem && error.status === 503)
          this.#recordUnavailable(confidentialRetryAfterS(error))
        return null
      }
      if (
        claim.deviceId !== target.deviceId ||
        claim.epoch !== epoch ||
        base64(claim.publicKey) !== base64(target.publicKey)
      )
        return null
      admitted.push({ deviceId: target.deviceId, publicKey: target.publicKey })
    }
    return admitted
  }
  /**
   * Core's answer about a staged change's signed request: its sequence (accepted with the
   * staged bytes and epoch), a refusal (recorded, or the epoch passed) of a commit at the
   * staged epoch, or `null` (undecided, unreadable, or about anything else).
   */
  async #decide(
    pending: RoomPendingCommit
  ): Promise<number | { readonly status: number | null } | null> {
    const staged = commitIdentity(pending.commitRequestBody)
    if (staged === null) return null
    let outcome: ConfidentialOperationOutcome
    try {
      outcome = await this.#relay.outcome(pending.id, pending.commitRequestBody)
    } catch (error) {
      if (error instanceof ApiProblem && error.status === 503)
        this.#recordUnavailable(confidentialRetryAfterS(error))
      return null
    }
    if (outcome.operation !== 'commit' || outcome.requestEpoch !== staged.epoch) return null
    if (outcome.outcome === 'refused' && outcome.reason === 'refused')
      return { status: outcome.status }
    // Derived, not recorded: it decides only once the room has passed the staged epoch.
    if (outcome.outcome === 'refused')
      return outcome.roomEpoch > staged.epoch ? { status: null } : null
    if (outcome.outcome !== 'accepted' || outcome.operation !== 'commit') return null
    if (outcome.epoch !== staged.epoch + 1) return null
    if (outcome.commitSha256 !== (await stagedDigest(staged))) return null
    this.#maxHead = Math.max(this.#maxHead, outcome.epoch)
    return outcome.commitSequence
  }
  async #marks(): Promise<Extract<RoomReply, { kind: 'marks' }>> {
    const marks = await this.#call({ op: 'marks', roomId: this.roomId })
    if (marks.kind !== 'marks') refusal(marks)
    return marks
  }
  async #confirm(pending: RoomPendingCommit, sequence: number): Promise<void> {
    const confirmed = await this.#call({
      op: 'confirm',
      roomId: this.roomId,
      pendingCommitId: pending.id,
      sequence,
    })
    if (confirmed.kind !== 'state') refusal(confirmed)
    this.#mustReach = Math.max(this.#mustReach, sequence)
    this.#confirmedInDrain = true
    this.#set({ epoch: confirmed.epoch })
  }
  async #ingest(envelope: RelayEnvelope): Promise<void | 'reread'> {
    // A membership change is checked against the roster Core accepted at its own epoch.
    const roster = this.#rosterRequest(envelope.roster)
    let reply = await this.#call({
      op: 'ingest',
      roomId: this.roomId,
      envelope: workerEnvelope(envelope),
      roster,
    })
    if (reply.kind === 'refused' && reply.code === 'conflict') {
      // A superseded parked window: finish our own staged change, then read again.
      const restored = await this.#call({
        op: 'restore',
        roomId: this.roomId,
        roster: this.#rosterRequest(),
      })
      if (restored.kind === 'withheld') {
        await this.#settleWithheld(restored.parked)
        this.#opened = false
        return 'reread'
      }
      if (restored.kind !== 'state') refusal(restored)
      if (restored.pendingCommit) {
        // Published (confirmed or aborted): the roster in hand predates it, so the room is
        // closed and read again rather than checked against a stale roster.
        await this.#publish(restored.pendingCommit)
        this.#opened = false
        return 'reread'
      }
      reply = await this.#call({
        op: 'ingest',
        roomId: this.roomId,
        envelope: workerEnvelope(envelope),
        roster,
      })
    }
    if (reply.kind === 'ingested') {
      const result = reply.result
      if (result.type === 'epoch') this.#set({ epoch: result.epoch })
      // A peer's opened but refused payload (malformed, or reusing a known attachment ID) was
      // consumed by the ratchet: acknowledge it so a restart does not deliver it again.
      const consumedSkip =
        result.type === 'skipped' &&
        envelope.kind === 'application' &&
        envelope.senderDeviceId !== this.deviceId
      if (result.type === 'message') {
        // The worker stored it in the encrypted room history before replying.
        this.#push({
          key: `seq:${envelope.sequence}`,
          sequence: envelope.sequence,
          senderDeviceId: result.senderDeviceId,
          own: false,
          state: 'delivered',
          message: result.message,
        })
      }
      if (result.type === 'message' || consumedSkip) {
        const acknowledged = await this.#call({
          op: 'acknowledge',
          roomId: this.roomId,
          sequence: envelope.sequence,
        })
        if (acknowledged.kind !== 'done') refusal(acknowledged)
      }
      this.#cursor = envelope.sequence
      return
    }
    if (reply.kind !== 'refused') refusal(reply)
    // Already consumed before a restart: the plaintext was delivered then.
    if (reply.code === 'replay') {
      this.#cursor = envelope.sequence
      return
    }
    if (
      envelope.kind === 'application' &&
      (reply.code === 'unauthorised' || reply.code === 'crypto' || reply.code === 'invalid-input')
    ) {
      this.#push({
        key: `seq:${envelope.sequence}`,
        sequence: envelope.sequence,
        senderDeviceId: envelope.senderDeviceId,
        own: false,
        state: 'undecryptable',
        message: null,
      })
      this.#cursor = envelope.sequence
      return
    }
    // Without Core's per-epoch roster an epoch change older than the head cannot be checked
    // against the members it really had, so this device stops for good instead of guessing.
    if (
      envelope.kind !== 'application' &&
      !envelope.roster &&
      reply.code !== 'conflict' &&
      envelope.epoch < this.#headEpoch
    )
      await this.#halt('catch-up-required')
    refusal(reply)
  }

  /** Seal the message in the worker, send it, then record it in the encrypted history. */
  send(text: string, files: readonly OutgoingFile[] = []): Promise<boolean> {
    return this.#serial(async () => {
      const key = `local:${crypto.randomUUID()}`
      this.#opUnavailable = null
      try {
        // A kept stop comes before every other answer, `not-ready` included.
        await this.#honourObligation()
        this.#ready()
        if (files.length > 0 && !this.#attachments) throw new Stop('ineligible')
        const attachments = []
        for (const file of files) {
          const sealed = await this.#call({
            op: 'seal-attachment',
            roomId: this.roomId,
            plaintext: file.bytes,
          })
          if (sealed.kind !== 'sealed-attachment') refusal(sealed)
          // An upload is a transmission sealed under the room's keys: a stop found anywhere in
          // this browser comes first.
          await this.#honourObligation()
          const attachmentRef = await this.#relay.upload(sealed.ciphertext, sealed.ciphertextSha256)
          attachments.push({
            attachmentId: sealed.attachmentId,
            attachmentRef,
            name: file.name,
            mime: file.mime,
            size: file.bytes.byteLength,
          })
        }
        const sent = await this.#call({ op: 'send', roomId: this.roomId, text, attachments })
        if (sent.kind !== 'sent') refusal(sent)
        const item = {
          key,
          sequence: null,
          senderDeviceId: this.deviceId,
          own: true,
          message: sent.message,
        } as const
        this.#push({ ...item, state: 'sending' })
        const accepted = await this.#deliver(sent.sendRequestBody)
        // The relay holds the message either way; the history keeps this device's own readable
        // copy across reloads (MLS cannot open its own messages). A refused write is shown.
        const recorded = await this.#call({
          op: 'record-sent',
          roomId: this.roomId,
          sendId: sent.sendId,
          sequence: accepted.sequence,
        }).catch(() => null)
        const unsaved = recorded?.kind !== 'done'
        this.#clearUnavailable()
        this.#push({
          ...item,
          sequence: accepted.sequence,
          state: 'delivered',
          ...(unsaved ? { unsaved } : {}),
        })
        this.#set({ failure: null })
        return true
      } catch (error) {
        const relayUnavailable = error instanceof ApiProblem && error.status === 503
        if (relayUnavailable) {
          this.#recordUnavailable(confidentialRetryAfterS(error))
        }
        const current = this.#snapshot.items.find((entry) => entry.key === key)
        if (current) this.#push({ ...current, state: 'failed' })
        this.#commitUnavailable(false)
        this.#set({
          failure: relayFailure(error),
          ...(relayUnavailable ? { verification: Object.freeze([]) } : {}),
        })
        return false
      }
    })
  }
  #ready(): void {
    if (this.#terminal !== null) throw new Stop(this.#terminal)
    if (this.#channelMismatch) throw new Stop('channel-mismatch')
    if (!this.#opened || this.#snapshot.phase !== 'ready' || !this.#channelBound)
      throw new Stop('not-ready')
    if (this.#snapshot.rekeyRequired) throw new Stop('rekey-required')
  }
  async #deliver(body: Uint8Array): Promise<ConfidentialEnvelopeAccepted> {
    // One retained idempotency key: a lost response never sends the ciphertext twice.
    const idempotencyKey = crypto.randomUUID()
    let last: unknown
    for (let attempt = 0; attempt < SEND_ATTEMPTS; attempt++) {
      // Checked before every attempt: a stop found while the last one failed sends nothing.
      await this.#honourObligation()
      try {
        return await this.#relay.send(body, idempotencyKey)
      } catch (error) {
        last = error
        if (error instanceof Stop) throw error
        if (error instanceof ApiProblem && (error.status === 503 || error.status < 500)) break
      }
    }
    throw last
  }

  /** Owner/admin: add one admitted device. Drains the feed through its head first. */
  addDevice(targetDeviceId: string): Promise<boolean> {
    return this.#serial(async () => {
      let claimed: number | null = null
      if (this.#refuseHalted()) return false
      this.#opUnavailable = null
      try {
        let epoch: number
        let claim: ConfidentialKeyPackageClaim | 'gone'
        /**
         * Epochs whose slot Core reported spent (its typed 410): this device's accepted claim
         * whose package is gone, or another claimant's expired one. A second spent slot in one
         * add ends it in `conflict`, wherever the head has moved since.
         */
        const spent = new Set<number>()
        let rotated = false
        // Before the feed is read: a kept stop reads, claims and publishes nothing.
        await this.#honourObligation()
        for (let attempt = 0; ; attempt++) {
          if (attempt > 3) throw new Stop('conflict')
          if (!(await this.#catchUp())) throw new Stop('not-ready')
          this.#ready()
          const head = this.#snapshot.epoch
          // The local group must be at the relay's head epoch (every confirmed change consumed).
          if (head === null || head !== this.#headEpoch) throw new Stop('not-ready')
          if (this.#roster.some((entry) => entry.deviceId === targetDeviceId))
            throw new Stop('conflict')
          if (spent.has(head)) {
            // Core holds the spent claim's slot for this epoch under any key: move the room on
            // with a self-update (this roster, no add), then claim at the next epoch. An add
            // built from the spent package can no longer pass Core's epoch check. Once only.
            if (rotated) throw new Stop('conflict')
            rotated = true
            await this.#rotate()
            continue
          }
          epoch = head
          claim = await this.#claim(targetDeviceId, epoch)
          if (claim !== 'gone') break
          // The slot at this epoch is spent (410): its key is settled.
          spent.add(epoch)
          if (spent.size > 1) throw new Stop('conflict')
        }
        claimed = epoch
        if (claim.deviceId !== targetDeviceId || claim.epoch !== epoch) throw new Stop('conflict')
        const added = { deviceId: claim.deviceId, publicKey: claim.publicKey }
        const staged = await this.#call({
          op: 'add',
          roomId: this.roomId,
          peers: [{ ...added, keyPackage: claim.keyPackage }],
          roster: [...this.#rosterRequest(), added],
        })
        if (staged.kind !== 'state' || !staged.pendingCommit) refusal(staged)
        await this.#publish(staged.pendingCommit)
        await this.#relay.settleClaim?.(targetDeviceId, epoch)
        // Core now delivers to the new device: show it, unverified, before the next read.
        const signingKey = base64(claim.publicKey)
        this.#roster = [...this.#roster, { ...added, signingKey }]
        this.#set({
          roster: Object.freeze([
            ...this.#snapshot.roster,
            { deviceId: added.deviceId, signingKey },
          ]),
          verification: Object.freeze([]),
        })
        await this.#drain()
        this.#clearUnavailable()
        await this.#verify()
        if (this.#channelMismatch || this.#terminal !== null) return false
        this.#set({ failure: null })
        return true
      } catch (error) {
        const relayUnavailable =
          this.#opUnavailable !== null || (error instanceof ApiProblem && error.status === 503)
        if (error instanceof ApiProblem && error.status === 503)
          this.#recordUnavailable(confidentialRetryAfterS(error))
        const failure = relayFailure(error)
        // Only a decided refusal (a mismatched claim, or a change aborted on Core's record)
        // retires the claim key; an uncertain commit answer leaves the change staged and keeps it.
        if (
          error instanceof Stop &&
          (error.failure === 'conflict' || error.failure === 'forbidden') &&
          claimed !== null
        )
          await this.#relay.settleClaim?.(targetDeviceId, claimed)?.catch(() => undefined)
        // A lost commit response stays staged: the next sync restores and publishes or aborts.
        this.#opened = false
        this.#set({
          failure,
          ...(relayUnavailable ? { verification: Object.freeze([]) } : {}),
        })
        return false
      } finally {
        this.#commitUnavailable(false)
      }
    })
  }

  /**
   * Claim the target's KeyPackage under the operation key the adapter retains. A final answer
   * retires that key, so the next attempt is a new request: 410 (accepted, package gone), 404
   * (the target is no longer active or has no package: the add stops), or Core's recorded
   * refusal of this claim (or the room passed its epoch). Any other failure keeps the key, so
   * Core answers the claim it may hold again. A retired key is never read or used again.
   */
  async #claim(
    targetDeviceId: string,
    epoch: number
  ): Promise<ConfidentialKeyPackageClaim | 'gone'> {
    await this.#honourObligation()
    try {
      // The adapter checks again once it holds the claim slot and signed the request, right
      // before it sends: a stop found during either wait sends nothing.
      return await this.#relay.claim(targetDeviceId, epoch, () => this.#honourObligation())
    } catch (error) {
      if (storageRefusal(error) || error instanceof Stop) throw error
      // Core's typed answer that the slot at this epoch is spent: its own claim, accepted but
      // whose package is gone (the room passed its epoch, or the bytes expired), or another
      // claimant's expired one. Never refused. The key is settled; the caller moves the room
      // on and claims again under a new one. Any other 410 (an edge's) decides nothing.
      if (
        error instanceof ApiProblem &&
        error.status === 410 &&
        error.type === 'https://kodera.io/problems/package-unavailable'
      ) {
        await this.#relay.settleClaim?.(targetDeviceId, epoch)
        return 'gone'
      }
      // Final: the target is no longer active (a claim Core accepted included) or has no
      // package. Core answers this device's claim at this epoch under any key, so retiring the
      // key loses nothing; the add stops instead of retrying as if the relay were unreachable.
      // Only Core's registered `not-found` counts: an edge's 404 decides nothing.
      if (
        error instanceof ApiProblem &&
        error.status === 404 &&
        error.type === 'https://kodera.io/problems/not-found'
      ) {
        await this.#relay.settleClaim?.(targetDeviceId, epoch)
        throw new Stop('device-unavailable')
      }
      const outcome = await this.#relay.claimOutcome(targetDeviceId, epoch).catch((err) => {
        if (err instanceof ApiProblem && err.status === 503)
          this.#recordUnavailable(confidentialRetryAfterS(err))
        return null
      })
      if (
        outcome?.outcome === 'refused' &&
        outcome.operation === 'claim' &&
        outcome.requestEpoch === epoch &&
        (outcome.reason === 'refused' || outcome.roomEpoch > epoch)
      )
        await this.#relay.settleClaim?.(targetDeviceId, epoch)
      throw error
    }
  }
  /** Publish a self-update commit (this roster, no add) so the room moves to the next epoch. */
  async #rotate(): Promise<void> {
    const staged = await this.#call({
      op: 'rotate',
      roomId: this.roomId,
      roster: this.#rosterRequest(),
    })
    if (staged.kind !== 'state' || !staged.pendingCommit) refusal(staged)
    await this.#publish(staged.pendingCommit)
  }

  /** Download the ciphertext and open it in the worker with the descriptor it retained. */
  openAttachment(
    attachmentId: string,
    attachmentRef: string,
    size: number
  ): Promise<Uint8Array<ArrayBuffer>> {
    return this.#serial(async () => {
      if (this.#terminal !== null) throw new Stop(this.#terminal)
      if (!this.#attachments) throw new Stop('ineligible')
      const ciphertext = await this.#relay.download(attachmentRef, size + 16)
      const opened = await this.#call({
        op: 'open-attachment',
        roomId: this.roomId,
        attachmentId,
        ciphertext,
      })
      if (opened.kind !== 'attachment') refusal(opened)
      return opened.plaintext
    })
  }

  /** Re-run discovery and local cross-signing verification. */
  refreshVerification(): Promise<void> {
    return this.#serial(async () => {
      if (this.#refuseHalted()) return
      this.#opUnavailable = null
      try {
        await this.#verify(true)
      } finally {
        this.#commitUnavailable(false)
      }
    })
  }
  /**
   * Pin `deviceId`'s current master key after a person compared its security code over a
   * trusted channel. Only a locally verified bundle for the device's roster key can be pinned.
   */
  trustDevice(deviceId: string): boolean {
    if (this.#terminal !== null || deviceId === this.deviceId) return false
    const device = this.#snapshot.verification.find((entry) => entry.deviceId === deviceId)
    const member = this.#snapshot.roster.find((entry) => entry.deviceId === deviceId)
    if (
      device?.state !== 'signed' ||
      device.masterKey === null ||
      member === undefined ||
      device.signingKey !== member.signingKey
    )
      return false
    this.#trust.pin(deviceId, device.masterKey)
    this.#set({ trusted: this.#trust.read() })
    return true
  }
  async #verify(manual = false): Promise<boolean> {
    if (this.#channelMismatch) return false
    if (
      !manual &&
      this.#channelBound &&
      (this.#verifyHalted || Date.now() < this.#verifyBackoffUntil)
    )
      return false
    let verified: Awaited<ReturnType<ConfidentialRoomRelay['verify']>>
    try {
      verified = await this.#relay.verify()
    } catch (error) {
      if (error instanceof ApiProblem && error.status === 503) {
        if (this.#channelBound) {
          if (!this.#verifyHalted) {
            if (!manual) this.#verifyUnavailableStreak += 1
            else this.#verifyUnavailableStreak = Math.max(1, this.#verifyUnavailableStreak)
            const streak = this.#verifyUnavailableStreak
            const retryAfterS = confidentialRetryAfterS(error)
            const retryAfterMs = retryAfterS === undefined ? undefined : retryAfterS * 1_000
            if (
              retryAfterMs === undefined ||
              (!manual && this.#verifyUnavailableStreak > 3) ||
              !Number.isFinite(retryAfterMs) ||
              retryAfterMs < 0 ||
              retryAfterMs > 3_600_000
            ) {
              this.#verifyHalted = true
            } else {
              const backoff = Math.min(300_000, 30_000 * 2 ** (streak - 1))
              this.#verifyBackoffUntil = Math.max(
                this.#verifyBackoffUntil,
                Date.now() + Math.max(retryAfterMs, backoff)
              )
            }
          }
        } else {
          this.#recordUnavailable(confidentialRetryAfterS(error))
        }
      }
      this.#set({ verification: Object.freeze([]) })
      return false
    }
    this.#verifyBackoffUntil = 0
    this.#verifyUnavailableStreak = 0
    this.#verifyHalted = false
    if (verified.channelId !== this.channelId || verified.roomId !== this.roomId) {
      // Core binds this relay to another channel: never read, show or send there.
      this.#channelMismatch = true
      this.#channelBound = false
      this.#opened = false
      this.#set({
        phase: 'error',
        failure: 'channel-mismatch',
        verification: Object.freeze([]),
        items: Object.freeze([]),
      })
      return false
    }
    this.#channelBound = true
    this.#reverify = false
    this.#set({
      verification: this.#syncPollingSuspended()
        ? Object.freeze([])
        : Object.freeze([...verified.devices]),
      trusted: this.#trust.read(),
    })
    return true
  }

  close(): void {
    if (this.#closed) return
    void this.#serial(async () => {
      try {
        await this.#port({ op: 'close', roomId: this.roomId })
      } catch {
        /* The worker may already be gone. */
      }
    })
    this.#closed = true
    this.#listeners.clear()
  }
}
