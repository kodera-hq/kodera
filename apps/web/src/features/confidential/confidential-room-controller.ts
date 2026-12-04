// Page-side orchestration of one confidential room. It never holds keys: every cryptographic
// step is a `RoomPort` request to the device worker, and every relay step is public HTTP.
//
// 9A host contracts honoured here (see `room-messaging.spec.md`):
// 1. The ordered feed is drained through the head before any local epoch change (`addDevice`).
// 2. A stored epoch change is published only from `pendingCommit()` after a restore (the
//    worker returns it in the restore reply); never from IndexedDB `pendingSends`.
// 3. A withheld or refused epoch change (`UnauthorisedDevice`, relay 409) is aborted by ID.
// 4. Reads refused with `Conflict` during a superseded window wait for confirm/abort, then retry.
// 5. Deliveries are acknowledged only after the plaintext reached the page state.
import { ApiProblem } from '../../api/client'
import type {
  RoomCode,
  RoomEnvelope,
  RoomMessage,
  RoomPendingCommit,
  RoomReply,
  RoomRequest,
  RoomRosterEntry,
} from './confidential-room-protocol'
import type {
  ConfidentialEnvelopeAccepted,
  ConfidentialEnvelopePage,
  ConfidentialEpochCommitted,
  ConfidentialKeyPackageClaim,
} from './confidential-room-http'
import {
  classifyConfidentialSession,
  type ConfidentialBoundary,
  type ConfidentialSessionEvidence,
} from './room-boundary'

/** One worker round trip. Throws only when the worker itself failed (not a room refusal). */
export type RoomPort = (request: RoomRequest) => Promise<RoomReply>
export type VerifiedDevices = ConfidentialSessionEvidence['devices']
export interface ConfidentialRoomRelay {
  list(after: number): Promise<ConfidentialEnvelopePage>
  send(body: Uint8Array, idempotencyKey: string): Promise<ConfidentialEnvelopeAccepted>
  commit(body: Uint8Array, idempotencyKey: string): Promise<ConfidentialEpochCommitted>
  /** Signs `claim-key-package` with this device and claims the target's package. */
  claim(targetDeviceId: string, epoch: number): Promise<ConfidentialKeyPackageClaim>
  upload(ciphertext: Uint8Array<ArrayBuffer>, ciphertextSha256: string): Promise<string>
  download(attachmentRef: string, bytes: number): Promise<Uint8Array<ArrayBuffer>>
  /**
   * Room discovery plus local cross-signing verification, with each bundle's signing key, and
   * the channel Core bound the relay to (the page refuses a relay bound to another channel).
   */
  verify(): Promise<{ readonly channelId: string; readonly devices: VerifiedDevices }>
}

export type ConfidentialRoomFailure =
  RoomCode | 'network' | 'rekey-required' | 'not-ready' | 'channel-mismatch'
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
  readonly boundary: ConfidentialBoundary
  readonly items: readonly ConfidentialTimelineItem[]
}
export interface OutgoingFile {
  readonly name: string
  readonly mime: string
  readonly bytes: Uint8Array<ArrayBuffer>
}

