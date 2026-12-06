// Worker-only production host for the 9A `BrowserConfidentialRoom`. Lint admits only dedicated
// workers as importers. The device checkpoint, room checkpoints, ratchet state and attachment
// secret descriptors stay here; replies carry public envelopes, signed bodies and plaintext.
import {
  ROOM_ATTACHMENTS_MAX,
  ROOM_HISTORY_MAX_ITEMS,
  parseRoomHistory,
  parseRoomMessage,
  type RoomHistoryItem,
  type RoomAttachmentMeta,
  type RoomCode,
  type RoomEnvelope,
  type RoomMessage,
  type RoomParkedCommit,
  type RoomPendingCommit,
  type RoomPeerPackage,
  type RoomReply,
  type RoomRequest,
  type RoomRosterEntry,
  type RoomStop,
} from './confidential-room-protocol'
import { decodeDeviceHttpRecord, rebindDeviceHttpRecord } from './device-http-record'
import {
  deviceWorkerBytes as bytes,
  deviceWorkerId as id,
  deviceWorkerInteger as integer,
  deviceWorkerNeed as need,
} from './device-worker-protocol'
import type { ConfidentialScope, ConfidentialStateStore } from './local-state'

/** The subset of the generated `BrowserConfidentialRoom` this host drives. */
export interface RoomHandle {
  createRoom(
    publicKey: unknown,
    generation: unknown,
    kwe1: unknown,
    seed: unknown,
    peers: unknown
  ): Promise<unknown>
  joinRoom(
    publicKey: unknown,
    generation: unknown,
    kwe1: unknown,
    seed: unknown,
    welcomeId: unknown,
    welcomeSequence: unknown,
    epoch: unknown,
    welcome: unknown,
    roster: unknown
  ): Promise<unknown>
  restoreRoom(
    publicKey: unknown,
    epoch: unknown,
    generation: unknown,
    sealedRoom: unknown,
    kwe1: unknown,
    roster: unknown
  ): Promise<unknown>
  addMembers(peers: unknown, roster: unknown): Promise<unknown>
  rotateEpoch(roster: unknown): Promise<unknown>
  pendingCommit(): unknown
  confirmPendingCommit(id: unknown, sequence: unknown): Promise<unknown>
  abortPendingCommit(id: unknown, roster: unknown): Promise<unknown>
  applyCommit(commit: unknown, sequence: unknown, roster: unknown): Promise<unknown>
  openMessage(
    sender: unknown,
    epoch: unknown,
    ciphertext: unknown,
    sequence: unknown
  ): Promise<unknown>
  acknowledgeDelivery(sequence: unknown): Promise<unknown>
  sealMessage(plaintext: unknown): Promise<unknown>
  epoch(): number
  close(): void
  free(): void
}
export type RoomConstructor = new (
  host: unknown,
  owner: unknown,
  organisation: unknown,
  membership: unknown,
  roomId: unknown,
  deviceId: unknown
) => RoomHandle

/** The admitted device this worker restored and bound to its accepted principal. */
export interface RoomDeviceScope {
  readonly ownerId: string
  readonly organisationId: string
  readonly membershipId: string
  readonly deviceId: string
  readonly devicePublicKey: string
}
/** Composition seam for epoch-secret handoff (Wave 10A): called after each confirmed epoch. */
export type RoomEpochListener = (event: {
  readonly roomId: string
  readonly epoch: number
  readonly room: RoomHandle
}) => void
/** Mirrors `attachment-crypto.worker`'s context (structural: no import across the fence). */
export interface RoomAttachmentContext {
  readonly roomId: string
  readonly epoch: number
  readonly attachmentId: string
}
export interface RoomEngineDeps {
  /**
   * `attachment-crypto.worker` primitives, injected by the dedicated worker (lint fence).
   * Absent: sealed attachments are disabled and `seal-attachment` / `open-attachment` refuse.
   */
  readonly attachments?: {
    readonly encrypt: (input: {
      readonly context: RoomAttachmentContext
      readonly plaintext: Uint8Array
    }) => Promise<{
      readonly ciphertext: Uint8Array<ArrayBuffer>
      readonly upload: { readonly ciphertextSha256: string; readonly ciphertextBytes: number }
      readonly secretDescriptor: string
    }>
    readonly decrypt: (input: {
      readonly context: RoomAttachmentContext
      readonly ciphertext: Uint8Array
      readonly secretDescriptor: string
    }) => Promise<Uint8Array<ArrayBuffer>>
  }
  readonly Room: RoomConstructor
  readonly store: ConfidentialStateStore
  readonly scope: RoomDeviceScope
  /** Throws when the worker RPC, accepted principal or installed vault is no longer current. */
  readonly fence: () => void
  /** The device vault moved to a new host generation through a room create or join. */
  readonly onDeviceVaultWritten?: (hostGeneration: number) => void
  readonly onEpochConfirmed?: RoomEpochListener
  /** Durable history bound, 1..`ROOM_HISTORY_MAX_ITEMS` (lower only in tests). */
  readonly historyMaxItems?: number
}

export class RoomRefusal extends Error {
  constructor(readonly code: RoomCode) {
    super(code)
    this.name = 'RoomRefusal'
  }
}
const NATIVE_CODES: Readonly<Record<string, RoomCode>> = {
  Conflict: 'conflict',
  UnauthorisedDevice: 'unauthorised',
  Busy: 'busy',
  Storage: 'storage',
  Replay: 'replay',
  Crypto: 'crypto',
  InvalidInput: 'invalid-input',
  EpochMismatch: 'epoch-mismatch',
  Capacity: 'capacity',
  RestoreRequired: 'restore-required',
}
/** Native refusals are closed string codes; anything else is an invalid input. */
export function roomCode(error: unknown): RoomCode {
  if (error instanceof RoomRefusal) return error.code
  const text = typeof error === 'string' ? error : error instanceof Error ? error.message : ''
  return NATIVE_CODES[text] ?? 'invalid-input'
}
function refuse(code: RoomCode): never {
  throw new RoomRefusal(code)
}

const HEX = /^[0-9a-f]{64}$/
const KRH1 = [75, 82, 72, 49]
const MAX_RETAINED_ATTACHMENTS = 512
const MAX_PENDING_ATTACHMENTS = 16
const PAYLOAD_MAX_BYTES = 32_768
const MAX_SENT_RECORDS = 16
/** Durable history record: `KRY1 | iv(12) | AES-256-GCM(JSON items)`; at most 1 MiB. */
const KRY1 = [75, 82, 89, 49]
/** Sealed room marks: `KRM1 | iv(12) | AES-GCM(JSON)` under the room's history key. */
const KRM1 = [75, 82, 77, 49]
/** A stopped room's checkpoint: `KRS1 | stop`. Its MLS state is gone; its history stays. */
const KRS1 = [75, 82, 83, 49]
const STOP_CODES: readonly RoomStop[] = ['re-admission-required', 'catch-up-required']
const HISTORY_MAX_BYTES = 1024 * 1024
const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { fatal: true })

