// Page-side orchestration of one confidential room. It never holds keys: every cryptographic
// step is a `RoomPort` request to the device worker, and every relay step is public HTTP.
//
// 9A host contracts honoured here (see `room-messaging.spec.md`):
// 1. The ordered feed is drained through the head before any local epoch change (`addDevice`
//    refuses unless the drain reached the head).
// 2. A stored epoch change is published only from `pendingCommit()` after a restore (the
//    worker returns it in the restore reply); never from IndexedDB `pendingSends`.
// 3. A withheld or refused epoch change (`UnauthorisedDevice`, relay 409) is aborted by ID.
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
  RoomEnvelope,
  RoomHistoryItem,
  RoomMessage,
  RoomPendingCommit,
  RoomReply,
  RoomRequest,
  RoomRosterEntry,
} from './confidential-room-protocol'
import {
  base64,
  type ConfidentialEnvelopeAccepted,
  type ConfidentialEnvelopePage,
  type ConfidentialEpochCommitted,
  type ConfidentialKeyPackageClaim,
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
  /** The claim for this target and epoch was used or refused: forget its operation key. */
  settleClaim?(targetDeviceId: string, epoch: number): void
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
  RoomCode | 'network' | 'rekey-required' | 'not-ready' | 'channel-mismatch' | 'catch-up-required'
export interface ConfidentialTimelineItem {
  readonly key: string
  readonly sequence: number | null
  readonly senderDeviceId: string
  readonly own: boolean
  readonly state: 'sending' | 'delivered' | 'failed' | 'undecryptable'
  readonly message: RoomMessage | null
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

class Stop extends Error {
  constructor(readonly failure: ConfidentialRoomFailure) {
    super(failure)
    this.name = 'ConfidentialRoomStop'
  }
}
function refusal(reply: RoomReply): never {
  throw new Stop(reply.kind === 'refused' ? reply.code : 'invalid-input')
}
function relayFailure(error: unknown): ConfidentialRoomFailure {
  if (error instanceof Stop) return error.failure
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
  #roster: readonly (RoomRosterEntry & { readonly signingKey: string })[] = []
  #closed = false
  /** Core's discovery named this relay's room and channel (required before any read or send). */
  #channelBound = false
  #channelMismatch = false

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
  }) {
    this.roomId = options.roomId
    this.deviceId = options.deviceId
    this.channelId = options.channelId
    this.#signingKey = options.signingKey
    this.#port = options.port
    this.#relay = options.relay
    this.#trust = options.trust ?? memoryTrust()
    this.#attachments = options.attachments ?? false
    this.#snapshot = Object.freeze({ ...EMPTY, trusted: this.#trust.read() })
  }

  get attachmentsEnabled(): boolean {
    return this.#attachments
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
  #rosterRequest(): readonly RoomRosterEntry[] {
    return this.#roster.map((entry) => ({ deviceId: entry.deviceId, publicKey: entry.publicKey }))
  }

  /** Bind the relay to this channel, then drain the ordered feed, opening or joining first. */
  sync(): Promise<ConfidentialRoomSnapshot> {
    return this.#serial(async () => {
      if (this.#channelMismatch) return this.#snapshot
      try {
        await this.#catchUp()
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
    for (let pages = 0; pages < MAX_PAGES; pages++) {
      const page = await this.#relay.list(this.#cursor)
      if (page.roomId !== this.roomId) throw new Stop('channel-mismatch')
      this.#roster = page.devices
      this.#headEpoch = page.epoch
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
      for (const envelope of page.envelopes) {
        if (envelope.sequence <= this.#cursor) continue
        await this.#ingest(envelope)
      }
      this.#cursor = Math.max(this.#cursor, page.nextAfter)
      if (!page.hasMore) {
        this.#set({ phase: 'ready', failure: null })
        return true
      }
    }
    // The page budget ran out before the head: the next sync continues from the cursor.
    return false
  }

  /** Restore from IndexedDB, else join from this device's Welcome, else finish a creation. */
  async #open(page: ConfidentialEnvelopePage): Promise<boolean> {
    const restored = await this.#call({
      op: 'restore',
      roomId: this.roomId,
      roster: this.#rosterRequest(),
    })
    if (restored.kind === 'state') {
      this.#opened = true
      this.#set({ epoch: restored.epoch })
      if (restored.pendingCommit) await this.#publish(restored.pendingCommit)
      await this.#loadHistory()
      return true
    }
    if (restored.kind !== 'refused' || restored.code !== 'absent') refusal(restored)
    const welcome = page.envelopes.find((envelope) => envelope.kind === 'welcome')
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
      welcome,
      roster: this.#rosterRequest(),
    })
    if (joined.kind !== 'state') {
      // Core serves only the current roster; a Welcome older than the head cannot be checked.
      if (joined.kind === 'refused' && welcome.epoch < page.epoch)
        throw new Stop('catch-up-required')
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

  /** Publish a stored or fresh epoch change, then confirm it at the relay's sequence. */
  async #publish(pending: RoomPendingCommit): Promise<void> {
    let committed: ConfidentialEpochCommitted
    try {
      // The pending commit ID is the retained operation ID: retries are idempotent.
      committed = await this.#relay.commit(pending.commitRequestBody, pending.id)
    } catch (error) {
      if (error instanceof ApiProblem && error.status === 409) {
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
      throw error
    }
    const confirmed = await this.#call({
      op: 'confirm',
      roomId: this.roomId,
      pendingCommitId: pending.id,
      sequence: committed.commitSequence,
    })
    if (confirmed.kind !== 'state') refusal(confirmed)
    this.#set({ epoch: confirmed.epoch })
  }

  async #ingest(envelope: RoomEnvelope): Promise<void> {
    let reply = await this.#call({
      op: 'ingest',
      roomId: this.roomId,
      envelope,
      roster: this.#rosterRequest(),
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
        envelope,
        roster: this.#rosterRequest(),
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
    // Core serves only the current roster; an epoch change older than the head cannot be
    // checked against the members it really had, so this device stops instead of guessing.
    if (
      envelope.kind !== 'application' &&
      reply.code !== 'conflict' &&
      envelope.epoch < this.#headEpoch
    )
      throw new Stop('catch-up-required')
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
        this.#push({ ...item, sequence: accepted.sequence, state: 'delivered' })
        // Best effort: the relay holds the message either way; this keeps it across restarts.
        await this.#call({
          op: 'record-sent',
          roomId: this.roomId,
          sendId: sent.sendId,
          sequence: accepted.sequence,
        }).catch(() => undefined)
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
      try {
        if (!(await this.#catchUp())) throw new Stop('not-ready')
        this.#ready()
        const epoch = this.#snapshot.epoch
        if (epoch === null) throw new Stop('not-ready')
        if (this.#roster.some((entry) => entry.deviceId === targetDeviceId))
          throw new Stop('conflict')
        const claim = await this.#relay.claim(targetDeviceId, epoch)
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
        this.#relay.settleClaim?.(targetDeviceId, epoch)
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
        if (failure === 'conflict' && claimed !== null)
          this.#relay.settleClaim?.(targetDeviceId, claimed)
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
