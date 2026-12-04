// Core verification-bundle publication and confidential room discovery. Everything handled here is
// public: exact device-signed request bytes, public keys, signatures and server-accepted epochs.
import { ApiProblem, coreApi } from '../../api/client'
import type { Middleware } from 'openapi-fetch'

export interface DiscoveredVerificationBundle {
  readonly deviceId: string
  readonly revision: number
  readonly masterKey: string
  readonly selfSigningKey: string
  readonly crossSigningSignature: string
  readonly deviceSignature: string
  readonly signature: string
  readonly signingKey: string
  readonly membershipId: string
}
export interface ConfidentialRoomDiscovery {
  readonly roomId: string
  readonly channelId: string
  readonly epoch: number
  readonly algorithm: 'io.kodera.mls.v1'
  readonly rekeyRequired: boolean
  readonly deviceIds: readonly string[]
  readonly commitSequence: number
  readonly commitDigest: string
  readonly acceptedAt: string
  readonly verificationBundles: readonly DiscoveredVerificationBundle[]
}
/**
 * `signed`: both bundle signatures verify for this tenant, member, device and signing key; this
 * proves key possession only. People still compare the security code over a trusted channel.
 */
export type DiscoveredDeviceState = 'signed' | 'missing' | 'invalid'
export interface DiscoveredDevice {
  readonly deviceId: string
  readonly state: DiscoveredDeviceState
  readonly revision: number | null
  readonly code: readonly string[] | null
}
export interface PublishedVerification {
  readonly deviceId: string
  readonly revision: number
}
export interface SignedVerificationBundle {
  readonly deviceId: string
  readonly revision: number
  readonly masterKey: string
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
const B64 = /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/
const SHA256_HEX = /^[0-9a-f]{64}$/
const MAX_DISCOVERED_DEVICES = 512
const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { fatal: true })

export class ConfidentialVerificationConflictError extends ApiProblem {
  readonly nextRevision: number | null

  constructor(problem: ApiProblem, nextRevision: number | null) {
    super({
      type: problem.type,
      status: problem.status,
      title: problem.title,
      detail: problem.detail,
      requestId: problem.requestId,
      errors: problem.errors,
      allowedStates: problem.allowedStates,
      retryAfterS: problem.retryAfterS,
      currentEtag: problem.currentEtag,
      suggestions: problem.suggestions,
    })
    this.name = 'ConfidentialVerificationConflictError'
    this.nextRevision = nextRevision
  }
}

function malformed(): never {
  throw new Error('Malformed confidential discovery data.')
}
function exactObject(value: unknown, keys: readonly string[]): Record<string, unknown> {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) malformed()
  const record = value as Record<string, unknown>
  const actual = Object.keys(record)
  if (actual.length !== keys.length || !actual.every((key) => keys.includes(key))) malformed()
  return record
}
function uuid(value: unknown): string {
  if (typeof value !== 'string' || !UUID.test(value)) malformed()
  return value
}
function counter(value: unknown, minimum: number): number {
  if (typeof value !== 'number' || !Number.isSafeInteger(value) || value < minimum) malformed()
  return value
}
function bytes(value: unknown, length: number): Uint8Array<ArrayBuffer> {
  if (typeof value !== 'string' || value.length % 4 !== 0 || !B64.test(value)) malformed()
  const binary = atob(value)
  if (binary.length !== length) malformed()
  const out = new Uint8Array(length)
  for (let i = 0; i < length; i++) out[i] = binary.charCodeAt(i)
  return out
}
function key(value: unknown): string {
  bytes(value, 32)
  return value as string
}
function signature(value: unknown): string {
  bytes(value, 64)
  return value as string
}
function positiveHeader(raw: string | null): number | null {
  if (!raw || !/^[1-9][0-9]{0,15}$/.test(raw)) return null
  const parsed = Number.parseInt(raw, 10)
  return Number.isSafeInteger(parsed) ? parsed : null
}

const BUNDLE_KEYS = [
  'deviceId',
  'revision',
  'masterKey',
  'selfSigningKey',
  'crossSigningSignature',
  'deviceSignature',
  'signature',
  'signingKey',
  'membershipId',
]
const DISCOVERY_KEYS = [
  'roomId',
  'channelId',
  'epoch',
  'algorithm',
  'rekeyRequired',
  'deviceIds',
  'commitSequence',
  'commitDigest',
  'acceptedAt',
  'verificationBundles',
]