function hexBytes(value: string): Uint8Array<ArrayBuffer> {
  need(HEX.test(value))
  const out = new Uint8Array(32)
  for (let i = 0; i < 32; i++) out[i] = Number.parseInt(value.slice(i * 2, i * 2 + 2), 16)
  return out
}
function toHex(value: Uint8Array): string {
  return Array.from(value, (b) => b.toString(16).padStart(2, '0')).join('')
}
async function sha256(value: Uint8Array): Promise<string> {
  const copy = new Uint8Array(value.byteLength)
  copy.set(value)
  return toHex(new Uint8Array(await crypto.subtle.digest('SHA-256', copy)))
}
function sameBytes(a: Uint8Array, b: Uint8Array): boolean {
  return a.length === b.length && a.every((value, index) => value === b[index])
}
/** WASM returns plain objects; read only own data properties. */
function field(value: unknown, key: string): unknown {
  need(value !== null && typeof value === 'object')
  const item = Object.getOwnPropertyDescriptor(value, key)
  need(item && 'value' in item)
  return item.value
}
function optional(value: unknown, key: string): unknown {
  if (value === null || typeof value !== 'object') return undefined
  const item = Object.getOwnPropertyDescriptor(value, key)
  return item && 'value' in item ? item.value : undefined
}
function base64(value: Uint8Array): string {
  let binary = ''
  for (const byte of value) binary += String.fromCharCode(byte)
  return btoa(binary)
}
function unbase64(value: unknown): Uint8Array<ArrayBuffer> {
  need(typeof value === 'string')
  const binary = atob(value)
  const out = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i++) out[i] = binary.charCodeAt(i)
  return out
}
/** A local-state room scope UUID derived from the room UUID under a purpose label. */
async function derivedScopeRoomId(label: string, roomId: string): Promise<string> {
  id(roomId)
  const hex = toHex(
    new Uint8Array(await crypto.subtle.digest('SHA-256', encoder.encode(`${label}\0${roomId}`)))
  )
  const variant = ((Number.parseInt(hex[16]!, 16) & 0x3) | 0x8).toString(16)
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-8${hex.slice(13, 16)}-${variant}${hex.slice(17, 20)}-${hex.slice(20, 32)}`
}
/** The local-state room scope holding a room's history. */
export function historyScopeRoomId(roomId: string): Promise<string> {
  return derivedScopeRoomId('kodera-room-history-v1', roomId)
}
/** The local-state room scope holding a room's sealed marks. */
export function marksScopeRoomId(roomId: string): Promise<string> {
  return derivedScopeRoomId('kodera-room-marks-v1', roomId)
}

/**
 * Per-room facts the page must not lose across a restart, sealed with the history key. The
 * record is written in the transaction that writes the room checkpoint (and rewritten for the
 * same checkpoint only to name the change just staged in it), and its AAD names that
 * checkpoint's generation: a record kept from another generation (replayed, or left behind)
 * cannot be opened and fails `storage`.
 * - `room`: the local-state generation of the room checkpoint these marks belong to.
 * - `confirmed`: the relay sequence of the last epoch change this device confirmed. A drain is
 *   complete only once its cursor covers it (a stale terminal page cannot authorise an add).
 * - `stop`: this stored room stopped for good; the checkpoint beside it is a `KRS1` record.
 * - `parked`: the change staged in this checkpoint (its ID, signed request and added devices),
 *   kept until it is confirmed or aborted. A restore under a roster that no longer authorises
 *   its recipients withholds it; this record is then the only way to have Core decide it.
 */
interface RoomMarks {
  readonly room: number
  readonly confirmed: number
  readonly stop: RoomStop | null
  readonly parked: RoomParkedCommit | null
}
function parseParked(value: unknown): RoomParkedCommit | null {
  if (value === null) return null
  need(typeof value === 'object' && !Array.isArray(value))
  const r = value as Record<string, unknown>
  need(Object.keys(r).join(',') === 'id,body,targets' && Array.isArray(r.targets))
  id(r.id)
  return Object.freeze({
    id: r.id,
    commitRequestBody: unbase64(r.body),
    targets: Object.freeze(
      (r.targets as unknown[]).map((item) => {
        need(item !== null && typeof item === 'object')
        const t = item as Record<string, unknown>
        need(Object.keys(t).join(',') === 'deviceId,publicKey')
        id(t.deviceId)
        const publicKey = unbase64(t.publicKey)
        need(publicKey.byteLength === 32)
        return Object.freeze({ deviceId: t.deviceId, publicKey })
      })
    ),
  })
}
function parseMarks(value: unknown): RoomMarks {
  need(value !== null && typeof value === 'object' && !Array.isArray(value))
  const r = value as Record<string, unknown>
  const keys = Object.keys(r).join(',')
  // Version 3 predates the parked record: it names no staged change.
  need(
    (keys === 'v,room,confirmed,stop' && r.v === 3) ||
      (keys === 'v,room,confirmed,stop,parked' && r.v === 4)
  )
  integer(r.room)
  integer(r.confirmed, false)
  need(r.stop === null || STOP_CODES.includes(r.stop as RoomStop))
  return {
    room: r.room,
    confirmed: r.confirmed,
    stop: r.stop as RoomStop | null,
    parked: r.v === 4 ? parseParked(r.parked) : null,
  }
}
function json(text: unknown, cap = 4096): Record<string, unknown> {
  need(typeof text === 'string' && text.length > 0 && text.length <= cap)
  const parsed: unknown = JSON.parse(text)
  need(parsed !== null && typeof parsed === 'object' && !Array.isArray(parsed))
  return parsed as Record<string, unknown>
}

/** Host wrapper around the native room checkpoint: `KRH1 | epoch u64 BE | KRI1/KDR1`. */
export function wrapRoomCheckpoint(epoch: number, sealed: Uint8Array): Uint8Array<ArrayBuffer> {
  integer(epoch, false)
  const out = new Uint8Array(12 + sealed.byteLength)
  out.set(KRH1)
  new DataView(out.buffer).setBigUint64(4, BigInt(epoch))
  out.set(sealed, 12)
  return out
}
export function unwrapRoomCheckpoint(value: Uint8Array): {
  epoch: number
  sealed: Uint8Array<ArrayBuffer>
} {
  need(value.byteLength > 12 + 33 && KRH1.every((b, i) => value[i] === b))
  const epoch = Number(new DataView(value.buffer, value.byteOffset, 12).getBigUint64(4))
  integer(epoch, false)
  const sealed = new Uint8Array(value.byteLength - 12)
  sealed.set(value.subarray(12))
  const magic = String.fromCharCode(...sealed.subarray(0, 4))
  need(magic === 'KRI1' || magic === 'KDR1')
  return { epoch, sealed }
}

// --- Encrypted room payload -------------------------------------------------------------
// The application plaintext is canonical JSON `{"v":1,"text":…,"attachments":[…]}`; each
// attachment carries its AEAD secret descriptor, so only room members can open the file.
interface SealedAttachment extends RoomAttachmentMeta {
  readonly descriptor: string
}
function encodePayload(text: string, items: readonly SealedAttachment[]): Uint8Array<ArrayBuffer> {
  const payload = {
    v: 1,
    text,
    attachments: items.map((a) => ({
      attachmentId: a.attachmentId,
      attachmentRef: a.attachmentRef,
      name: a.name,
      mime: a.mime,
      size: a.size,
      descriptor: a.descriptor,
    })),
  }
  const out = encoder.encode(JSON.stringify(payload))
  if (out.byteLength > PAYLOAD_MAX_BYTES) refuse('capacity')
  return out
}
function decodePayload(plaintext: Uint8Array): {
  message: RoomMessage
  sealed: readonly SealedAttachment[]
} {
  need(plaintext.byteLength >= 2 && plaintext.byteLength <= PAYLOAD_MAX_BYTES)
  const text = decoder.decode(plaintext)
  const raw: unknown = JSON.parse(text)
  need(raw !== null && typeof raw === 'object' && !Array.isArray(raw))
  const keys = Object.keys(raw)
  need(keys.length === 3 && keys[0] === 'v' && keys[1] === 'text' && keys[2] === 'attachments')
  const record = raw as Record<string, unknown>
  need(record.v === 1 && Array.isArray(record.attachments))
  need(record.attachments.length <= ROOM_ATTACHMENTS_MAX)
  const sealed: SealedAttachment[] = []
  const metas = record.attachments.map((item: unknown) => {
    need(item !== null && typeof item === 'object' && !Array.isArray(item))
    const entry = item as Record<string, unknown>
    need(Object.keys(entry).join(',') === 'attachmentId,attachmentRef,name,mime,size,descriptor')
    need(typeof entry.descriptor === 'string' && entry.descriptor.length <= 1024)
    const meta = {
      attachmentId: entry.attachmentId,
      attachmentRef: entry.attachmentRef,
      name: entry.name,
      mime: entry.mime,
      size: entry.size,
    }
    sealed.push({ ...(meta as RoomAttachmentMeta), descriptor: entry.descriptor })
    return meta
  })
  // Same strict shape as every page-bound message; re-serialisation rejects alternate encodings.
  const message = parseRoomMessage({ text: record.text, attachments: metas })
  need(JSON.stringify(raw) === text)
  for (const item of sealed) {
    const descriptor = json(item.descriptor, 1024)
    need(
      descriptor.attachmentId === item.attachmentId && descriptor.ciphertextBytes === item.size + 16
    )
  }
  return { message, sealed }
}
function descriptorEpoch(descriptor: string): number {
  const value = json(descriptor, 1024).epoch
  integer(value, false)
  return value
}

// --- Store-backed native host -----------------------------------------------------------
interface DeviceVault {
  readonly hostGeneration: number
  readonly nativeGeneration: number
  readonly kwe1: Uint8Array<ArrayBuffer>
  readonly recordId: string
  readonly record: Awaited<ReturnType<typeof decodeDeviceHttpRecord>>
}
interface Entry {
  readonly handle: RoomHandle
  /** Messages sealed by this device, by send ID, until the relay accepts them. */
  readonly sent: Map<string, RoomMessage>
  /** Descriptors of attachments this device sealed or received, by attachment UUID. */
  readonly known: Map<string, string>
  /** Descriptors sealed for a message not yet sent. */
  readonly pending: Map<string, string>
}

export class ConfidentialRoomEngine {
  readonly #deps: RoomEngineDeps
  readonly #publicKey: Uint8Array<ArrayBuffer>
  readonly #rooms = new Map<string, Entry>()
  readonly #historyKeys = new Map<string, CryptoKey>()
  /** The sequence a confirm in progress carries into the checkpoint write that finalizes it. */
  readonly #confirming = new Map<string, number>()
  /** Rooms whose staged change is being confirmed or aborted: its parked record goes with it. */
  readonly #finishing = new Set<string>()
  readonly #historyMaxItems: number
  #closed = false

  constructor(deps: RoomEngineDeps) {
    const s = deps.scope
    for (const value of [s.ownerId, s.organisationId, s.membershipId, s.deviceId]) id(value)
    this.#publicKey = hexBytes(s.devicePublicKey)
    const limit = deps.historyMaxItems ?? ROOM_HISTORY_MAX_ITEMS
    if (!Number.isSafeInteger(limit) || limit < 1 || limit > ROOM_HISTORY_MAX_ITEMS)
      throw new RangeError('historyMaxItems')
    this.#historyMaxItems = limit
    this.#deps = deps
  }

  #deviceScope(): ConfidentialScope {
    const s = this.#deps.scope
    return {
      kind: 'device-vault',
      ownerId: s.ownerId,
      organisationId: s.organisationId,
      membershipId: s.membershipId,
      devicePublicKey: s.devicePublicKey,
    }
  }
  #roomScope(roomId: string): ConfidentialScope {
    return { ...this.#deviceScope(), kind: 'room', roomId }
  }
  #fence(): void {
    if (this.#closed) refuse('restore-required')
    try {
      this.#deps.fence()
    } catch {
      refuse('restore-required')
    }
  }

  /** The admitted vault: KWE1 checkpoint plus exactly one KDH1 record with no pending HTTP. */
  async #vault(): Promise<DeviceVault> {
    const snapshot = await this.#deps.store.read(this.#deviceScope())
    this.#fence()
    if (snapshot === null) refuse('ineligible')
    try {
      const item = snapshot.pendingSends[0]
      if (snapshot.pendingSends.length !== 1 || item === undefined) refuse('ineligible')
      const record = await decodeDeviceHttpRecord(item.ciphertext)
      const s = this.#deps.scope
      const kwe1 = new Uint8Array(snapshot.checkpoint)
      need(kwe1.length >= 92 && String.fromCharCode(...kwe1.subarray(0, 4)) === 'KWE1')
      need(new DataView(kwe1.buffer).getUint32(52) === kwe1.length - 56)
      if (record.admission?.deviceId !== s.deviceId || record.pending !== null) refuse('ineligible')
      need(record.recordId === item.id)
      need(
        record.scope[0] === s.ownerId &&
          record.scope[1] === s.organisationId &&
          record.scope[2] === s.membershipId &&
          record.scope[3] === s.devicePublicKey
      )
      need(record.sealedSha256 === (await sha256(kwe1.subarray(56))))
      this.#fence()
      return {
        hostGeneration: snapshot.generation,
        nativeGeneration: record.nativeGeneration,
        kwe1,
        recordId: item.id,
        record,
      }
    } finally {
      snapshot.checkpoint.fill(0)
      for (const item of snapshot.pendingSends) item.ciphertext.fill(0)
    }
  }

  #host(roomId: string, vault: DeviceVault | null, roomScope: ConfidentialScope) {
    const s = this.#deps.scope
    const store = this.#deps.store
    const deviceScope = this.#deviceScope()
    const check = (meta: Record<string, unknown>) => {
      need(
        meta.version === 1 &&
          meta.ownerId === s.ownerId &&
          meta.organisationId === s.organisationId &&
          meta.membershipId === s.membershipId &&
          meta.roomId === roomId &&
          meta.admittedDeviceId === s.deviceId &&
          meta.devicePublicKey === s.devicePublicKey
      )
      integer(meta.epoch, false)
      integer(meta.roomGeneration)
      integer(meta.expectedRoomGeneration, false)
      need(meta.roomGeneration === meta.expectedRoomGeneration + 1)
    }
    return Object.freeze({
      checkCurrent: (): boolean => {
        try {
          this.#fence()
          return true
        } catch {
          return false
        }
      },
      compareAndSwapInitialRoom: async (
        metadata: unknown,
        sealedDevice: unknown,
        sealedRoom: unknown,
        signal?: AbortSignal
      ) => {
        this.#fence()
        need(vault)
        const meta = json(metadata)
        check(meta)
        need(meta.expectedRoomGeneration === 0)
        integer(meta.deviceGeneration)
        need(meta.expectedDeviceGeneration === vault.nativeGeneration)
        need(meta.deviceGeneration === vault.nativeGeneration + 1)
        const device = bytes(sealedDevice, 36, 16 * 1024 * 1024)
        const room = bytes(sealedRoom, 33, 16 * 1024 * 1024)
        try {
          need(String.fromCharCode(...device.subarray(0, 4)) === 'KDV1')
          const deviceSha = await sha256(device)
          const roomSha = await sha256(room)
          need(deviceSha === meta.sealedDeviceSha256 && roomSha === meta.sealedRoomSha256)
          // Same wrap as the device worker: keep the KWE1 header (vault ID + seed) unchanged.
          const kwe1 = new Uint8Array(56 + device.length)
          kwe1.set(vault.kwe1.subarray(0, 52))
          new DataView(kwe1.buffer).setUint32(52, device.length)
          kwe1.set(device, 56)
          const record = rebindDeviceHttpRecord(vault.record, meta.deviceGeneration, deviceSha)
          // A new room starts with fresh marks bound to its first checkpoint (generation 1).
          const marks = await this.#marksSlot(roomId)
          const sealedMarks = await this.#sealMarks(roomId, {
            room: 1,
            confirmed: 0,
            stop: null,
            parked: null,
          })
          this.#fence()
          const [deviceGeneration] = await store.compareAndSwap(
            [
              {
                scope: deviceScope,
                expectedGeneration: vault.hostGeneration,
                state: {
                  checkpoint: kwe1,
                  pendingSends: [{ id: vault.recordId, ciphertext: record }],
                },
              },
              {
                scope: roomScope,
                expectedGeneration: 0,
                state: {
                  checkpoint: wrapRoomCheckpoint(meta.epoch as number, room),
                  pendingSends: [],
                },
              },
              {
                scope: marks.scope,
                expectedGeneration: marks.generation,
                state: { checkpoint: sealedMarks, pendingSends: [] },
              },
            ],
            signal === undefined ? undefined : { signal }
          )
          kwe1.fill(0)
          need(deviceGeneration === vault.hostGeneration + 1)
          this.#deps.onDeviceVaultWritten?.(deviceGeneration)
          return {
            deviceGeneration: meta.deviceGeneration,
            roomGeneration: 1,
            sealedDeviceSha256: deviceSha,
            sealedRoomSha256: roomSha,
          }
        } finally {
          device.fill(0)
          room.fill(0)
        }
      },
      compareAndSwapRoom: async (
        metadata: unknown,
        sealedRoom: unknown,
        pendingSends: unknown,
        signal?: AbortSignal
      ) => {
        this.#fence()
        const meta = json(metadata)
        check(meta)
        const room = bytes(sealedRoom, 33, 16 * 1024 * 1024)
        need(Array.isArray(pendingSends) && pendingSends.length <= 1)
        const sends = (pendingSends as unknown[]).map((item) => {
          const sendId = field(item, 'id')
          id(sendId)
          return { id: sendId, ciphertext: bytes(field(item, 'ciphertext'), 1, 65_536) }
        })
        const first = sends[0] ?? null
        const roomSha = await sha256(room)
        const pendingSha = first ? await sha256(first.ciphertext) : null
        need(roomSha === meta.sealedRoomSha256)
        need((first?.id ?? null) === meta.pendingSendId && pendingSha === meta.pendingSendSha256)
        // The marks move with the checkpoint, in the same transaction: they must belong to the
        // checkpoint being replaced, and a new record is sealed for the one replacing it. A
        // stopped room is never written again, from this handle or any other tab's.
        const marks = await this.#currentMarks(roomId)
        if (marks.marks.stop !== null) refuse(marks.marks.stop)
        if (marks.marks.room !== meta.expectedRoomGeneration) refuse('storage')
        const confirming = this.#confirming.get(roomId) ?? 0
        const sealedMarks = await this.#sealMarks(roomId, {
          room: meta.roomGeneration as number,
          confirmed: Math.max(marks.marks.confirmed, confirming),
          stop: null,
          // A confirmed or aborted change is no longer parked; any other write keeps the record.
          parked: this.#finishing.has(roomId) ? null : marks.marks.parked,
        })
        this.#fence()
        const [roomGeneration] = await store.compareAndSwap(
          [
            {
              scope: roomScope,
              expectedGeneration: meta.expectedRoomGeneration as number,
              state: {
                checkpoint: wrapRoomCheckpoint(meta.epoch as number, room),
                pendingSends: sends,
              },
            },
            {
              scope: this.#roomScope(await marksScopeRoomId(roomId)),
              expectedGeneration: marks.generation,
              state: { checkpoint: sealedMarks, pendingSends: [] },
            },
          ],
          signal === undefined ? undefined : { signal }
        )
        room.fill(0)
        if (this.#confirming.get(roomId) === confirming) this.#confirming.delete(roomId)
        return {
          roomGeneration,
          sealedRoomSha256: roomSha,
          pendingSendId: first?.id ?? null,
          pendingSendSha256: pendingSha,
        }
      },
    })
  }

  #construct(roomId: string, vault: DeviceVault | null, scope: ConfidentialScope): RoomHandle {
    const s = this.#deps.scope
    return new this.#deps.Room(
      this.#host(roomId, vault, scope),
      s.ownerId,
      s.organisationId,
      s.membershipId,
      roomId,
      s.deviceId
    )
  }
  #entry(roomId: string): Entry {
    const entry = this.#rooms.get(roomId)
    if (!entry) refuse('absent')
    return entry
  }
  /**
   * The open room, unless its stored record carries a stop: a room another tab or controller
   * stopped is refused here, before any read of its history or any native step.
   */
  async #live(roomId: string): Promise<Entry> {
    const entry = this.#entry(roomId)
    const { marks } = await this.#currentMarks(roomId)
    if (marks.stop !== null) {
      this.#drop(roomId)
      refuse(marks.stop)
    }
    return entry
  }
  /**
   * Stop the stored room for good in one transaction: its checkpoint becomes a `KRS1` record at
   * the next generation and new marks carrying the stop are sealed for it. Any handle still open
   * on the old generation (another tab's) fails its next checkpoint write, and every later read
   * meets the stop. A room never stored (a join that could not be checked) is stopped the same
   * way at generation 1. The encrypted history stays.
   */
  async #halt(roomId: string, stop: RoomStop): Promise<void> {
    await this.#historyKey(roomId)
    const scope = this.#roomScope(roomId)
    const room = await this.#deps.store.read(scope)
    this.#fence()
    const generation = room?.generation ?? 0
    if (room !== null) {
      room.checkpoint.fill(0)
      for (const item of room.pendingSends) item.ciphertext.fill(0)
    }
    let confirmed = 0
    if (room !== null) {
      const current = await this.#currentMarks(roomId)
      if (current.marks.stop !== null) {
        this.#drop(roomId)
        if (current.marks.stop === stop) return
        refuse(current.marks.stop)
      }
      confirmed = current.marks.confirmed
    }
    const marks = await this.#marksSlot(roomId)
    const sealedMarks = await this.#sealMarks(roomId, {
      room: generation + 1,
      confirmed,
      stop,
      parked: null,
    })
    const record = new Uint8Array(5)
    record.set(KRS1)
    record[4] = STOP_CODES.indexOf(stop) + 1
    this.#fence()
    try {
      await this.#deps.store.compareAndSwap([
        {
          scope,
          expectedGeneration: generation,
          state: { checkpoint: record, pendingSends: [] },
        },
        {
          scope: marks.scope,
          expectedGeneration: marks.generation,
          state: { checkpoint: sealedMarks, pendingSends: [] },
        },
      ])
    } catch (error) {
      if (error instanceof RoomRefusal && error.code !== 'invalid-input') throw error
      refuse('storage')
    } finally {
      this.#drop(roomId)
    }
  }
  #install(roomId: string, handle: RoomHandle): Entry {
    this.#rooms.get(roomId)?.handle.close()
    const entry: Entry = { handle, sent: new Map(), known: new Map(), pending: new Map() }
    this.#rooms.set(roomId, entry)
    return entry
  }
  #drop(roomId: string): void {
    const entry = this.#rooms.get(roomId)
    if (!entry) return
    this.#rooms.delete(roomId)
    try {
      entry.handle.close()
      entry.handle.free()
    } catch {
      /* An already-closed native handle has nothing to release. */
    }
  }
  #roster(roster: readonly RoomRosterEntry[]) {
    const own = roster.find((entry) => entry.deviceId === this.#deps.scope.deviceId)
    if (!own || !sameBytes(own.publicKey, this.#publicKey)) refuse('unauthorised')
    return roster.map((entry) => ({ deviceId: entry.deviceId, publicKey: entry.publicKey }))
  }
  #confirmed(roomId: string, handle: RoomHandle): number {
    const epoch = handle.epoch()
    this.#deps.onEpochConfirmed?.({ roomId, epoch, room: handle })
    return epoch
  }
  #pendingCommit(handle: RoomHandle): RoomPendingCommit | null {
    const value = handle.pendingCommit()
    if (value === null || value === undefined) return null
    const pendingId = field(value, 'id')
    id(pendingId)
    const welcome = optional(value, 'welcome')
    return Object.freeze({
      id: pendingId,
      commitRequestBody: bytes(field(value, 'commitRequestBody'), 2, 786_432),
      welcome: welcome === null || welcome === undefined ? null : bytes(welcome, 16, 262_144),
    })
  }
  /**
   * Record the change just staged beside its checkpoint, so a restore that withholds it can
   * still have Core decide it. A change that cannot be recorded is aborted at once: no staged
   * change ever outlives a record of it.
   */
  async #park(
    roomId: string,
    handle: RoomHandle,
    pending: RoomPendingCommit,
    targets: readonly RoomRosterEntry[],
    roster: readonly RoomRosterEntry[]
  ): Promise<void> {
    const parked: RoomParkedCommit = Object.freeze({
      id: pending.id,
      commitRequestBody: pending.commitRequestBody.slice(),
      targets: Object.freeze(
        targets.map((t) => Object.freeze({ deviceId: t.deviceId, publicKey: t.publicKey.slice() }))
      ),
    })
    try {
      const current = await this.#currentMarks(roomId)
      if (current.marks.stop !== null) refuse(current.marks.stop)
      const sealed = await this.#sealMarks(roomId, { ...current.marks, parked })
      this.#fence()
      await this.#deps.store.compareAndSwap([
        {
          scope: this.#roomScope(await marksScopeRoomId(roomId)),
          expectedGeneration: current.generation,
          state: { checkpoint: sealed, pendingSends: [] },
        },
      ])
    } catch (error) {
      this.#finishing.add(roomId)
      try {
        await handle.abortPendingCommit(pending.id, roster)
      } catch {
        // The room cannot write either: its next restore fails closed on the missing record.
      } finally {
        this.#finishing.delete(roomId)
      }
      if (error instanceof RoomRefusal && error.code !== 'invalid-input') throw error
      refuse('storage')
    }
  }
  #state(epoch: number, pendingCommit: RoomPendingCommit | null, aborted = false): RoomReply {
    return Object.freeze({ kind: 'state', epoch, pendingCommit, aborted })
  }

  /** One request, one reply. Native refusals become closed room codes; nothing else leaks. */
  async handle(request: RoomRequest): Promise<RoomReply> {
    try {
      this.#fence()
      return await this.#dispatch(request)
    } catch (error) {
      const code = roomCode(error)
      if (code === 'restore-required') this.#drop(request.roomId)
      return Object.freeze({ kind: 'refused', code })
    }
  }

  async #dispatch(request: RoomRequest): Promise<RoomReply> {
    switch (request.op) {
      case 'create':
        return this.#create(request.roomId)
      case 'join':
        return this.#join(request.roomId, request.welcome, request.roster)
      case 'restore':
        return this.#restore(request.roomId, request.roster)
      case 'add':
        return this.#addMembers(request.roomId, request.peers, request.roster)
      case 'rotate':
        return this.#rotate(request.roomId, request.roster)
      case 'confirm': {
        const { handle } = await this.#live(request.roomId)
        // The watermark rides in the checkpoint write that finalizes the change: a restart never
        // forgets that the feed must be read through this sequence before the next change.
        this.#confirming.set(request.roomId, request.sequence)
        this.#finishing.add(request.roomId)
        try {
          await handle.confirmPendingCommit(request.pendingCommitId, request.sequence)
        } finally {
          this.#confirming.delete(request.roomId)
          this.#finishing.delete(request.roomId)
        }
        const { marks } = await this.#currentMarks(request.roomId)
        if (marks.confirmed < request.sequence) refuse('storage')
        return this.#state(this.#confirmed(request.roomId, handle), null)
      }
      case 'abort': {
        const { handle } = await this.#live(request.roomId)
        this.#finishing.add(request.roomId)
        try {
          await handle.abortPendingCommit(request.pendingCommitId, this.#roster(request.roster))
        } finally {
          this.#finishing.delete(request.roomId)
        }
        return this.#state(handle.epoch(), null, true)
      }
      case 'marks': {
        if (!this.#rooms.has(request.roomId)) {
          const room = await this.#deps.store.read(this.#roomScope(request.roomId))
          this.#fence()
          if (room === null) refuse('absent')
          room.checkpoint.fill(0)
          for (const item of room.pendingSends) item.ciphertext.fill(0)
        }
        const { marks } = await this.#currentMarks(request.roomId)
        return Object.freeze({ kind: 'marks', confirmed: marks.confirmed, stop: marks.stop })
      }
      case 'halt':
        await this.#halt(request.roomId, request.stop)
        return Object.freeze({ kind: 'done' })
      case 'ingest':
        return this.#ingest(request.roomId, request.envelope, request.roster)
      case 'acknowledge':
        await (await this.#live(request.roomId)).handle.acknowledgeDelivery(request.sequence)
        return Object.freeze({ kind: 'done' })
      case 'seal-attachment':
        return this.#sealAttachment(request.roomId, request.plaintext)
      case 'send':
        return this.#send(request.roomId, request.text, request.attachments)
      case 'open-attachment':
        return this.#openAttachment(request.roomId, request.attachmentId, request.ciphertext)
      case 'identity':
        return Object.freeze({
          kind: 'identity',
          deviceId: this.#deps.scope.deviceId,
          membershipId: this.#deps.scope.membershipId,
          signingKey: base64(this.#publicKey),
        })
      case 'history':
        await this.#live(request.roomId)
        return Object.freeze({ kind: 'history', items: await this.#readHistory(request.roomId) })
      case 'record-sent': {
        const entry = await this.#live(request.roomId)
        const message = entry.sent.get(request.sendId)
        if (message === undefined) refuse('absent')
        await this.#appendHistory(request.roomId, {
          sequence: request.sequence,
          senderDeviceId: this.#deps.scope.deviceId,
          own: true,
          message,
        })
        entry.sent.delete(request.sendId)
        return Object.freeze({ kind: 'done' })
      }
      case 'close':
        this.#drop(request.roomId)
        return Object.freeze({ kind: 'done' })
    }
  }

  async #create(roomId: string): Promise<RoomReply> {
    if (this.#rooms.has(roomId)) refuse('conflict')
    // The history key seals the marks the first checkpoint write carries.
    await this.#historyKey(roomId)
    const vault = await this.#vault()
    const handle = this.#construct(roomId, vault, this.#roomScope(roomId))
    try {
      const created = await handle.createRoom(
        this.#publicKey,
        vault.nativeGeneration,
        vault.kwe1,
        null,
        []
      )
      this.#fence()
      integer(field(created, 'epoch'), false)
    } catch (error) {
      handle.close()
      handle.free()
      throw error
    } finally {
      vault.kwe1.fill(0)
    }
    this.#install(roomId, handle)
    await this.#historyKey(roomId)
    return this.#state(this.#confirmed(roomId, handle), null)
  }

  async #join(
    roomId: string,
    welcome: RoomEnvelope,
    roster: readonly RoomRosterEntry[]
  ): Promise<RoomReply> {
    if (this.#rooms.has(roomId)) refuse('conflict')
    const authorised = this.#roster(roster)
    await this.#historyKey(roomId)
    const vault = await this.#vault()
    const handle = this.#construct(roomId, vault, this.#roomScope(roomId))
    try {
      await handle.joinRoom(
        this.#publicKey,
        vault.nativeGeneration,
        vault.kwe1,
        null,
        welcome.id,
        welcome.sequence,
        welcome.epoch,
        welcome.ciphertext,
        authorised
      )
      this.#fence()
    } catch (error) {
      handle.close()
      handle.free()
      throw error
    } finally {
      vault.kwe1.fill(0)
    }
    this.#install(roomId, handle)
    await this.#historyKey(roomId)
    return this.#state(this.#confirmed(roomId, handle), null)
  }

  /**
   * Restore from IndexedDB, then recover a stored epoch change only through `pendingCommit()`
   * (never from `pendingSends`). Restore only reads: the page republishes the change under its
   * own operation ID, and Core (the admission authority) accepts, replays or refuses it. A
   * recipient missing from the roster is expected for an add Core has not accepted yet, and an
   * accepted add's recipient may have left since, so neither is a reason to roll it back here.
   */
  async #restore(roomId: string, roster: readonly RoomRosterEntry[]): Promise<RoomReply> {
    const authorised = this.#roster(roster)
    await this.#historyKey(roomId)
    const scope = this.#roomScope(roomId)
    const snapshot = await this.#deps.store.read(scope)
    this.#fence()
    if (snapshot === null) refuse('absent')
    // The marks sealed for this checkpoint decide first: a stopped room never opens again.
    const { marks } = await this.#currentMarks(roomId)
    if (marks.stop !== null) {
      snapshot.checkpoint.fill(0)
      refuse(marks.stop)
    }
    const { epoch, sealed } = unwrapRoomCheckpoint(snapshot.checkpoint)
    snapshot.checkpoint.fill(0)
    for (const item of snapshot.pendingSends) item.ciphertext.fill(0)
    const vault = await this.#vault()
    this.#drop(roomId)
    const handle = this.#construct(roomId, null, scope)
    let restored: unknown
    try {
      restored = await handle.restoreRoom(
        this.#publicKey,
        epoch,
        snapshot.generation,
        sealed,
        vault.kwe1,
        authorised
      )
      this.#fence()
    } catch (error) {
      handle.close()
      handle.free()
      throw error
    } finally {
      vault.kwe1.fill(0)
      sealed.fill(0)
    }
    const entry = this.#install(roomId, handle)
    await this.#historyKey(roomId)
    if (field(restored, 'hasPendingCommit') !== true) return this.#state(handle.epoch(), null)
    let pending: RoomPendingCommit | null
    try {
      pending = this.#pendingCommit(entry.handle)
    } catch (error) {
      if (roomCode(error) !== 'unauthorised') throw error
      // The roster no longer authorises every recipient of the staged epoch: the engine
      // withholds the change. The room stays restored; the page decides the change from Core's
      // answer about the parked record, and publishes nothing meanwhile.
      return Object.freeze({ kind: 'withheld', epoch: handle.epoch(), parked: marks.parked })
    }
    return this.#state(handle.epoch(), pending)
  }

  async #addMembers(
    roomId: string,
    peers: readonly RoomPeerPackage[],
    roster: readonly RoomRosterEntry[]
  ): Promise<RoomReply> {
    const { handle } = await this.#live(roomId)
    const authorised = this.#roster(roster)
    for (const peer of peers)
      if (
        !authorised.some(
          (entry) => entry.deviceId === peer.deviceId && sameBytes(entry.publicKey, peer.publicKey)
        )
      )
        refuse('unauthorised')
    await handle.addMembers(
      peers.map((p) => ({
        deviceId: p.deviceId,
        publicKey: p.publicKey,
        keyPackage: p.keyPackage,
      })),
      authorised
    )
    this.#fence()
    const pending = this.#pendingCommit(handle)
    if (!pending) refuse('conflict')
    await this.#park(roomId, handle, pending, peers, authorised)
    return this.#state(handle.epoch(), pending)
  }

  /** Stage a self-update commit over the authorised roster (no proposals, no Welcome). */
  async #rotate(roomId: string, roster: readonly RoomRosterEntry[]): Promise<RoomReply> {
    const { handle } = await this.#live(roomId)
    const authorised = this.#roster(roster)
    await handle.rotateEpoch(authorised)
    this.#fence()
    const pending = this.#pendingCommit(handle)
    if (!pending) refuse('conflict')
    await this.#park(roomId, handle, pending, [], authorised)
    return this.#state(handle.epoch(), pending)
  }

  async #ingest(
    roomId: string,
    envelope: RoomEnvelope,
    roster: readonly RoomRosterEntry[]
  ): Promise<RoomReply> {
    const entry = await this.#live(roomId)
    const authorised = this.#roster(roster)
    const own = envelope.senderDeviceId === this.#deps.scope.deviceId
    const done = (result: Extract<RoomReply, { kind: 'ingested' }>['result']): RoomReply =>
      Object.freeze({ kind: 'ingested', sequence: envelope.sequence, result })
    if (envelope.kind === 'welcome') return done({ type: 'skipped' })
    if (envelope.kind === 'commit') {
      // A commit envelope carries the epoch it produced, and Core accepts one commit per epoch:
      // at or below the local epoch it was already applied (or was this device's own, already
      // merged). Refuse it as a replay before native, which checks a parked confirmation first
      // and would answer `Conflict` for an already-applied peer commit after a restart.
      if (envelope.epoch <= entry.handle.epoch()) refuse('replay')
      // A newer peer commit, or the echo of this device's own commit (native finalizes a parked
      // confirmation from it, and refuses an own commit it no longer holds).
      await entry.handle.applyCommit(envelope.ciphertext, envelope.sequence, authorised)
      this.#fence()
      return done({ type: 'epoch', epoch: this.#confirmed(roomId, entry.handle) })
    }
    // MLS cannot decrypt its own application messages; the page keeps its local echo.
    if (own) return done({ type: 'skipped' })
    const sender = authorised.find((item) => item.deviceId === envelope.senderDeviceId)
    if (!sender) refuse('unauthorised')
    const opened = await entry.handle.openMessage(
      sender.publicKey,
      envelope.epoch,
      envelope.ciphertext,
      envelope.sequence
    )
    this.#fence()
    const plaintext = bytes(field(opened, 'plaintext'), 0, 65_536)
    try {
      const { message, sealed } = decodePayload(plaintext)
      // First descriptor wins: a later message (even from an authorised member) reusing an
      // attachment ID must not substitute the key another message's download will use.
      if (
        sealed.some(
          (item) => entry.known.has(item.attachmentId) || entry.pending.has(item.attachmentId)
        )
      )
        return done({ type: 'skipped' })
      for (const item of sealed) this.#retain(entry.known, item.attachmentId, item.descriptor)
      // Durable handoff before the page may acknowledge: a crash after this write keeps the
      // message; a crash before it leaves the receipt unacknowledged, so restore re-delivers it.
      try {
        await this.#appendHistory(roomId, {
          sequence: envelope.sequence,
          senderDeviceId: envelope.senderDeviceId,
          own: false,
          message,
        })
      } catch {
        // The ratchet consumed the message but the handoff failed: drop the live handle so the
        // next open restores from storage and the unacknowledged receipt is delivered again.
        this.#drop(roomId)
        refuse('storage')
      }
      return done({ type: 'message', senderDeviceId: envelope.senderDeviceId, message })
    } catch (error) {
      if (error instanceof RoomRefusal) throw error
      // An authenticated but malformed payload is still consumed; acknowledge and show nothing.
      return done({ type: 'skipped' })
    } finally {
      plaintext.fill(0)
    }
  }

  #retain(map: Map<string, string>, attachmentId: string, descriptor: string): void {
    if (map.has(attachmentId)) return
    map.set(attachmentId, descriptor)
    while (map.size > MAX_RETAINED_ATTACHMENTS) {
      const oldest = map.keys().next().value
      if (oldest === undefined) break
      map.delete(oldest)
    }
  }

  async #sealAttachment(roomId: string, plaintext: Uint8Array<ArrayBuffer>): Promise<RoomReply> {
    const entry = await this.#live(roomId)
    const attachments = this.#deps.attachments
    if (attachments === undefined) refuse('ineligible')
    if (entry.pending.size >= MAX_PENDING_ATTACHMENTS) refuse('capacity')
    const attachmentId = crypto.randomUUID()
    try {
      const sealed = await attachments.encrypt({
        context: { roomId, epoch: entry.handle.epoch(), attachmentId },
        plaintext,
      })
      this.#fence()
      entry.pending.set(attachmentId, sealed.secretDescriptor)
      return Object.freeze({
        kind: 'sealed-attachment',
        attachmentId,
        ciphertext: sealed.ciphertext,
        ciphertextSha256: sealed.upload.ciphertextSha256,
      })
    } finally {
      plaintext.fill(0)
    }
  }

  async #send(
    roomId: string,
    text: string,
    attachments: readonly RoomAttachmentMeta[]
  ): Promise<RoomReply> {
    const entry = await this.#live(roomId)
    const sealed = attachments.map((meta) => {
      const descriptor = entry.pending.get(meta.attachmentId)
      if (descriptor === undefined) refuse('invalid-input')
      const parsed = json(descriptor, 1024)
      if (parsed.ciphertextBytes !== meta.size + 16) refuse('invalid-input')
      return { ...meta, descriptor }
    })
    const payload = encodePayload(text, sealed)
    let sent: unknown
    try {
      sent = await entry.handle.sealMessage(payload)
    } finally {
      payload.fill(0)
    }
    this.#fence()
    const epoch = field(sent, 'epoch')
    integer(epoch, false)
    const body = bytes(field(sent, 'sendRequestBody'), 2, 120_000)
    for (const item of sealed) {
      entry.pending.delete(item.attachmentId)
      this.#retain(entry.known, item.attachmentId, item.descriptor)
    }
    const message = parseRoomMessage({ text, attachments: attachments.map((a) => ({ ...a })) })
    const sendId = crypto.randomUUID()
    entry.sent.set(sendId, message)
    while (entry.sent.size > MAX_SENT_RECORDS) {
      const oldest = entry.sent.keys().next().value
      if (oldest === undefined) break
      entry.sent.delete(oldest)
    }
    return Object.freeze({ kind: 'sent', epoch, sendId, sendRequestBody: body, message })
  }

  async #openAttachment(
    roomId: string,
    attachmentId: string,
    ciphertext: Uint8Array<ArrayBuffer>
  ): Promise<RoomReply> {
    const entry = await this.#live(roomId)
    const attachments = this.#deps.attachments
    if (attachments === undefined) refuse('ineligible')
    const descriptor = entry.known.get(attachmentId) ?? entry.pending.get(attachmentId)
    if (descriptor === undefined) refuse('absent')
    try {
      const plaintext = await attachments.decrypt({
        context: { roomId, epoch: descriptorEpoch(descriptor), attachmentId },
        ciphertext,
        secretDescriptor: descriptor,
      })
      this.#fence()
      return Object.freeze({ kind: 'attachment', plaintext })
    } catch (error) {
      if (error instanceof RoomRefusal) throw error
      refuse('crypto')
    } finally {
      ciphertext.fill(0)
    }
  }

  /** The marks AAD names the room checkpoint generation they were sealed for. */
  #marksAad(roomId: string, generation: number): Uint8Array<ArrayBuffer> {
    const s = this.#deps.scope
    return encoder.encode(
      `KRM1\0${s.ownerId}\0${s.organisationId}\0${s.membershipId}\0${s.devicePublicKey}\0${roomId}\0${generation}`
    )
  }
  /** The marks record's scope and stored generation (0: absent), without opening it. */
  async #marksSlot(roomId: string): Promise<{ scope: ConfidentialScope; generation: number }> {
    const scope = this.#roomScope(await marksScopeRoomId(roomId))
    const snapshot = await this.#deps.store.read(scope)
    this.#fence()
    if (snapshot === null) return { scope, generation: 0 }
    snapshot.checkpoint.fill(0)
    return { scope, generation: snapshot.generation }
  }
  async #sealMarks(roomId: string, marks: RoomMarks): Promise<Uint8Array<ArrayBuffer>> {
    const parked =
      marks.parked === null
        ? null
        : {
            id: marks.parked.id,
            body: base64(marks.parked.commitRequestBody),
            targets: marks.parked.targets.map((t) => ({
              deviceId: t.deviceId,
              publicKey: base64(t.publicKey),
            })),
          }
    const plain = encoder.encode(
      JSON.stringify({
        v: 4,
        room: marks.room,
        confirmed: marks.confirmed,
        stop: marks.stop,
        parked,
      })
    )
    try {
      const iv = crypto.getRandomValues(new Uint8Array(12))
      const sealed = new Uint8Array(
        await crypto.subtle.encrypt(
          { name: 'AES-GCM', iv, additionalData: this.#marksAad(roomId, marks.room) },
          await this.#historyKey(roomId),
          plain
        )
      )
      const blob = new Uint8Array(16 + sealed.byteLength)
      blob.set(KRM1)
      blob.set(iv, 4)
      blob.set(sealed, 16)
      return blob
    } finally {
      plain.fill(0)
    }
  }
  /**
   * The marks of the room checkpoint at `generation`: opened only with that generation in the
   * AAD, so a record sealed for any other generation fails closed (`storage`), as does an absent
   * or unreadable one.
   */
  async #readMarks(
    roomId: string,
    generation: number
  ): Promise<{ generation: number; marks: RoomMarks }> {
    const snapshot = await this.#deps.store.read(this.#roomScope(await marksScopeRoomId(roomId)))
    this.#fence()
    if (snapshot === null) refuse('storage')
    const blob = snapshot.checkpoint
    let plain: Uint8Array | null = null
    try {
      need(blob.byteLength > 16 + 12 && KRM1.every((b, i) => blob[i] === b))
      plain = new Uint8Array(
        await crypto.subtle.decrypt(
          {
            name: 'AES-GCM',
            iv: blob.slice(4, 16),
            additionalData: this.#marksAad(roomId, generation),
          },
          await this.#historyKey(roomId),
          blob.slice(16)
        )
      )
      const marks = parseMarks(JSON.parse(decoder.decode(plain)))
      need(marks.room === generation)
      return { generation: snapshot.generation, marks }
    } catch (error) {
      // A refusal from the vault or fence keeps its code; unreadable marks fail closed as
      // `storage`: the room never opens on guessed state.
      if (error instanceof RoomRefusal && error.code !== 'invalid-input') throw error
      return refuse('storage')
    } finally {
      blob.fill(0)
      plain?.fill(0)
    }
  }
  /**
   * The marks of the room's current checkpoint. A missing record, or one sealed for another
   * checkpoint generation (replayed beside a newer checkpoint, which could lower the confirmed
   * watermark or lift a stop), fails closed with `storage`. A checkpoint written between the two
   * reads by another tab is read again once.
   */
  async #currentMarks(roomId: string): Promise<{ generation: number; marks: RoomMarks }> {
    for (let attempt = 0; ; attempt++) {
      const room = await this.#deps.store.read(this.#roomScope(roomId))
      this.#fence()
      if (room === null) refuse('storage')
      room.checkpoint.fill(0)
      for (const item of room.pendingSends) item.ciphertext.fill(0)
      try {
        return await this.#readMarks(roomId, room.generation)
      } catch (error) {
        if (attempt >= 1 || !(error instanceof RoomRefusal) || error.code !== 'storage') throw error
      }
    }
  }

  /**
   * The per-room history key: HKDF-SHA-256 over the device vault's KWE1 wrapping seed, bound to
   * the owner, organisation, membership, device and room. Non-extractable; never leaves here.
   */
  async #historyKey(roomId: string): Promise<CryptoKey> {
    const cached = this.#historyKeys.get(roomId)
    if (cached) return cached
    const vault = await this.#vault()
    const seed = vault.kwe1.slice(20, 52)
    vault.kwe1.fill(0)
    try {
      const s = this.#deps.scope
      const base = await crypto.subtle.importKey('raw', seed, 'HKDF', false, ['deriveKey'])
      const key = await crypto.subtle.deriveKey(
        {
          name: 'HKDF',
          hash: 'SHA-256',
          salt: encoder.encode('kodera-room-history-salt-v1'),
          info: encoder.encode(
            `kodera-room-history-v1\0${s.organisationId}\0${s.membershipId}\0${s.deviceId}\0${roomId}`
          ),
        },
        base,
        { name: 'AES-GCM', length: 256 },
        false,
        ['encrypt', 'decrypt']
      )
      this.#fence()
      this.#historyKeys.set(roomId, key)
      return key
    } finally {
      seed.fill(0)
    }
  }
  #historyAad(roomId: string): Uint8Array<ArrayBuffer> {
    const s = this.#deps.scope
    return encoder.encode(
      `KRY1\0${s.ownerId}\0${s.organisationId}\0${s.membershipId}\0${s.devicePublicKey}\0${roomId}`
    )
  }
  async #loadHistory(
    roomId: string
  ): Promise<{ generation: number; items: readonly RoomHistoryItem[] }> {
    const scope = this.#roomScope(await historyScopeRoomId(roomId))
    const snapshot = await this.#deps.store.read(scope)
    this.#fence()
    if (snapshot === null) return { generation: 0, items: [] }
    const blob = snapshot.checkpoint
    need(blob.byteLength > 16 + 12 && KRY1.every((b, i) => blob[i] === b))
    const plain = new Uint8Array(
      await crypto.subtle.decrypt(
        { name: 'AES-GCM', iv: blob.slice(4, 16), additionalData: this.#historyAad(roomId) },
        await this.#historyKey(roomId),
        blob.slice(16)
      )
    )
    blob.fill(0)
    try {
      const items = parseRoomHistory(JSON.parse(decoder.decode(plain)))
      return { generation: snapshot.generation, items }
    } finally {
      plain.fill(0)
    }
  }
  async #readHistory(roomId: string): Promise<readonly RoomHistoryItem[]> {
    try {
      return (await this.#loadHistory(roomId)).items
    } catch (error) {
      if (error instanceof RoomRefusal && error.code === 'restore-required') throw error
      refuse('storage')
    }
  }
  /** Read-merge-write by sequence (idempotent), newest kept, under the store's CAS. */
  async #appendHistory(roomId: string, item: RoomHistoryItem): Promise<void> {
    const scope = this.#roomScope(await historyScopeRoomId(roomId))
    for (let attempt = 0; ; attempt++) {
      const { generation, items } = await this.#loadHistory(roomId)
      if (items.some((entry) => entry.sequence === item.sequence)) return
      // Retention drops the oldest *other* items: the item being handed off is always kept,
      // even when it is older than everything stored (an older peer message read after newer
      // own messages), because the page acknowledges it once this write succeeds.
      const order = (a: RoomHistoryItem, b: RoomHistoryItem) => a.sequence - b.sequence
      const sorted = [...items].sort(order)
      let others = sorted.slice(Math.max(0, sorted.length - (this.#historyMaxItems - 1)))
      const build = () => encoder.encode(JSON.stringify([...others, item].sort(order)))
      let plain = build()
      while (plain.byteLength > HISTORY_MAX_BYTES - 64 && others.length > 0) {
        others = others.slice(1)
        plain = build()
      }
      if (plain.byteLength > HISTORY_MAX_BYTES - 64) refuse('storage')
      const iv = crypto.getRandomValues(new Uint8Array(12))
      const sealed = new Uint8Array(
        await crypto.subtle.encrypt(
          { name: 'AES-GCM', iv, additionalData: this.#historyAad(roomId) },
          await this.#historyKey(roomId),
          plain
        )
      )
      plain.fill(0)
      const blob = new Uint8Array(16 + sealed.byteLength)
      blob.set(KRY1)
      blob.set(iv, 4)
      blob.set(sealed, 16)
      this.#fence()
      try {
        await this.#deps.store.compareAndSwap([
          { scope, expectedGeneration: generation, state: { checkpoint: blob, pendingSends: [] } },
        ])
        return
      } catch (error) {
        // Another tab wrote meanwhile: merge again once, then fail closed.
        if (attempt >= 1) throw error
      }
    }
  }

  /** Close every native room handle; later requests refuse. */
  close(): void {
    this.#closed = true
    this.#historyKeys.clear()
    for (const roomId of [...this.#rooms.keys()]) this.#drop(roomId)
  }
}
