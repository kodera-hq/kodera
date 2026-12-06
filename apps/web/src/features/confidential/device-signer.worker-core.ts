// Worker-only: signs Core key-backup and verification-bundle requests with the admitted device.
// Lint admits only dedicated workers as importers; the KWE1 checkpoint and derived seeds stay here.
import {
  DEVICE_SIGNED_BODY_MAX_BYTES,
  deviceWorkerBytes,
  deviceWorkerId,
  deviceWorkerInteger,
  deviceWorkerJson,
  deviceWorkerNeed as need,
  type DeviceSigningCommand,
  type DeviceSigningInput,
} from './device-worker-protocol'

/** The admitted device the worker has already restored and bound to its accepted principal. */
export interface AdmittedSigningScope {
  readonly ownerId: string
  readonly organisationId: string
  readonly membershipId: string
  readonly deviceId: string
  readonly devicePublicKey: string
  readonly nativeGeneration: number
}
/** The subset of the generated `BrowserConfidentialDevice` this signer drives. */
export interface AdmittedDeviceHandle {
  openDevice(
    publicKey: unknown,
    generation: unknown,
    kwe1: unknown,
    seed: unknown
  ): Promise<unknown>
  deviceId(): string
  publicKey(): Uint8Array
  signPublishKeyBackup(backupEpoch: unknown, capsule: unknown, accountId: unknown): Uint8Array
  prepareVerificationBundle(revision: unknown, master: unknown, selfSigning: unknown): unknown
  signCreateRoom(channelId: unknown, algorithm: unknown): Uint8Array
  signClaimKeyPackage(roomId: unknown, targetDeviceId: unknown, epoch: unknown): Uint8Array
  close(): void
  free(): void
}
export type AdmittedDeviceConstructor = new (
  host: unknown,
  owner: unknown,
  organisation: unknown,
  membership: unknown,
  deviceId: unknown
) => AdmittedDeviceHandle

const SIGNER_CONTEXT_KEYS = [
  'version',
  'ownerId',
  'organisationId',
  'membershipId',
  'admittedDeviceId',
  'devicePublicKey',
  'generation',
]
const BACKUP_KEYS = ['deviceId', 'backupEpoch', 'capsule', 'signature']
const BUNDLE_KEYS = [
  'deviceId',
  'revision',
  'masterKey',
  'selfSigningKey',
  'crossSigningSignature',
  'deviceSignature',
  'signature',
]
const CREATE_ROOM_KEYS = ['deviceId', 'channelId', 'algorithm', 'signature']
const CLAIM_KEYS = ['deviceId', 'targetDeviceId', 'epoch', 'signature']
const BODY_KEYS: Readonly<Record<DeviceSigningCommand, readonly string[]>> = {
  'sign-key-backup': BACKUP_KEYS,
  'sign-verification-bundle': BUNDLE_KEYS,
  'sign-create-room': CREATE_ROOM_KEYS,
  'sign-claim-key-package': CLAIM_KEYS,
}
const HEX = /^[0-9a-f]{64}$/
const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { fatal: true })
const SEED_SALT = encoder.encode('kodera-cross-signing-seed-salt-v1')

function base64(value: Uint8Array): string {
  let binary = ''
  for (let i = 0; i < value.length; i += 0x8000)
    binary += String.fromCharCode(...value.subarray(i, i + 0x8000))
  return btoa(binary)
}
function hexBytes(value: string): Uint8Array<ArrayBuffer> {
  need(HEX.test(value))
  const out = new Uint8Array(32)
  for (let i = 0; i < 32; i++) out[i] = Number.parseInt(value.slice(i * 2, i * 2 + 2), 16)
  return out
}
function sameBytes(a: Uint8Array, b: Uint8Array): boolean {
  return a.length === b.length && a.every((value, index) => value === b[index])
}
function validateScope(scope: AdmittedSigningScope): void {
  for (const value of [scope.ownerId, scope.organisationId, scope.membershipId, scope.deviceId])
    deviceWorkerId(value)
  need(HEX.test(scope.devicePublicKey))
  deviceWorkerInteger(scope.nativeGeneration)
}

/**
 * Master and self-signing seeds for this device's cross-signing bundle. HKDF-SHA-256 over the
 * KWE1 wrapping seed with a scope-bound label: stable across restarts and KVKB1 restores of the
 * same vault, independent of the wrapping key itself, and never persisted or exported.
 */
export async function deriveCrossSigningSeeds(
  wrappingSeed: Uint8Array<ArrayBuffer>,
  scope: Pick<AdmittedSigningScope, 'organisationId' | 'membershipId' | 'deviceId'>
): Promise<{ master: Uint8Array<ArrayBuffer>; selfSigning: Uint8Array<ArrayBuffer> }> {
  need(wrappingSeed.length === 32)
  const info = encoder.encode(
    `kodera-cross-signing-seeds-v1\0${scope.organisationId}\0${scope.membershipId}\0${scope.deviceId}`
  )
  const key = await crypto.subtle.importKey('raw', wrappingSeed, 'HKDF', false, ['deriveBits'])
  const derived = new Uint8Array(
    await crypto.subtle.deriveBits(
      { name: 'HKDF', hash: 'SHA-256', salt: SEED_SALT, info },
      key,
      512
    )
  )
  try {
    return { master: derived.slice(0, 32), selfSigning: derived.slice(32, 64) }
  } finally {
    derived.fill(0)
  }
}