const MAX_ITEMS = 500
const SEND_ATTEMPTS = 3
const EMPTY: ConfidentialRoomSnapshot = Object.freeze({
  phase: 'idle',
  failure: null,
  epoch: null,
  rekeyRequired: false,
  roster: Object.freeze([]),
  verification: Object.freeze([]),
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

export class ConfidentialRoomController {
  readonly roomId: string
  readonly deviceId: string
  readonly channelId: string
  readonly #port: RoomPort
  readonly #relay: ConfidentialRoomRelay
  readonly #listeners = new Set<() => void>()
  #snapshot: ConfidentialRoomSnapshot = EMPTY
  #queue: Promise<unknown> = Promise.resolve()
  #opened = false
  #cursor = 0
  #roster: readonly (RoomRosterEntry & { readonly signingKey: string })[] = []
  #closed = false
  /** Core's discovery named this relay's channel as `channelId` (required to send or add). */
  #channelBound = false
  #channelMismatch = false

  constructor(options: {
    roomId: string
    deviceId: string
    channelId: string
    port: RoomPort
    relay: ConfidentialRoomRelay
  }) {
    this.roomId = options.roomId
    this.deviceId = options.deviceId
    this.channelId = options.channelId
    this.#port = options.port
    this.#relay = options.relay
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

  /** Drain the ordered feed through its head, opening or joining the room first. */
  sync(): Promise<ConfidentialRoomSnapshot> {
    return this.#serial(async () => {
      if (this.#channelMismatch) return this.#snapshot
      try {
        await this.#drain()
        if (!this.#channelBound && this.#snapshot.phase === 'ready') await this.#verify()
      } catch (error) {
        this.#set({ phase: 'error', failure: relayFailure(error) })
      }
      return this.#snapshot
    })
  }

  async #drain(): Promise<void> {
    if (!this.#opened) this.#set({ phase: 'opening', failure: null })
    for (let pages = 0; pages < 1000; pages++) {
      const page = await this.#relay.list(this.#cursor)
      this.#roster = page.devices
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
        return
      }
      for (const envelope of page.envelopes) {
        if (envelope.sequence <= this.#cursor) continue
        await this.#ingest(envelope)
      }
      this.#cursor = Math.max(this.#cursor, page.nextAfter)
      if (!page.hasMore) break
    }
    this.#set({ phase: 'ready', failure: null })
  }

  /** Restore from IndexedDB, else join from this device's Welcome in the feed. */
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
      return true
    }
    if (restored.kind !== 'refused' || restored.code !== 'absent') refusal(restored)
    const welcome = page.envelopes.find((envelope) => envelope.kind === 'welcome')
    if (!welcome) return false
    const joined = await this.#call({
      op: 'join',
      roomId: this.roomId,
      welcome,
      roster: this.#rosterRequest(),
    })
    if (joined.kind !== 'state') refusal(joined)
    this.#opened = true
    // New devices receive no pre-admission history.
    this.#cursor = welcome.sequence
    this.#set({ epoch: joined.epoch })
    return true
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
    this.#cursor = envelope.sequence
    if (reply.kind === 'ingested') {
      const result = reply.result
      if (result.type === 'epoch') this.#set({ epoch: result.epoch })
      // A peer's opened but refused payload (malformed, or reusing a known attachment ID) was
      // consumed by the ratchet: acknowledge it so a restart does not deliver it again.
      const consumedSkip =
        result.type === 'skipped' &&
        envelope.kind === 'application' &&
        envelope.senderDeviceId !== this.deviceId
      if (result.type !== 'message' && !consumedSkip) return
      if (result.type === 'message') {
        this.#push({
          key: `seq:${envelope.sequence}`,
          sequence: envelope.sequence,
          senderDeviceId: result.senderDeviceId,
          own: false,
          state: 'delivered',
          message: result.message,
        })
      }
      const acknowledged = await this.#call({
        op: 'acknowledge',
        roomId: this.roomId,
        sequence: envelope.sequence,
      })
      if (acknowledged.kind !== 'done') refusal(acknowledged)
      return
    }
    if (reply.kind !== 'refused') refusal(reply)
    // Already consumed before a restart: the plaintext was delivered then.
    if (reply.code === 'replay') return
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
      return
    }
    refusal(reply)
  }

  /** Seal attachments in the worker, store their ciphertext, then seal and send the message. */
  send(text: string, files: readonly OutgoingFile[] = []): Promise<boolean> {
    return this.#serial(async () => {
      const key = `local:${crypto.randomUUID()}`
      try {
        this.#ready()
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

  /** Owner/admin: add one admitted device. Drains the feed first (9A host contract). */
  addDevice(targetDeviceId: string): Promise<boolean> {
    return this.#serial(async () => {
      try {
        await this.#drain()
        this.#ready()
        const epoch = this.#snapshot.epoch
        if (epoch === null) throw new Stop('not-ready')
        if (this.#roster.some((entry) => entry.deviceId === targetDeviceId))
          throw new Stop('conflict')
        const claim = await this.#relay.claim(targetDeviceId, epoch)
        if (claim.deviceId !== targetDeviceId || claim.epoch !== epoch) throw new Stop('conflict')
        const roster = [
          ...this.#rosterRequest(),
          { deviceId: claim.deviceId, publicKey: claim.publicKey },
        ]
        const staged = await this.#call({
          op: 'add',
          roomId: this.roomId,
          peers: [
            { deviceId: claim.deviceId, publicKey: claim.publicKey, keyPackage: claim.keyPackage },
          ],
          roster,
        })
        if (staged.kind !== 'state' || !staged.pendingCommit) refusal(staged)
        await this.#publish(staged.pendingCommit)
        await this.#drain()
        return true
      } catch (error) {
        this.#set({ failure: relayFailure(error) })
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
    return this.#serial(() => this.#verify())
  }
  async #verify(): Promise<void> {
    if (this.#channelMismatch) return
    try {
      const verified = await this.#relay.verify()
      if (verified.channelId !== this.channelId) {
        // A room ID typed or stored for this channel names another channel's relay: never
        // send there and never show its verification as this channel's.
        this.#channelMismatch = true
        this.#channelBound = false
        this.#set({ phase: 'error', failure: 'channel-mismatch', verification: Object.freeze([]) })
        return
      }
      this.#channelBound = true
      this.#set({ verification: Object.freeze([...verified.devices]) })
    } catch {
      this.#set({ verification: Object.freeze([]) })
    }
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
