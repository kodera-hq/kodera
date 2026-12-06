// Structural codecs for confidential room commands between the page and the device worker.
// Every shape here is public: rosters, relay envelopes, signed request bodies, attachment
// ciphertext and the plaintext the member reads or writes. Room keys, ratchet state, the device
// checkpoint and attachment secret descriptors never appear in a request or a reply.
import {
  deviceWorkerBytes as bytes,
  deviceWorkerId as id,
  deviceWorkerInteger as integer,
  deviceWorkerNeed as need,
  deviceWorkerObject as object,
} from './device-worker-protocol'

/** Mirrors the Core application envelope bound: 81,920 bytes of MLS ciphertext. */
export const ROOM_SEND_BODY_MAX_BYTES = 120_000
export const ROOM_COMMIT_BODY_MAX_BYTES = 786_432
export const ROOM_WIRE_MAX_BYTES = 262_144
export const ROOM_KEY_PACKAGE_MAX_BYTES = 16_384
export const ROOM_MAX_MEMBERS = 128
export const ROOM_TEXT_MAX_CHARS = 4_000
export const ROOM_ATTACHMENTS_MAX = 4
export const ROOM_ATTACHMENT_MAX_BYTES = 25 * 1024 * 1024 - 16
export const ROOM_FILENAME_MAX_CHARS = 255
export const ROOM_MIME_MAX_CHARS = 127
/** Durable local history kept per room (newest last). */
export const ROOM_HISTORY_MAX_ITEMS = 200

export type RoomCode =
  | 'invalid-input'
  | 'absent'
  | 'conflict'
  | 'unauthorised'
  | 'busy'
  | 'storage'
  | 'replay'
  | 'crypto'
  | 'epoch-mismatch'
  | 'capacity'
  | 'restore-required'
  | 'ineligible'
  /** This stored room stopped for good: Core admitted this device again after a removal. */
  | 're-admission-required'
  /** This stored room stopped for good: an older membership change cannot be checked. */
  | 'catch-up-required'
/** The durable stops a room's record can carry; the recovery is a new device. */
export type RoomStop = Extract<RoomCode, 're-admission-required' | 'catch-up-required'>
export const ROOM_STOPS: readonly string[] = ['re-admission-required', 'catch-up-required']
const ROOM_CODES: readonly string[] = [
  'invalid-input',
  'absent',
  'conflict',
  'unauthorised',
  'busy',
  'storage',
  'replay',
  'crypto',
  'epoch-mismatch',
  'capacity',
  'restore-required',
  'ineligible',
  ...ROOM_STOPS,
]

export interface RoomRosterEntry {
  readonly deviceId: string
  readonly publicKey: Uint8Array<ArrayBuffer>
}
export interface RoomPeerPackage extends RoomRosterEntry {
  readonly keyPackage: Uint8Array<ArrayBuffer>
}
export interface RoomEnvelope {
  readonly id: string
  readonly kind: 'application' | 'commit' | 'welcome'
  readonly epoch: number
  readonly sequence: number
  readonly senderDeviceId: string
  readonly ciphertext: Uint8Array<ArrayBuffer>
}
/** Public attachment metadata. The AEAD key and IV stay in the worker. */
export interface RoomAttachmentMeta {
  readonly attachmentId: string
  readonly attachmentRef: string
  readonly name: string
  readonly mime: string
  readonly size: number
}
export interface RoomMessage {
  readonly text: string
  readonly attachments: readonly RoomAttachmentMeta[]
}
export interface RoomHistoryItem {
  readonly sequence: number
  readonly senderDeviceId: string
  readonly own: boolean
  readonly message: RoomMessage
}
export interface RoomPendingCommit {
  readonly id: string
  readonly commitRequestBody: Uint8Array<ArrayBuffer>
  readonly welcome: Uint8Array<ArrayBuffer> | null
}
/**
 * The worker's own record of the change it staged: its ID, the signed request it publishes, and
 * the devices it adds (none for a self-update). Kept beside the room's checkpoint so that a
 * change the engine withholds on restore can still be decided from Core's answer about it.
 */
export interface RoomParkedCommit {
  readonly id: string
  readonly commitRequestBody: Uint8Array<ArrayBuffer>
  readonly targets: readonly RoomRosterEntry[]
}

