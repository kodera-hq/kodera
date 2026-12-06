// Core confidential relay over HTTP. Everything handled here is public: exact device-signed
// request bytes, opaque MLS ciphertext, sequence numbers and the current device roster.
// Plaintext and keys never reach this module.
import { ApiProblem, coreApi } from '../../api/client'
import { getFromStorage } from '../messaging/attachments/storageTransport'
import { uploadAttachment } from '../messaging/attachments/uploadAttachment'
import type { RoomEnvelope, RoomRosterEntry } from './confidential-room-protocol'

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
const B64 = /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/
const HEX = /^[0-9a-f]{64}$/
const MAX_SAFE = Number.MAX_SAFE_INTEGER
const decoder = new TextDecoder('utf-8', { fatal: true })

/** A download address Core issued: https only, no credentials in it (as `MessageAttachments`). */
function safeDownloadUrl(value: unknown): string | null {
  if (typeof value !== 'string') return null
  try {
    const url = new URL(value)
    if (url.protocol !== 'https:' || url.username !== '' || url.password !== '') return null
    return url.href
  } catch {
    return null
  }
}

export class ConfidentialRelayResponseError extends Error {
  constructor() {
    super('Unexpected confidential relay response.')
    this.name = 'ConfidentialRelayResponseError'
  }
}
function need(value: unknown): asserts value {
  if (!value) throw new ConfidentialRelayResponseError()
}
function record(value: unknown, keys: readonly string[], optional: readonly string[] = []) {
  need(value !== null && typeof value === 'object' && !Array.isArray(value))
  const actual = Object.keys(value)
  need(actual.every((key) => keys.includes(key) || optional.includes(key)))
  need(keys.every((key) => actual.includes(key)))
  return value as Record<string, unknown>
}
function uuid(value: unknown): string {
  need(typeof value === 'string' && UUID.test(value))
  return value
}
function integer(value: unknown, minimum = 0): number {
  need(typeof value === 'number' && Number.isSafeInteger(value) && value >= minimum)
  need(value <= MAX_SAFE)
  return value
}
/** Canonical padded standard base64 within `[minimum, maximum]` decoded bytes. */
export function base64Bytes(
  value: unknown,
  minimum: number,
  maximum: number
): Uint8Array<ArrayBuffer> {
  need(typeof value === 'string' && B64.test(value))
  const binary = atob(value)
  need(binary.length >= minimum && binary.length <= maximum)
  const out = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i++) out[i] = binary.charCodeAt(i)
  need(base64(out) === value)
  return out
}
export function base64(value: Uint8Array): string {
  let binary = ''
  for (let i = 0; i < value.length; i += 0x8000)
    binary += String.fromCharCode(...value.subarray(i, i + 0x8000))
  return btoa(binary)
}
function idempotency(value: string): string {
  if (!UUID.test(value)) throw new Error('Invalid idempotency key.')
  return value
}
/** Signed bodies are sent verbatim: Core verifies the device signature over these bytes. */
function signedJson(body: Uint8Array, max: number): { parsed: object; text: string } {
  if (body.byteLength < 2 || body.byteLength > max) throw new Error('Invalid signed request.')
  const text = decoder.decode(body)
  const parsed: unknown = JSON.parse(text)
  if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed))
    throw new Error('Invalid signed request.')
  return { parsed, text }
}

export interface ConfidentialRoomCreated {
  readonly roomId: string
  readonly epoch: 0
  readonly deviceIds: readonly string[]
}
export interface ConfidentialKeyPackageClaim {
  readonly deviceId: string
  readonly publicKey: Uint8Array<ArrayBuffer>
  readonly keyPackage: Uint8Array<ArrayBuffer>
  readonly epoch: number
}
export interface ConfidentialEpochCommitted {
  readonly epoch: number
  readonly commitEnvelopeId: string
  readonly commitSequence: number
  readonly headSequence: number
  /**
   * The roster Core admitted with this commit. Absent when Core answers an accepted commit again
   * without roster evidence for it: the client then relies on its own staged commit, which
   * `commitSha256` binds. Never a roster Core did not admit.
   */
  readonly deviceIds?: readonly string[]
  /** SHA-256 of the commit ciphertext Core accepted: the client confirms only its own. */
  readonly commitSha256: string
}
/** The signed request an outcome read presents, and the operation it names. */
export type ConfidentialOperationKind = 'commit' | 'claim'
/**
 * Core's durable answer about one signed commit or claim of this device, for the exact request
 * presented: `accepted` (with what it accepted), `refused` (Core recorded a refusal of it, with
 * its status, or the room passed its epoch without accepting it, so it never can be), or
 * `unknown`: Core's uniform 404, which it gives when it knows nothing about those bytes for this
 * device (it may yet accept them) and for a proof it does not take. It decides nothing.
 * Every answer names the operation and the request epoch it is about, so the caller acts only
 * on an answer about the request it asked about.
 */
