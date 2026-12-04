// Page-side orchestration of one confidential room. It never holds keys: every cryptographic
// step is a `RoomPort` request to the device worker, and every relay step is public HTTP.
//
// 9A host contracts honoured here (see `room-messaging.spec.md`):
// 1. The ordered feed is drained through the head before any local epoch change (`addDevice`
//    refuses unless the drain reached the head).
// 2. A stored epoch change is published only from `pendingCommit()` after a restore (the
//    worker returns it in the restore reply); never from IndexedDB `pendingSends`.
// 3. A refused epoch change is aborted by ID, but only on positive evidence that Core did not
//    accept it: Core replayed a stored refusal for its operation ID (so no copy of it can still
//    be accepted), and the feed has another commit for its epoch, or a complete read shows
//    Core's head still at its epoch and no older than any head this device has seen.
// 4. Reads refused with `Conflict` during a superseded window wait for confirm/abort, then retry.
// 5. Deliveries are acknowledged only after the worker wrote them to the room's encrypted
//    history (durable handoff) and the page state holds them.
//
// The read cursor advances only past an envelope that was fully handled, so a refused or
// interrupted step is read again on the next drain. Any failure closes the local handle: the
// next sync restores from IndexedDB and publishes or aborts a staged change first.
import { ApiProblem } from '../../api/client'
import type {
  RoomCode,
  RoomHistoryItem,
  RoomMessage,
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
  type RelayEnvelope,
  type RelayRosterEntry,
} from './confidential-room-http'
import {
  classifyConfidentialSession,
  type ConfidentialBoundary,
  type ConfidentialSessionEvidence,
} from './room-boundary'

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
   * Signs `claim-key-package` with this device and claims the target's package. The adapter
   * retains one operation key per room, target and epoch, so a lost response replays.
   */
  claim(targetDeviceId: string, epoch: number): Promise<ConfidentialKeyPackageClaim>
  /**
   * The claim for this target and epoch was used or refused: forget its operation key, unless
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
/** Master keys a person pinned on this browser after comparing security codes. */
export interface ConfidentialTrustStore {
  read(): ReadonlyMap<string, string>
  pin(deviceId: string, masterKey: string): void
}

export type ConfidentialRoomFailure =
  | RoomCode
  | 'network'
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
/** Reconciliation persists how far it searched every this many pages (and when it stops). */
const PROGRESS_EVERY = 16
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

class Stop extends Error {
  constructor(readonly failure: ConfidentialRoomFailure) {
    super(failure)
    this.name = 'ConfidentialRoomStop'
  }
}
function refusal(reply: RoomReply): never {
  throw new Stop(reply.kind === 'refused' ? reply.code : 'invalid-input')
}
const IN_FLIGHT = 'https://kodera.io/problems/idempotency-key-in-flight'
/** A 4xx refusal that may be Core's stored answer to this operation key (worth asking again). */
function refusal4xx(error: unknown): error is ApiProblem {
  return (
    error instanceof ApiProblem &&
    error.status >= 400 &&
    error.status < 500 &&
    error.status !== 408 &&
    error.status !== 429 &&
    error.type !== IN_FLIGHT
  )
}
/**
 * A definitive refusal: Core replayed (`Idempotency-Replayed: true`) the refusal it stored for
 * this operation key, so the key's one execution was refused and no copy of it can still be
 * accepted. Core authenticates and authorises before its idempotency store, so a first-hand
 * 401, 403 or 404 (or an edge's answer) may precede an earlier request still running: it
 * decides nothing, and neither does a network error, 5xx, 408, 429 or an in-flight 409.
 */