export type RoomRequest =
  | Readonly<{ op: 'create'; roomId: string }>
  | Readonly<{
      op: 'join'
      roomId: string
      welcome: RoomEnvelope
      roster: readonly RoomRosterEntry[]
    }>
  | Readonly<{ op: 'restore'; roomId: string; roster: readonly RoomRosterEntry[] }>
  | Readonly<{
      op: 'add'
      roomId: string
      peers: readonly RoomPeerPackage[]
      roster: readonly RoomRosterEntry[]
    }>
  /**
   * Stage a self-update commit: the current roster, no proposals and no Welcome. It moves the
   * room to the next epoch, so a claim spent at this epoch can be made again at the next one.
   */
  | Readonly<{ op: 'rotate'; roomId: string; roster: readonly RoomRosterEntry[] }>
  | Readonly<{ op: 'confirm'; roomId: string; pendingCommitId: string; sequence: number }>
  | Readonly<{
      op: 'abort'
      roomId: string
      pendingCommitId: string
      roster: readonly RoomRosterEntry[]
    }>
  | Readonly<{
      op: 'ingest'
      roomId: string
      envelope: RoomEnvelope
      roster: readonly RoomRosterEntry[]
    }>
  | Readonly<{ op: 'acknowledge'; roomId: string; sequence: number }>
  /** Read the room's durable local history (decrypted in the worker). */
  | Readonly<{ op: 'history'; roomId: string }>
  /** The relay accepted this device's send `sendId` at `sequence`: record it in history. */
  | Readonly<{ op: 'record-sent'; roomId: string; sendId: string; sequence: number }>
  | Readonly<{ op: 'seal-attachment'; roomId: string; plaintext: Uint8Array<ArrayBuffer> }>
  | Readonly<{
      op: 'send'
      roomId: string
      text: string
      attachments: readonly RoomAttachmentMeta[]
    }>
  | Readonly<{
      op: 'open-attachment'
      roomId: string
      attachmentId: string
      ciphertext: Uint8Array<ArrayBuffer>
    }>
  | Readonly<{ op: 'close'; roomId: string }>
  /**
   * The room's sealed marks, written only with its checkpoint and bound to its generation: the
   * last confirmed epoch-change sequence and the durable stop, if any.
   */
  | Readonly<{ op: 'marks'; roomId: string }>
  /**
   * Stop this stored room for good, in one transaction with its checkpoint: no tab or restart
   * reads, publishes or sends in it again. `done` only once that record is written.
   */
  | Readonly<{ op: 'halt'; roomId: string; stop: RoomStop }>
  /** The admitted device ID the worker acts as (public; the relay addresses it). */
  | Readonly<{ op: 'identity'; roomId: string }>
export type RoomOp = RoomRequest['op']

export type RoomIngested =
  | Readonly<{ type: 'message'; senderDeviceId: string; message: RoomMessage }>
  | Readonly<{ type: 'epoch'; epoch: number }>
  | Readonly<{ type: 'skipped' }>
export type RoomReply =
  | Readonly<{
      kind: 'state'
      epoch: number
      pendingCommit: RoomPendingCommit | null
      aborted: boolean
    }>
  | Readonly<{ kind: 'marks'; confirmed: number; stop: RoomStop | null }>
  /**
   * The room was restored, but the engine withholds its staged change: the roster given no
   * longer authorises every recipient of the staged epoch, so the change is neither published
   * nor shown. `parked` is the worker's record of that change (`null`: none was kept). The
   * room stays restored, so the change can still be aborted, or restored again and published.
   */
  | Readonly<{ kind: 'withheld'; epoch: number; parked: RoomParkedCommit | null }>
  | Readonly<{ kind: 'ingested'; sequence: number; result: RoomIngested }>
  | Readonly<{
      kind: 'sealed-attachment'
      attachmentId: string
      ciphertext: Uint8Array<ArrayBuffer>
      ciphertextSha256: string
    }>
  | Readonly<{
      kind: 'sent'
      epoch: number
      sendId: string
      sendRequestBody: Uint8Array<ArrayBuffer>
      message: RoomMessage
    }>
  | Readonly<{ kind: 'history'; items: readonly RoomHistoryItem[] }>
  | Readonly<{ kind: 'attachment'; plaintext: Uint8Array<ArrayBuffer> }>
  | Readonly<{ kind: 'done' }>
  /**
   * `signingKey`: canonical base64 of this device's Ed25519 key (as relay rosters carry it);
   * `membershipId`: the membership this device acts for.
   */
  | Readonly<{ kind: 'identity'; deviceId: string; membershipId: string; signingKey: string }>
  | Readonly<{ kind: 'refused'; code: RoomCode }>