export type ConfidentialOperationOutcome = {
  readonly operation: ConfidentialOperationKind
  readonly requestEpoch: number
} & (
  | {
      readonly outcome: 'accepted'
      /** The room's epoch when Core answered. */
      readonly roomEpoch: number
      readonly operation: 'commit'
      readonly epoch: number
      readonly commitSequence: number
      readonly commitSha256: string
    }
  | {
      readonly outcome: 'accepted'
      readonly roomEpoch: number
      readonly operation: 'claim'
      readonly epoch: number
      readonly targetDeviceId: string
    }
  | {
      readonly outcome: 'refused'
      /**
       * The room's epoch when Core answered: a derived `superseded` decides only when it is
       * past the request's epoch.
       */
      readonly roomEpoch: number
      readonly reason: 'refused' | 'superseded'
      /** The recorded refusal's HTTP status (`null` for `superseded`); never 429. */
      readonly status: number | null
    }
  | { readonly outcome: 'unknown' }
)
export interface ConfidentialEnvelopeAccepted {
  readonly envelopeId: string
  readonly sequence: number
  readonly epoch: number
}
/** A roster member with its canonical base64 signing key (for verification comparison). */
export type RelayRosterEntry = RoomRosterEntry & { readonly signingKey: string }
/**
 * A feed envelope. A commit or Welcome carries, when Core recorded it, the roster Core accepted
 * at that envelope's epoch: a member catching up over several membership changes checks each
 * one against the devices the room really had then, not against the head roster.
 */
export interface RelayEnvelope extends RoomEnvelope {
  readonly roster?: readonly RelayRosterEntry[]
}
export interface ConfidentialEnvelopePage {
  readonly roomId: string
  readonly epoch: number
  readonly rekeyRequired: boolean
  readonly hasMore: boolean
  readonly nextAfter: number
  /** Current (head) roster. */
  readonly devices: readonly RelayRosterEntry[]
  readonly envelopes: readonly RelayEnvelope[]
}
/** The envelope as the device worker accepts it (the roster travels as its own field). */
export function workerEnvelope(envelope: RelayEnvelope): RoomEnvelope {
  return Object.freeze({
    id: envelope.id,
    kind: envelope.kind,
    epoch: envelope.epoch,
    sequence: envelope.sequence,
    senderDeviceId: envelope.senderDeviceId,
    ciphertext: envelope.ciphertext,
  })
}