function checkBody(
  body: Uint8Array<ArrayBuffer>,
  scope: AdmittedSigningScope,
  command: DeviceSigningCommand,
  input: DeviceSigningInput
): void {
  const text = decoder.decode(body)
  const parsed = deviceWorkerJson(text, DEVICE_SIGNED_BODY_MAX_BYTES, BODY_KEYS[command])
  need(parsed.deviceId === scope.deviceId && typeof parsed.signature === 'string')
  if (command === 'sign-key-backup') {
    need('backupEpoch' in input && 'capsule' in input)
    need(parsed.backupEpoch === input.backupEpoch && parsed.capsule === base64(input.capsule))
  } else if (command === 'sign-verification-bundle') {
    need('revision' in input && parsed.revision === input.revision)
  } else if (command === 'sign-create-room') {
    need('channelId' in input)
    need(parsed.channelId === input.channelId && parsed.algorithm === input.algorithm)
  } else {
    need('targetDeviceId' in input)
    need(parsed.targetDeviceId === input.targetDeviceId && parsed.epoch === input.epoch)
  }
}

/**
 * Opens a transient admitted device over the caller's validated KWE1 checkpoint, signs one
 * request and closes it. Signing never writes storage: the host refuses every CAS. `fence`
 * throws when the worker RPC, operation or installed vault tuple is no longer current.
 */
export async function signWithAdmittedDevice(
  Device: AdmittedDeviceConstructor,
  scope: AdmittedSigningScope,
  kwe1: Uint8Array<ArrayBuffer>,
  command: DeviceSigningCommand,
  input: DeviceSigningInput,
  fence: () => void
): Promise<Uint8Array<ArrayBuffer>> {
  validateScope(scope)
  need(kwe1.length >= 92 && String.fromCharCode(...kwe1.subarray(0, 4)) === 'KWE1')
  fence()
  const host = Object.freeze({
    checkCurrent(text: unknown): boolean {
      try {
        fence()
        const context = deviceWorkerJson(text, 2048, SIGNER_CONTEXT_KEYS)
        return (
          context.version === 1 &&
          context.ownerId === scope.ownerId &&
          context.organisationId === scope.organisationId &&
          context.membershipId === scope.membershipId &&
          context.admittedDeviceId === scope.deviceId &&
          (context.devicePublicKey === null || context.devicePublicKey === scope.devicePublicKey) &&
          context.generation === scope.nativeGeneration
        )
      } catch {
        return false
      }
    },
    compareAndSwapDevice(): Promise<never> {
      return Promise.reject(new Error('Storage'))
    },
  })
  const publicKey = hexBytes(scope.devicePublicKey)
  let seeds: { master: Uint8Array<ArrayBuffer>; selfSigning: Uint8Array<ArrayBuffer> } | undefined
  let signed: Uint8Array<ArrayBuffer> | undefined
  const device = new Device(
    host,
    scope.ownerId,
    scope.organisationId,
    scope.membershipId,
    scope.deviceId
  )
  try {
    await device.openDevice(publicKey, scope.nativeGeneration, kwe1, null)
    fence()
    need(device.deviceId() === scope.deviceId && sameBytes(device.publicKey(), publicKey))
    let raw: unknown
    if (command === 'sign-key-backup') {
      need('capsule' in input)
      raw = device.signPublishKeyBackup(input.backupEpoch, input.capsule, scope.ownerId)
    } else if (command === 'sign-create-room') {
      need('channelId' in input)
      raw = device.signCreateRoom(input.channelId, input.algorithm)
    } else if (command === 'sign-claim-key-package') {
      need('targetDeviceId' in input)
      raw = device.signClaimKeyPackage(input.roomId, input.targetDeviceId, input.epoch)
    } else {
      need('revision' in input)
      const wrappingSeed = kwe1.slice(20, 52)
      try {
        seeds = await deriveCrossSigningSeeds(wrappingSeed, scope)
      } finally {
        wrappingSeed.fill(0)
      }
      fence()
      const prepared = deviceWorkerObjectLoose(
        device.prepareVerificationBundle(input.revision, seeds.master, seeds.selfSigning)
      )
      need(prepared.revision === input.revision)
      raw = prepared.requestBody
    }
    fence()
    signed = deviceWorkerBytes(raw, 2, DEVICE_SIGNED_BODY_MAX_BYTES)
    checkBody(signed, scope, command, input)
    const result = signed
    signed = undefined
    return result
  } finally {
    signed?.fill(0)
    seeds?.master.fill(0)
    seeds?.selfSigning.fill(0)
    try {
      device.close()
      device.free()
    } catch {
      /* A closed transient signer has nothing left to release. */
    }
  }
}

/** WASM returns plain objects with a null-free prototype; only the needed fields are read. */
function deviceWorkerObjectLoose(value: unknown): Record<string, unknown> {
  need(value !== null && typeof value === 'object')
  const out: Record<string, unknown> = Object.create(null) as Record<string, unknown>
  for (const key of ['revision', 'requestBody']) {
    const item = Object.getOwnPropertyDescriptor(value, key)
    need(item && 'value' in item)
    out[key] = item.value
  }
  return out
}