function definitive(error: unknown): error is ApiProblem {
  return refusal4xx(error) && error.replayed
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
function relayFailure(error: unknown): ConfidentialRoomFailure {
  if (error instanceof Stop) return error.failure
  if (storageRefusal(error)) return 'storage'
  if (error instanceof ApiProblem) return error.status === 409 ? 'conflict' : 'network'
  return 'network'
}
function memoryTrust(): ConfidentialTrustStore {
  const pins = new Map<string, string>()
  return { read: () => new Map(pins), pin: (deviceId, key) => void pins.set(deviceId, key) }
}

export class ConfidentialRoomController {
  readonly roomId: string
  readonly deviceId: string
  readonly channelId: string
  readonly #signingKey: string
  readonly #port: RoomPort
  readonly #relay: ConfidentialRoomRelay
  readonly #trust: ConfidentialTrustStore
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
    /** Sealed files. Off until the worker reads `File` bytes and applies the file preflight. */
    attachments?: boolean
    /** Feed pages one drain or reconciliation reads before it yields (lower only in tests). */
    pageBudget?: number
  }) {
    this.roomId = options.roomId
    this.deviceId = options.deviceId
    this.channelId = options.channelId
    this.#signingKey = options.signingKey
    this.#port = options.port
    this.#relay = options.relay
    this.#trust = options.trust ?? memoryTrust()
    this.#attachments = options.attachments ?? false
    this.#pageBudget = options.pageBudget ?? MAX_PAGES
    this.#snapshot = Object.freeze({ ...EMPTY, trusted: this.#trust.read() })
  }

  get attachmentsEnabled(): boolean {
    return this.#attachments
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
  #stop(failure: ConfidentialRoomTerminal): never {
    this.#terminal = failure
    throw new Stop(failure)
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
      devices: next.verification,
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
    return reply
  }
  #rosterRequest(roster: readonly RelayRosterEntry[] = this.#roster): readonly RoomRosterEntry[] {
    return roster.map((entry) => ({ deviceId: entry.deviceId, publicKey: entry.publicKey }))
  }

  /** Bind the relay to this channel, then drain the ordered feed, opening or joining first. */
  sync(): Promise<ConfidentialRoomSnapshot> {
    return this.#serial(async () => {
      if (this.#channelMismatch || this.#refuseHalted()) return this.#snapshot
      try {
        const bound = this.#channelBound
        await this.#catchUp()
        // Every poll re-reads discovery: a replaced bundle (new master key, same signing key)
        // or a roster change invalidates the verified label without waiting for a reopen.
        if (bound || this.#reverify) await this.#verify()
      } catch (error) {
        // The next sync restores from IndexedDB: a staged change is published or aborted first.
        this.#opened = false
        this.#set({ phase: 'error', failure: relayFailure(error) })
      }
      return this.#snapshot
    })
  }

  /** `true` only when the drain consumed the feed through the relay's head. */
  async #catchUp(): Promise<boolean> {
    if (this.#channelMismatch) throw new Stop('channel-mismatch')
    // Nothing from the relay is read, opened or shown before Core binds it to this channel.
    if (!this.#channelBound && !(await this.#verify()))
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
      if (!this.#opened && !(await this.#open(page))) {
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
      for (const envelope of page.envelopes) {
        if (envelope.sequence <= this.#cursor) continue
        await this.#ingest(envelope)
      }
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
   * anything is processed, for good: the stop is sealed in the room's marks, so a later poll
   * or a restart that reads a page without that Welcome stops too. The recovery is a new
   * device, added by an owner.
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
    this.#terminal = 're-admission-required'
    // Best effort: this controller already refuses every later step without it.
    await this.#call({ op: 'halt', roomId: this.roomId }).catch(() => null)
    this.#stop('re-admission-required')
  }

  /** Restore from IndexedDB, else join from this device's Welcome, else finish a creation. */
  async #open(page: ConfidentialEnvelopePage): Promise<boolean> {
    const restored = await this.#call({
      op: 'restore',
      roomId: this.roomId,
      roster: this.#rosterRequest(),
    })
    if (restored.kind === 'state') {
      // Restore only reads: the stored room is checked against its sealed marks (bound to the
      // checkpoint) and the feed before its staged change is reconciled, published or its
      // history shown.
      const marks = await this.#marks()
      if (marks.readmitted) this.#stop('re-admission-required')
      await this.#stopOnReadmission(page, restored.epoch, this.#cursor)
      // The confirmed-sequence watermark survives restarts in the worker's sealed marks.
      this.#mustReach = Math.max(this.#mustReach, marks.confirmed)
      this.#opened = true
      this.#set({ epoch: restored.epoch })
      if (restored.pendingCommit) await this.#publish(restored.pendingCommit)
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
        this.#stop('catch-up-required')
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
   * One idempotent request whose refusal must be Core's stored answer before it counts. A 4xx
   * that is not a replay may come from authentication or authorisation, which Core runs before
   * its idempotency store: the same key is asked once more, and only a replayed refusal is
   * returned as `refused`. Anything uncertain is thrown and decides nothing.
   */
  async #ask<T>(request: () => Promise<T>): Promise<{ ok: T } | { refused: ApiProblem }> {
    try {
      return { ok: await request() }
    } catch (error) {
      if (definitive(error)) return { refused: error }
      if (!refusal4xx(error)) throw error
    }
    try {
      return { ok: await request() }
    } catch (again) {
      if (definitive(again)) return { refused: again }
      throw again
    }
  }

  /**
   * Publish a stored or fresh epoch change under its own operation ID, then confirm it at the
   * relay's sequence. Core's answer to that ID is the evidence: an uncertain answer (a lost
   * response, `idempotency-key-in-flight`, a refusal Core did not replay, a 5xx) leaves the
   * change staged for the next sync. Only after Core replayed a stored refusal for that ID does
   * the ordered feed decide, and the change is aborted only on positive evidence that Core did
   * not accept it.
   */
  async #publish(pending: RoomPendingCommit): Promise<void> {
    // The membership may change from here on, whatever the POST answers (a lost response can
    // still mean Core admitted the device): the verified label waits for the next verification.
    this.#reverify = true
    this.#set({ verification: Object.freeze([]) })
    // Core may still accept it (or did, and the answer was lost): an uncertain answer throws.
    const asked = await this.#ask(() => this.#relay.commit(pending.commitRequestBody, pending.id))
    if ('ok' in asked) {
      this.#maxHead = Math.max(this.#maxHead, asked.ok.epoch)
      await this.#confirm(pending, asked.ok.commitSequence)
      return
    }
    // Core refused this operation. Past Core's replay window an accepted commit also answers
    // 409 (its epoch check runs first), so the ordered feed decides.
    const outcome = await this.#reconcile(pending)
    if (outcome.kind === 'accepted') {
      await this.#confirm(pending, outcome.sequence)
      return
    }
    if (outcome.kind === 'undecided') throw new Stop('not-ready')
    const aborted = await this.#call({
      op: 'abort',
      roomId: this.roomId,
      pendingCommitId: pending.id,
      roster: this.#rosterRequest(),
    })
    if (aborted.kind !== 'state') refusal(aborted)
    this.#set({ epoch: aborted.epoch })
    throw new Stop('conflict')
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
  /**
   * What the ordered feed says about a staged change for epoch E -> E+1:
   * - `accepted`: this device's own commit with exactly the staged bytes is Core's E+1 commit;
   * - `superseded`: Core accepted another commit for E+1, so this one can never be accepted;
   * - `absent`: the feed was read to its end and Core's head epoch is still E, and no head
   *   past E was ever seen (a lagging read reporting an older head proves nothing);
   * - `undecided`: anything else (page budget spent, or a head past E with no E+1 commit seen).
   * Progress and the highest head seen are sealed in the worker's marks, so a long feed is
   * searched across retries and a restart never trusts a head older than one already seen.
   */
  async #reconcile(
    pending: RoomPendingCommit
  ): Promise<
    { kind: 'accepted'; sequence: number } | { kind: 'superseded' | 'absent' | 'undecided' }
  > {
    const staged = commitIdentity(pending.commitRequestBody)
    if (staged === null) return { kind: 'undecided' }
    const marks = await this.#marks()
    const saved = marks.reconcile
    this.#maxHead = Math.max(this.#maxHead, marks.head)
    let after = Math.max(this.#cursor, saved?.pendingCommitId === pending.id ? saved.after : 0)
    const progress = async () => {
      const done = await this.#call({
        op: 'reconcile-progress',
        roomId: this.roomId,
        pendingCommitId: pending.id,
        after,
        head: this.#maxHead,
      })
      if (done.kind !== 'done') refusal(done)
    }
    for (let pages = 0; pages < this.#pageBudget; pages++) {
      const page = await this.#relay.list(after)
      if (page.roomId !== this.roomId) throw new Stop('channel-mismatch')
      const seen = this.#maxHead
      this.#maxHead = Math.max(this.#maxHead, page.epoch)
      for (const envelope of page.envelopes) {
        if (envelope.kind !== 'commit' || envelope.epoch !== staged.epoch + 1) continue
        return envelope.senderDeviceId === this.deviceId &&
          base64(envelope.ciphertext) === staged.ciphertext
          ? { kind: 'accepted', sequence: envelope.sequence }
          : { kind: 'superseded' }
      }
      if (!page.hasMore) {
        if (page.epoch === staged.epoch && seen <= staged.epoch) return { kind: 'absent' }
        // A head past E (now or seen before) means an E+1 commit this read did not reach.
        await progress()
        return { kind: 'undecided' }
      }
      after = page.nextAfter
      if (pages % PROGRESS_EVERY === PROGRESS_EVERY - 1) await progress()
    }
    // Undecided within the page budget: keep the search position for the next sync.
    await progress()
    return { kind: 'undecided' }
  }

  async #ingest(envelope: RelayEnvelope): Promise<void> {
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
      if (restored.kind !== 'state') refusal(restored)
      if (restored.pendingCommit) await this.#publish(restored.pendingCommit)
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
      this.#stop('catch-up-required')
    refusal(reply)
  }

  /** Seal the message in the worker, send it, then record it in the encrypted history. */
  send(text: string, files: readonly OutgoingFile[] = []): Promise<boolean> {
    return this.#serial(async () => {
      const key = `local:${crypto.randomUUID()}`
      try {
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
        this.#push({
          ...item,
          sequence: accepted.sequence,
          state: 'delivered',
          ...(unsaved ? { unsaved } : {}),
        })
        this.#set({ failure: null })
        return true
      } catch (error) {
        const current = this.#snapshot.items.find((entry) => entry.key === key)
        if (current) this.#push({ ...current, state: 'failed' })
        this.#set({ failure: relayFailure(error) })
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
      try {
        return await this.#relay.send(body, idempotencyKey)
      } catch (error) {
        last = error
        if (error instanceof ApiProblem && error.status < 500 && error.status !== 429) break
      }
    }
    throw last
  }

  /** Owner/admin: add one admitted device. Drains the feed through its head first. */
  addDevice(targetDeviceId: string): Promise<boolean> {
    return this.#serial(async () => {
      let claimed: number | null = null
      if (this.#refuseHalted()) return false
      try {
        if (!(await this.#catchUp())) throw new Stop('not-ready')
        this.#ready()
        const epoch = this.#snapshot.epoch
        // The local group must be at the relay's head epoch (every confirmed change consumed).
        if (epoch === null || epoch !== this.#headEpoch) throw new Stop('not-ready')
        if (this.#roster.some((entry) => entry.deviceId === targetDeviceId))
          throw new Stop('conflict')
        // Only Core's replayed refusal (no package yet, refused) retires the operation key so
        // the next attempt is a new request; an uncertain outcome (a refusal Core made before
        // its idempotency store included) keeps it so Core replays the claim it may hold.
        const asked = await this.#ask(() => this.#relay.claim(targetDeviceId, epoch))
        if ('refused' in asked) {
          await this.#relay.settleClaim?.(targetDeviceId, epoch)
          throw asked.refused
        }
        const claim: ConfidentialKeyPackageClaim = asked.ok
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
        await this.#verify()
        return true
      } catch (error) {
        const failure = relayFailure(error)
        // Only a decided conflict (a mismatched claim, or a change aborted on evidence) retires
        // the claim key; an uncertain commit answer leaves the change staged and keeps it.
        if (error instanceof Stop && error.failure === 'conflict' && claimed !== null)
          await this.#relay.settleClaim?.(targetDeviceId, claimed)?.catch(() => undefined)
        // A lost commit response stays staged: the next sync restores and publishes or aborts.
        this.#opened = false
        this.#set({ failure })
        return false
      }
    })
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
      await this.#verify()
    })
  }
  /**
   * Pin `deviceId`'s current master key after a person compared its security code over a
   * trusted channel. Only a locally verified bundle for the device's roster key can be pinned.
   */
  trustDevice(deviceId: string): boolean {
    if (deviceId === this.deviceId) return false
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
  async #verify(): Promise<boolean> {
    if (this.#channelMismatch) return false
    let verified: Awaited<ReturnType<ConfidentialRoomRelay['verify']>>
    try {
      verified = await this.#relay.verify()
    } catch {
      this.#set({ verification: Object.freeze([]) })
      return false
    }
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
    this.#set({ verification: Object.freeze([...verified.devices]), trusted: this.#trust.read() })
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