export function parseConfidentialRoomCreated(value: unknown): ConfidentialRoomCreated {
  const r = record(value, ['roomId', 'algorithm', 'epoch', 'deviceIds'])
  need(r.algorithm === 'io.kodera.mls.v1' && r.epoch === 0)
  need(Array.isArray(r.deviceIds) && r.deviceIds.length === 1)
  return Object.freeze({
    roomId: uuid(r.roomId),
    epoch: 0,
    deviceIds: Object.freeze(r.deviceIds.map(uuid)),
  })
}
export function parseConfidentialKeyPackageClaim(value: unknown): ConfidentialKeyPackageClaim {
  const r = record(value, ['keyPackageId', 'deviceId', 'signingKey', 'keyPackage', 'epoch'])
  uuid(r.keyPackageId)
  return Object.freeze({
    deviceId: uuid(r.deviceId),
    publicKey: base64Bytes(r.signingKey, 32, 32),
    keyPackage: base64Bytes(r.keyPackage, 1, 16_384),
    epoch: integer(r.epoch),
  })
}
function deviceIds(value: unknown): readonly string[] {
  need(Array.isArray(value) && value.length >= 1 && value.length <= 128)
  const ids = value.map(uuid)
  need(new Set(ids).size === ids.length)
  return Object.freeze(ids)
}
export function parseConfidentialEpochCommitted(value: unknown): ConfidentialEpochCommitted {
  const r = record(
    value,
    ['epoch', 'commitEnvelopeId', 'commitSequence', 'headSequence', 'commitSha256'],
    ['deviceIds']
  )
  need(typeof r.commitSha256 === 'string' && HEX.test(r.commitSha256))
  const commitSequence = integer(r.commitSequence, 1)
  const headSequence = integer(r.headSequence, 1)
  need(headSequence >= commitSequence)
  return Object.freeze({
    epoch: integer(r.epoch, 1),
    commitEnvelopeId: uuid(r.commitEnvelopeId),
    commitSequence,
    headSequence,
    ...(r.deviceIds === undefined ? {} : { deviceIds: deviceIds(r.deviceIds) }),
    commitSha256: r.commitSha256,
  })
}
export function parseConfidentialEnvelopeAccepted(value: unknown): ConfidentialEnvelopeAccepted {
  const r = record(value, ['envelopeId', 'sequence', 'epoch'])
  return Object.freeze({
    envelopeId: uuid(r.envelopeId),
    sequence: integer(r.sequence, 1),
    epoch: integer(r.epoch),
  })
}
function relayRoster(value: unknown): readonly RelayRosterEntry[] {
  need(Array.isArray(value) && value.length >= 1 && value.length <= 128)
  const seen = new Set<string>()
  return Object.freeze(
    value.map((item: unknown) => {
      const d = record(item, ['deviceId', 'signingKey'])
      const deviceId = uuid(d.deviceId)
      need(!seen.has(deviceId))
      seen.add(deviceId)
      const publicKey = base64Bytes(d.signingKey, 32, 32)
      return Object.freeze({ deviceId, publicKey, signingKey: d.signingKey as string })
    })
  )
}
export function parseConfidentialEnvelopePage(
  value: unknown,
  roomId: string,
  after: number
): ConfidentialEnvelopePage {
  const r = record(value, [
    'roomId',
    'algorithm',
    'epoch',
    'rekeyRequired',
    'hasMore',
    'nextAfter',
    'devices',
    'envelopes',
  ])
  need(r.roomId === roomId && r.algorithm === 'io.kodera.mls.v1')
  need(typeof r.rekeyRequired === 'boolean' && typeof r.hasMore === 'boolean')
  need(Array.isArray(r.envelopes) && r.envelopes.length <= 100)
  const devices = relayRoster(r.devices)
  let previous = after
  const envelopes = r.envelopes.map((item: unknown): RelayEnvelope => {
    const e = record(
      item,
      ['id', 'kind', 'epoch', 'sequence', 'senderDeviceId', 'ciphertext'],
      ['roster']
    )
    need(e.kind === 'application' || e.kind === 'commit' || e.kind === 'welcome')
    // Only membership envelopes carry a roster.
    need(e.roster === undefined || e.kind !== 'application')
    const sequence = integer(e.sequence, 1)
    // The relay is an ordered feed: strictly increasing and past the requested cursor.
    need(sequence > previous)
    previous = sequence
    return Object.freeze({
      id: uuid(e.id),
      kind: e.kind,
      epoch: integer(e.epoch),
      sequence,
      senderDeviceId: uuid(e.senderDeviceId),
      ciphertext: base64Bytes(e.ciphertext, 16, 262_144),
      ...(e.roster === undefined ? {} : { roster: relayRoster(e.roster) }),
    })
  })
  // The cursor is exactly the last envelope served (or unchanged on an empty page): a larger
  // value would skip envelopes this device never read.
  const nextAfter = integer(r.nextAfter)
  need(nextAfter === previous)
  return Object.freeze({
    roomId,
    epoch: integer(r.epoch),
    rekeyRequired: r.rekeyRequired,
    hasMore: r.hasMore,
    nextAfter,
    devices,
    envelopes: Object.freeze(envelopes),
  })
}

export async function createConfidentialRelayRoom(
  organisationId: string,
  signedBody: Uint8Array,
  idempotencyKey: string
): Promise<ConfidentialRoomCreated> {
  const { parsed, text } = signedJson(signedBody, 4096)
  const { data } = await coreApi().POST('/organisations/{organisation_id}/confidential/rooms', {
    params: {
      path: { organisation_id: organisationId },
      header: { 'Idempotency-Key': idempotency(idempotencyKey) },
    },
    body: parsed as never,
    bodySerializer: () => text,
  })
  return parseConfidentialRoomCreated(data)
}