export function parseConfidentialRoomDiscovery(value: unknown): ConfidentialRoomDiscovery {
  const record = exactObject(value, DISCOVERY_KEYS)
  if (record.algorithm !== 'io.kodera.mls.v1' || typeof record.rekeyRequired !== 'boolean')
    malformed()
  if (
    !Array.isArray(record.deviceIds) ||
    record.deviceIds.length > MAX_DISCOVERED_DEVICES ||
    !Array.isArray(record.verificationBundles) ||
    record.verificationBundles.length > record.deviceIds.length
  )
    malformed()
  const deviceIds = record.deviceIds.map(uuid)
  if (new Set(deviceIds).size !== deviceIds.length) malformed()
  const seen = new Set<string>()
  const verificationBundles = record.verificationBundles.map((item) => {
    const b = exactObject(item, BUNDLE_KEYS)
    const bundle: DiscoveredVerificationBundle = Object.freeze({
      deviceId: uuid(b.deviceId),
      revision: counter(b.revision, 1),
      masterKey: key(b.masterKey),
      selfSigningKey: key(b.selfSigningKey),
      crossSigningSignature: signature(b.crossSigningSignature),
      deviceSignature: signature(b.deviceSignature),
      signature: signature(b.signature),
      signingKey: key(b.signingKey),
      membershipId: uuid(b.membershipId),
    })
    if (!deviceIds.includes(bundle.deviceId) || seen.has(bundle.deviceId)) malformed()
    seen.add(bundle.deviceId)
    return bundle
  })
  if (
    typeof record.commitDigest !== 'string' ||
    !SHA256_HEX.test(record.commitDigest) ||
    typeof record.acceptedAt !== 'string' ||
    record.acceptedAt.length > 64 ||
    Number.isNaN(Date.parse(record.acceptedAt))
  )
    malformed()
  return Object.freeze({
    roomId: uuid(record.roomId),
    channelId: uuid(record.channelId),
    epoch: counter(record.epoch, 0),
    algorithm: 'io.kodera.mls.v1',
    rekeyRequired: record.rekeyRequired,
    deviceIds: Object.freeze(deviceIds),
    commitSequence: counter(record.commitSequence, 0),
    commitDigest: record.commitDigest,
    acceptedAt: record.acceptedAt,
    verificationBundles: Object.freeze(verificationBundles),
  })
}

/** Core's compact sorted statement (`apps/confidential/services.verification_statement`). */
export function verificationStatement(
  organisationId: string,
  bundle: Pick<
    DiscoveredVerificationBundle,
    'deviceId' | 'revision' | 'masterKey' | 'selfSigningKey' | 'signingKey' | 'membershipId'
  >,
  purpose: 'self-signing-key' | 'device-verification'
): Uint8Array<ArrayBuffer> {
  return encoder.encode(
    JSON.stringify({
      deviceId: bundle.deviceId,
      masterKey: bundle.masterKey,
      membershipId: bundle.membershipId,
      organisationId,
      purpose,
      revision: bundle.revision,
      selfSigningKey: bundle.selfSigningKey,
      signingKey: bundle.signingKey,
    })
  )
}

async function ed25519(
  publicKey: string,
  signatureB64: string,
  message: Uint8Array<ArrayBuffer>
): Promise<boolean> {
  try {
    const imported = await crypto.subtle.importKey(
      'raw',
      bytes(publicKey, 32),
      { name: 'Ed25519' },
      false,
      ['verify']
    )
    return await crypto.subtle.verify(
      { name: 'Ed25519' },
      imported,
      bytes(signatureB64, 64),
      message
    )
  } catch {
    return false
  }
}

/**
 * Eight four-digit groups over a domain-separated SHA-256 of the device's public master key,
 * bound to the workspace and device. Each group is a 32-bit word modulo 10,000 (bias below
 * 2.4e-6). Equal codes on two screens mean both see the same published master key.
 */
export async function crossSigningSecurityCode(
  organisationId: string,
  deviceId: string,
  masterKey: string
): Promise<readonly string[]> {
  const prefix = encoder.encode(`kodera-cross-signing-code-v1\0${organisationId}\0${deviceId}\0`)
  const raw = bytes(masterKey, 32)
  const input = new Uint8Array(prefix.length + raw.length)
  input.set(prefix)
  input.set(raw, prefix.length)
  const digest = new DataView(await crypto.subtle.digest('SHA-256', input))
  return Object.freeze(
    Array.from({ length: 8 }, (_, index) =>
      String(digest.getUint32(index * 4) % 10_000).padStart(4, '0')
    )
  )
}