const HEX = /^[0-9a-f]{64}$/
const utf8Encoder = new TextEncoder()
const utf8Decoder = new TextDecoder('utf-8', { fatal: true })
const OPS: readonly string[] = [
  'create',
  'join',
  'restore',
  'add',
  'rotate',
  'confirm',
  'abort',
  'ingest',
  'acknowledge',
  'seal-attachment',
  'send',
  'open-attachment',
  'close',
  'identity',
  'history',
  'record-sent',
  'marks',
  'halt',
]
const KINDS: readonly string[] = ['application', 'commit', 'welcome']
/** Canonical padded base64 of a 32-byte Ed25519 public key. */
const SIGNING_KEY = /^[A-Za-z0-9+/]{43}=$/

function array(value: unknown, max: number, min = 0): readonly unknown[] {
  need(Array.isArray(value) && Object.getPrototypeOf(value) === Array.prototype)
  need(value.length >= min && value.length <= max)
  const out: unknown[] = []
  for (let i = 0; i < value.length; i++) {
    const item = Object.getOwnPropertyDescriptor(value, i)
    need(item && 'value' in item)
    out.push(item.value)
  }
  return out
}
function text(value: unknown, max: number, min = 0): string {
  need(typeof value === 'string' && value.length >= min && value.length <= max)
  // Lone surrogates cannot round-trip through UTF-8 and would alter the sealed payload.
  need(utf8Decoder.decode(utf8Encoder.encode(value)) === value)
  return value
}
function label(value: unknown, max: number): string {
  const result = text(value, max, 1)
  for (let i = 0; i < result.length; i++) need(result.charCodeAt(i) >= 32)
  return result
}
export function parseRoomRoster(value: unknown): readonly RoomRosterEntry[] {
  const seen = new Set<string>()
  const roster = array(value, ROOM_MAX_MEMBERS, 1).map((item) => {
    const entry = object(item, ['deviceId', 'publicKey'])
    id(entry.deviceId)
    need(!seen.has(entry.deviceId))
    seen.add(entry.deviceId)
    return Object.freeze({ deviceId: entry.deviceId, publicKey: bytes(entry.publicKey, 32, 32) })
  })
  return Object.freeze(roster)
}
function parsePeers(value: unknown): readonly RoomPeerPackage[] {
  const seen = new Set<string>()
  return Object.freeze(
    array(value, ROOM_MAX_MEMBERS, 1).map((item) => {
      const entry = object(item, ['deviceId', 'publicKey', 'keyPackage'])
      id(entry.deviceId)
      need(!seen.has(entry.deviceId))
      seen.add(entry.deviceId)
      return Object.freeze({
        deviceId: entry.deviceId,
        publicKey: bytes(entry.publicKey, 32, 32),
        keyPackage: bytes(entry.keyPackage, 1, ROOM_KEY_PACKAGE_MAX_BYTES),
      })
    })
  )
}
export function parseRoomEnvelope(value: unknown): RoomEnvelope {
  const e = object(value, ['id', 'kind', 'epoch', 'sequence', 'senderDeviceId', 'ciphertext'])
  id(e.id)
  id(e.senderDeviceId)
  integer(e.epoch, false)
  integer(e.sequence)
  need(typeof e.kind === 'string' && KINDS.includes(e.kind))
  return Object.freeze({
    id: e.id,
    kind: e.kind as RoomEnvelope['kind'],
    epoch: e.epoch,
    sequence: e.sequence,
    senderDeviceId: e.senderDeviceId,
    ciphertext: bytes(e.ciphertext, 16, ROOM_WIRE_MAX_BYTES),
  })
}
const MIME = /^[a-z0-9][a-z0-9!#$&^_.+-]*\/[a-z0-9][a-z0-9!#$&^_.+-]*$/
/** A browser `File.type` as the parser admits it; anything else is opaque bytes. */
export function normaliseRoomMime(value: string): string {
  const mime = value.trim().toLowerCase()
  return mime.length <= ROOM_MIME_MAX_CHARS && MIME.test(mime) ? mime : 'application/octet-stream'
}
/** A browser file name without control characters, within the parser's bound. */
export function normaliseRoomFileName(value: string): string {
  let name = ''
  for (const char of value) if ((char.codePointAt(0) ?? 0) >= 32) name += char
  name = name.slice(0, ROOM_FILENAME_MAX_CHARS)
  // Never end on a lone high surrogate after slicing.
  if (/[\ud800-\udbff]$/.test(name)) name = name.slice(0, -1)
  return name.length > 0 ? name : 'file'
}
export function parseRoomAttachmentMeta(value: unknown): RoomAttachmentMeta {
  const a = object(value, ['attachmentId', 'attachmentRef', 'name', 'mime', 'size'])
  id(a.attachmentId)
  id(a.attachmentRef)
  integer(a.size)
  need(a.size <= ROOM_ATTACHMENT_MAX_BYTES)
  const mime = label(a.mime, ROOM_MIME_MAX_CHARS)
  need(MIME.test(mime))
  return Object.freeze({
    attachmentId: a.attachmentId,
    attachmentRef: a.attachmentRef,
    name: label(a.name, ROOM_FILENAME_MAX_CHARS),
    mime,
    size: a.size,
  })
}
function attachments(value: unknown): readonly RoomAttachmentMeta[] {
  const seen = new Set<string>()
  return Object.freeze(
    array(value, ROOM_ATTACHMENTS_MAX).map((item) => {
      const meta = parseRoomAttachmentMeta(item)
      need(!seen.has(meta.attachmentId))
      seen.add(meta.attachmentId)
      return meta
    })
  )
}
export function parseRoomMessage(value: unknown): RoomMessage {
  const m = object(value, ['text', 'attachments'])
  const result = Object.freeze({
    text: text(m.text, ROOM_TEXT_MAX_CHARS),
    attachments: attachments(m.attachments),
  })
  need(result.text.length > 0 || result.attachments.length > 0)
  return result
}

/** Strict history list: unique, strictly increasing sequences, at most the retained bound. */
export function parseRoomHistory(value: unknown): readonly RoomHistoryItem[] {
  let previous = 0
  return Object.freeze(
    array(value, ROOM_HISTORY_MAX_ITEMS).map((item) => {
      const r = object(item, ['sequence', 'senderDeviceId', 'own', 'message'])
      integer(r.sequence)
      need(r.sequence > previous)
      previous = r.sequence
      id(r.senderDeviceId)
      need(typeof r.own === 'boolean')
      return Object.freeze({
        sequence: r.sequence,
        senderDeviceId: r.senderDeviceId,
        own: r.own,
        message: parseRoomMessage(r.message),
      })
    })
  )
}

export function parseRoomRequest(value: unknown): RoomRequest {
  need(value !== null && typeof value === 'object')
  const opField = Object.getOwnPropertyDescriptor(value, 'op')
  need(opField && 'value' in opField && typeof opField.value === 'string')
  const op = opField.value
  need(OPS.includes(op))
  switch (op) {
    case 'halt': {
      const r = object(value, ['op', 'roomId', 'stop'])
      id(r.roomId)
      need(typeof r.stop === 'string' && ROOM_STOPS.includes(r.stop))
      return Object.freeze({ op, roomId: r.roomId, stop: r.stop as RoomStop })
    }
    case 'create':
    case 'close':
    case 'history':
    case 'marks':
    case 'identity': {
      const r = object(value, ['op', 'roomId'])
      id(r.roomId)
      return Object.freeze({ op, roomId: r.roomId })
    }
    case 'join': {
      const r = object(value, ['op', 'roomId', 'welcome', 'roster'])
      id(r.roomId)
      const welcome = parseRoomEnvelope(r.welcome)
      need(welcome.kind === 'welcome')
      return Object.freeze({ op, roomId: r.roomId, welcome, roster: parseRoomRoster(r.roster) })
    }
    case 'restore': {
      const r = object(value, ['op', 'roomId', 'roster'])
      id(r.roomId)
      return Object.freeze({ op, roomId: r.roomId, roster: parseRoomRoster(r.roster) })
    }
    case 'add': {
      const r = object(value, ['op', 'roomId', 'peers', 'roster'])
      id(r.roomId)
      return Object.freeze({
        op,
        roomId: r.roomId,
        peers: parsePeers(r.peers),
        roster: parseRoomRoster(r.roster),
      })
    }
    case 'rotate': {
      const r = object(value, ['op', 'roomId', 'roster'])
      id(r.roomId)
      return Object.freeze({ op, roomId: r.roomId, roster: parseRoomRoster(r.roster) })
    }
    case 'confirm': {
      const r = object(value, ['op', 'roomId', 'pendingCommitId', 'sequence'])
      id(r.roomId)
      id(r.pendingCommitId)
      integer(r.sequence)
      return Object.freeze({
        op,
        roomId: r.roomId,
        pendingCommitId: r.pendingCommitId,
        sequence: r.sequence,
      })
    }
    case 'abort': {
      const r = object(value, ['op', 'roomId', 'pendingCommitId', 'roster'])
      id(r.roomId)
      id(r.pendingCommitId)
      return Object.freeze({
        op,
        roomId: r.roomId,
        pendingCommitId: r.pendingCommitId,
        roster: parseRoomRoster(r.roster),
      })
    }
    case 'ingest': {
      const r = object(value, ['op', 'roomId', 'envelope', 'roster'])
      id(r.roomId)
      return Object.freeze({
        op,
        roomId: r.roomId,
        envelope: parseRoomEnvelope(r.envelope),
        roster: parseRoomRoster(r.roster),
      })
    }
    case 'acknowledge': {
      const r = object(value, ['op', 'roomId', 'sequence'])
      id(r.roomId)
      integer(r.sequence)
      return Object.freeze({ op, roomId: r.roomId, sequence: r.sequence })
    }
    case 'record-sent': {
      const r = object(value, ['op', 'roomId', 'sendId', 'sequence'])
      id(r.roomId)
      id(r.sendId)
      integer(r.sequence)
      return Object.freeze({ op, roomId: r.roomId, sendId: r.sendId, sequence: r.sequence })
    }
    case 'seal-attachment': {
      const r = object(value, ['op', 'roomId', 'plaintext'])
      id(r.roomId)
      return Object.freeze({
        op,
        roomId: r.roomId,
        plaintext: bytes(r.plaintext, 1, ROOM_ATTACHMENT_MAX_BYTES),
      })
    }
    case 'send': {
      const r = object(value, ['op', 'roomId', 'text', 'attachments'])
      id(r.roomId)
      const message = parseRoomMessage({ text: r.text, attachments: r.attachments })
      return Object.freeze({ op, roomId: r.roomId, ...message })
    }
    default: {
      const r = object(value, ['op', 'roomId', 'attachmentId', 'ciphertext'])
      id(r.roomId)
      id(r.attachmentId)
      return Object.freeze({
        op: 'open-attachment',
        roomId: r.roomId,
        attachmentId: r.attachmentId,
        ciphertext: bytes(r.ciphertext, 17, ROOM_ATTACHMENT_MAX_BYTES + 16),
      })
    }
  }
}

function pendingCommit(value: unknown): RoomPendingCommit | null {
  if (value === null) return null
  const p = object(value, ['id', 'commitRequestBody', 'welcome'])
  id(p.id)
  return Object.freeze({
    id: p.id,
    commitRequestBody: bytes(p.commitRequestBody, 2, ROOM_COMMIT_BODY_MAX_BYTES),
    welcome: p.welcome === null ? null : bytes(p.welcome, 16, ROOM_WIRE_MAX_BYTES),
  })
}
function parked(value: unknown): RoomParkedCommit | null {
  if (value === null) return null
  const p = object(value, ['id', 'commitRequestBody', 'targets'])
  id(p.id)
  need(Array.isArray(p.targets))
  return Object.freeze({
    id: p.id,
    commitRequestBody: bytes(p.commitRequestBody, 2, ROOM_COMMIT_BODY_MAX_BYTES),
    targets: p.targets.length === 0 ? Object.freeze([]) : parseRoomRoster(p.targets),
  })
}
function ingested(value: unknown): RoomIngested {
  need(value !== null && typeof value === 'object')
  const type = Object.getOwnPropertyDescriptor(value, 'type')
  need(type && 'value' in type)
  if (type.value === 'skipped') {
    object(value, ['type'])
    return Object.freeze({ type: 'skipped' })
  }
  if (type.value === 'epoch') {
    const r = object(value, ['type', 'epoch'])
    integer(r.epoch, false)
    return Object.freeze({ type: 'epoch', epoch: r.epoch })
  }
  need(type.value === 'message')
  const r = object(value, ['type', 'senderDeviceId', 'message'])
  id(r.senderDeviceId)
  return Object.freeze({
    type: 'message',
    senderDeviceId: r.senderDeviceId,
    message: parseRoomMessage(r.message),
  })
}

/** Strict reply parser used on the page side of the port. */
export function parseRoomReply(value: unknown): RoomReply {
  need(value !== null && typeof value === 'object')
  const kind = Object.getOwnPropertyDescriptor(value, 'kind')
  need(kind && 'value' in kind)
  switch (kind.value) {
    case 'state': {
      const r = object(value, ['kind', 'epoch', 'pendingCommit', 'aborted'])
      integer(r.epoch, false)
      need(typeof r.aborted === 'boolean')
      return Object.freeze({
        kind: 'state',
        epoch: r.epoch,
        pendingCommit: pendingCommit(r.pendingCommit),
        aborted: r.aborted,
      })
    }
    case 'marks': {
      const r = object(value, ['kind', 'confirmed', 'stop'])
      integer(r.confirmed, false)
      need(r.stop === null || (typeof r.stop === 'string' && ROOM_STOPS.includes(r.stop)))
      return Object.freeze({
        kind: 'marks',
        confirmed: r.confirmed,
        stop: r.stop as RoomStop | null,
      })
    }
    case 'withheld': {
      const r = object(value, ['kind', 'epoch', 'parked'])
      integer(r.epoch, false)
      return Object.freeze({ kind: 'withheld', epoch: r.epoch, parked: parked(r.parked) })
    }
    case 'ingested': {
      const r = object(value, ['kind', 'sequence', 'result'])
      integer(r.sequence)
      return Object.freeze({ kind: 'ingested', sequence: r.sequence, result: ingested(r.result) })
    }
    case 'sealed-attachment': {
      const r = object(value, ['kind', 'attachmentId', 'ciphertext', 'ciphertextSha256'])
      id(r.attachmentId)
      need(typeof r.ciphertextSha256 === 'string' && HEX.test(r.ciphertextSha256))
      return Object.freeze({
        kind: 'sealed-attachment',
        attachmentId: r.attachmentId,
        ciphertext: bytes(r.ciphertext, 17, ROOM_ATTACHMENT_MAX_BYTES + 16),
        ciphertextSha256: r.ciphertextSha256,
      })
    }
    case 'sent': {
      const r = object(value, ['kind', 'epoch', 'sendId', 'sendRequestBody', 'message'])
      integer(r.epoch, false)
      id(r.sendId)
      return Object.freeze({
        kind: 'sent',
        epoch: r.epoch,
        sendId: r.sendId,
        sendRequestBody: bytes(r.sendRequestBody, 2, ROOM_SEND_BODY_MAX_BYTES),
        message: parseRoomMessage(r.message),
      })
    }
    case 'attachment': {
      const r = object(value, ['kind', 'plaintext'])
      return Object.freeze({
        kind: 'attachment',
        plaintext: bytes(r.plaintext, 1, ROOM_ATTACHMENT_MAX_BYTES),
      })
    }
    case 'done':
      object(value, ['kind'])
      return Object.freeze({ kind: 'done' })
    case 'identity': {
      const r = object(value, ['kind', 'deviceId', 'membershipId', 'signingKey'])
      id(r.deviceId)
      id(r.membershipId)
      need(typeof r.signingKey === 'string' && SIGNING_KEY.test(r.signingKey))
      return Object.freeze({
        kind: 'identity',
        deviceId: r.deviceId,
        membershipId: r.membershipId,
        signingKey: r.signingKey,
      })
    }
    case 'history': {
      const r = object(value, ['kind', 'items'])
      return Object.freeze({ kind: 'history', items: parseRoomHistory(r.items) })
    }
    default: {
      need(kind.value === 'refused')
      const r = object(value, ['kind', 'code'])
      need(typeof r.code === 'string' && ROOM_CODES.includes(r.code))
      return Object.freeze({ kind: 'refused', code: r.code as RoomCode })
    }
  }
}