export async function claimConfidentialRoomKeyPackage(
  organisationId: string,
  roomId: string,
  signedBody: Uint8Array,
  idempotencyKey: string
): Promise<ConfidentialKeyPackageClaim> {
  const { parsed, text } = signedJson(signedBody, 4096)
  const { data } = await coreApi().POST(
    '/organisations/{organisation_id}/confidential/rooms/{room_id}/key-packages/claims',
    {
      params: {
        path: { organisation_id: organisationId, room_id: uuid(roomId) },
        header: { 'Idempotency-Key': idempotency(idempotencyKey) },
      },
      body: parsed as never,
      bodySerializer: () => text,
    }
  )
  return parseConfidentialKeyPackageClaim(data)
}

export async function commitConfidentialRoomEpoch(
  organisationId: string,
  roomId: string,
  signedBody: Uint8Array,
  idempotencyKey: string
): Promise<ConfidentialEpochCommitted> {
  const { parsed, text } = signedJson(signedBody, 786_432)
  const { data } = await coreApi().POST(
    '/organisations/{organisation_id}/confidential/rooms/{room_id}/commits',
    {
      params: {
        path: { organisation_id: organisationId, room_id: uuid(roomId) },
        header: { 'Idempotency-Key': idempotency(idempotencyKey) },
      },
      body: parsed as never,
      bodySerializer: () => text,
    }
  )
  return parseConfidentialEpochCommitted(data)
}

export function parseConfidentialOperationOutcome(
  value: unknown,
  operationId: string
): ConfidentialOperationOutcome {
  const r = record(
    value,
    ['idempotencyKey', 'roomEpoch', 'outcome', 'operation', 'requestEpoch'],
    [
      'epoch',
      'commitSequence',
      'commitSha256',
      'targetDeviceId',
      'keyPackageId',
      'reason',
      'status',
    ]
  )
  need(uuid(r.idempotencyKey) === operationId)
  need(r.operation === 'commit' || r.operation === 'claim')
  const about = {
    operation: r.operation,
    requestEpoch: integer(r.requestEpoch),
    roomEpoch: integer(r.roomEpoch),
  } as const
  if (r.outcome === 'accepted' && r.operation === 'commit') {
    need(typeof r.commitSha256 === 'string' && HEX.test(r.commitSha256))
    return Object.freeze({
      ...about,
      outcome: 'accepted',
      operation: 'commit',
      epoch: integer(r.epoch, 1),
      commitSequence: integer(r.commitSequence, 1),
      commitSha256: r.commitSha256,
    })
  }
  if (r.outcome === 'accepted' && r.operation === 'claim') {
    uuid(r.keyPackageId)
    return Object.freeze({
      ...about,
      outcome: 'accepted',
      operation: 'claim',
      epoch: integer(r.epoch),
      targetDeviceId: uuid(r.targetDeviceId),
    })
  }
  if (r.outcome === 'refused' && r.reason === 'refused') {
    const status = integer(r.status, 400)
    // Core never records a 429: a refusal it cannot keep is not given. Such an answer is not
    // a recorded refusal and decides nothing.
    need(status <= 499 && status !== 429)
    return Object.freeze({ ...about, outcome: 'refused', reason: 'refused', status })
  }
  if (r.outcome === 'refused') {
    // Only through a commit Core holds for the next epoch: the room is past the request's.
    need(r.reason === 'superseded' && r.status === undefined)
    need(about.roomEpoch > about.requestEpoch)
    return Object.freeze({ ...about, outcome: 'refused', reason: 'superseded', status: null })
  }
  // Core says it knows nothing with a 404, never with a body.
  throw new ConfidentialRelayResponseError()
}

/**
 * What Core holds about this device's signed commit or claim, sent under `operationId`. The
 * read presents the exact signed request, so Core checks it is this device's own and answers
 * about those bytes; nothing in the read names a device or an epoch apart from them.
 */