/** Verifies every discovered bundle locally; the server is not trusted to have checked them. */
export async function verifyDiscoveredDevices(
  organisationId: string,
  discovery: ConfidentialRoomDiscovery
): Promise<readonly DiscoveredDevice[]> {
  const bundles = new Map(discovery.verificationBundles.map((item) => [item.deviceId, item]))
  const devices = await Promise.all(
    discovery.deviceIds.map(async (deviceId): Promise<DiscoveredDevice> => {
      const bundle = bundles.get(deviceId)
      if (!bundle) return Object.freeze({ deviceId, state: 'missing', revision: null, code: null })
      const valid =
        bundle.masterKey !== bundle.selfSigningKey &&
        (await ed25519(
          bundle.masterKey,
          bundle.crossSigningSignature,
          verificationStatement(organisationId, bundle, 'self-signing-key')
        )) &&
        (await ed25519(
          bundle.selfSigningKey,
          bundle.deviceSignature,
          verificationStatement(organisationId, bundle, 'device-verification')
        ))
      return Object.freeze({
        deviceId,
        state: valid ? 'signed' : 'invalid',
        revision: bundle.revision,
        code: valid
          ? await crossSigningSecurityCode(organisationId, deviceId, bundle.masterKey)
          : null,
      })
    })
  )
  return Object.freeze(devices)
}

export async function discoverConfidentialRoom(
  organisationId: string,
  roomId: string,
  deviceId: string,
  signal?: AbortSignal
): Promise<ConfidentialRoomDiscovery> {
  uuid(roomId)
  uuid(deviceId)
  const { data } = await coreApi().GET(
    '/organisations/{organisation_id}/confidential/rooms/{room_id}/discovery',
    {
      params: {
        path: { organisation_id: organisationId, room_id: roomId },
        query: { deviceId },
      },
      ...(signal ? { signal } : {}),
    }
  )
  return parseConfidentialRoomDiscovery(data)
}

/** Reads the public half of a device-signed bundle request (to show this device's own code). */
export function readSignedVerificationBundle(signedBody: Uint8Array): SignedVerificationBundle {
  const parsed: unknown = JSON.parse(decoder.decode(signedBody))
  const record = exactObject(parsed, BUNDLE_KEYS.slice(0, 7))
  signature(record.crossSigningSignature)
  signature(record.deviceSignature)
  signature(record.signature)
  key(record.selfSigningKey)
  return Object.freeze({
    deviceId: uuid(record.deviceId),
    revision: counter(record.revision, 1),
    masterKey: key(record.masterKey),
  })
}

/**
 * Publishes the exact `publish-verification-bundle` bytes the device worker signed. A 409 names
 * the next consecutive revision (`X-Kodera-Next-Verification-Revision`) when Core knows it.
 */
export async function publishSignedVerificationBundle(
  organisationId: string,
  signedBody: Uint8Array,
  idempotencyKey: string
): Promise<PublishedVerification> {
  uuid(idempotencyKey)
  if (signedBody.byteLength < 2 || signedBody.byteLength > 8192) malformed()
  const text = decoder.decode(signedBody)
  const parsed = readSignedVerificationBundle(signedBody)
  let hinted: number | null = null
  const headerCapture: Middleware = {
    onResponse({ response }) {
      hinted = positiveHeader(response.headers.get('X-Kodera-Next-Verification-Revision'))
      return undefined
    },
  }
  try {
    const { data } = await coreApi().POST(
      '/organisations/{organisation_id}/confidential/verification-bundles',
      {
        params: {
          path: { organisation_id: organisationId },
          header: { 'Idempotency-Key': idempotencyKey },
        },
        body: JSON.parse(text) as never,
        bodySerializer: () => text,
        middleware: [headerCapture],
      }
    )
    const result = exactObject(data, ['deviceId', 'revision'])
    const published = Object.freeze({
      deviceId: uuid(result.deviceId),
      revision: counter(result.revision, 1),
    })
    if (published.deviceId !== parsed.deviceId || published.revision !== parsed.revision)
      malformed()
    return published
  } catch (error) {
    if (error instanceof ApiProblem && error.status === 409)
      throw new ConfidentialVerificationConflictError(error, hinted)
    throw error
  }
}