export async function readConfidentialOperation(
  organisationId: string,
  roomId: string,
  operationId: string,
  operation: 'commit-epoch' | 'claim-key-package',
  signedBody: Uint8Array,
  signal?: AbortSignal
): Promise<ConfidentialOperationOutcome> {
  const { parsed, text } = signedJson(signedBody, 786_432)
  const about = {
    operation: operation === 'commit-epoch' ? 'commit' : 'claim',
    requestEpoch: integer((parsed as { epoch?: unknown }).epoch),
  } as const
  let data: unknown
  try {
    ;({ data } = await coreApi().POST(
      '/organisations/{organisation_id}/confidential/rooms/{room_id}/operations/{operation_id}',
      {
        params: {
          path: {
            organisation_id: organisationId,
            room_id: uuid(roomId),
            operation_id: idempotency(operationId),
          },
        },
        body: { operation, request: parsed } as never,
        // The signed request crosses as the exact bytes the device signed.
        bodySerializer: () => `{"operation":${JSON.stringify(operation)},"request":${text}}`,
        ...(signal ? { signal } : {}),
      }
    ))
  } catch (error) {
    // Core's uniform answer when it knows nothing about these bytes for this device.
    if (error instanceof ApiProblem && error.status === 404)
      return Object.freeze({ ...about, outcome: 'unknown' })
    throw error
  }
  return parseConfidentialOperationOutcome(data, operationId)
}

export async function sendConfidentialRoomEnvelope(
  organisationId: string,
  roomId: string,
  signedBody: Uint8Array,
  idempotencyKey: string
): Promise<ConfidentialEnvelopeAccepted> {
  const { parsed, text } = signedJson(signedBody, 120_000)
  const { data } = await coreApi().POST(
    '/organisations/{organisation_id}/confidential/rooms/{room_id}/envelopes',
    {
      params: {
        path: { organisation_id: organisationId, room_id: uuid(roomId) },
        header: { 'Idempotency-Key': idempotency(idempotencyKey) },
      },
      body: parsed as never,
      bodySerializer: () => text,
    }
  )
  return parseConfidentialEnvelopeAccepted(data)
}

export async function listConfidentialRoomEnvelopes(
  organisationId: string,
  roomId: string,
  deviceId: string,
  after: number,
  signal?: AbortSignal
): Promise<ConfidentialEnvelopePage> {
  const { data } = await coreApi().GET(
    '/organisations/{organisation_id}/confidential/rooms/{room_id}/envelopes',
    {
      params: {
        path: { organisation_id: organisationId, room_id: uuid(roomId) },
        query: { deviceId: uuid(deviceId), after: integer(after) },
      },
      ...(signal ? { signal } : {}),
    }
  )
  return parseConfidentialEnvelopePage(data, roomId, after)
}

/**
 * Stores attachment ciphertext under an opaque name and content type; the real name, type
 * and key travel only inside the encrypted room message.
 */
export async function uploadConfidentialCiphertext(
  organisationId: string,
  channelId: string,
  ciphertext: Uint8Array<ArrayBuffer>,
  ciphertextSha256: string,
  signal?: AbortSignal
): Promise<string> {
  if (!HEX.test(ciphertextSha256)) throw new Error('Invalid ciphertext digest.')
  const blob = new Blob([ciphertext], { type: 'application/octet-stream' })
  const stored = await uploadAttachment({
    organisationId,
    file: blob,
    checked: {
      ok: true,
      filename: `${crypto.randomUUID()}.bin`,
      contentType: 'application/octet-stream',
      sizeBytes: ciphertext.byteLength,
    },
    channelId: uuid(channelId),
    ...(signal ? { signal } : {}),
  })
  need(stored.sha256 === ciphertextSha256 && stored.sizeBytes === ciphertext.byteLength)
  return uuid(stored.id)
}

export async function downloadConfidentialCiphertext(
  organisationId: string,
  attachmentRef: string,
  expectedBytes: number,
  signal?: AbortSignal
): Promise<Uint8Array<ArrayBuffer>> {
  const { data } = await coreApi().GET(
    '/organisations/{organisation_id}/workspace/attachments/{attachment_id}',
    {
      params: { path: { organisation_id: organisationId, attachment_id: uuid(attachmentRef) } },
      ...(signal ? { signal } : {}),
    }
  )
  need(data?.sizeBytes === expectedBytes)
  const href = safeDownloadUrl(data.downloadUrl)
  need(href)
  const response = await getFromStorage(href, {
    credentials: 'omit',
    referrerPolicy: 'no-referrer',
    mode: 'cors',
    ...(signal ? { signal } : {}),
  })
  need(response.ok)
  const out = new Uint8Array(await response.arrayBuffer())
  need(out.byteLength === expectedBytes)
  return out
}
