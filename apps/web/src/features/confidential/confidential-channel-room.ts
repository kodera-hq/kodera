// Main-thread wiring for one confidential channel: the device worker port, the public relay
// adapter, relay-room creation and resolution of the channel's relay room. Nothing here holds
// keys: every request body is signed or sealed in the device worker and crosses as public bytes.
//
// The relay room is never typed, pasted or cached: Core's discovery resolves it from the channel
// UUID for a participating device, and the controller checks the returned channel and room.
import { ApiProblem } from '../../api/client'
import type { ConfidentialDeviceClient } from './device-worker-client'
import type {
  ConfidentialHaltObligation,
  ConfidentialRoomRelay,
  ConfidentialRoomTerminal,
  ConfidentialTrustStore,
  RoomPort,
} from './confidential-room-controller'
import type { RoomReply } from './confidential-room-protocol'
import {
  claimConfidentialRoomKeyPackage,
  commitConfidentialRoomEpoch,
  createConfidentialRelayRoom,
  downloadConfidentialCiphertext,
  listConfidentialRoomEnvelopes,
  readConfidentialOperation,
  sendConfidentialRoomEnvelope,
  uploadConfidentialCiphertext,
} from './confidential-room-http'
import { discoverConfidentialRoom, verifyDiscoveredDevices } from './confidential-discovery-http'

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
const MASTER_KEY = /^[A-Za-z0-9+/]{43}=$/

/** Thrown by the port when the device worker itself failed (not a room refusal). */
export class ConfidentialDeviceUnavailableError extends Error {
  constructor(readonly code: string) {
    super(code)
    this.name = 'ConfidentialDeviceUnavailableError'
  }
}

export function deviceRoomPort(device: ConfidentialDeviceClient): RoomPort {
  return async (request) => {
    const result = await device.room(request)
    if (!result.ok) throw new ConfidentialDeviceUnavailableError(result.code)
    return result.reply
  }
}

export interface ConfidentialDeviceIdentity {
  readonly deviceId: string
  /** The organisation membership the device is admitted under. */
  readonly membershipId: string
  readonly signingKey: string
}
/**
 * The admitted device the worker acts as, `busy` while the facade runs another device request
 * (ask again once it is ready), or `null` when it cannot act.
 */
export async function deviceRoomIdentity(
  port: RoomPort,
  channelId: string
): Promise<ConfidentialDeviceIdentity | 'busy' | null> {
  let reply: RoomReply
  try {
    reply = await port({ op: 'identity', roomId: channelId })
  } catch (error) {
    return error instanceof ConfidentialDeviceUnavailableError && error.code === 'busy'
      ? 'busy'
      : null
  }
  return reply.kind === 'identity'
    ? Object.freeze({
        deviceId: reply.deviceId,
        membershipId: reply.membershipId,
        signingKey: reply.signingKey,
      })
    : null
}

export type ChannelRoomResolution =
  | { readonly kind: 'room'; readonly roomId: string }
  /** No relay for this channel, or this device is not (yet) one of its members. */
  | { readonly kind: 'none' }
  | { readonly kind: 'mismatch' }

/** Core resolves the channel's relay room for a participating device (404 otherwise). */
export async function resolveChannelRoom(options: {
  organisationId: string
  channelId: string
  deviceId: string
  signal?: AbortSignal
}): Promise<ChannelRoomResolution> {
  try {
    const discovery = await discoverConfidentialRoom(
      options.organisationId,
      options.channelId,
      options.deviceId,
      options.signal
    )
    if (discovery.channelId !== options.channelId || !UUID.test(discovery.roomId))
      return { kind: 'mismatch' }
    return { kind: 'room', roomId: discovery.roomId }
  } catch (error) {
    if (error instanceof ApiProblem && error.status === 404) return { kind: 'none' }
    throw error
  }
}

/**
 * One slot per claimant (membership and device), room, target and epoch: two admins, or two
 * devices of one admin, signed in to the same origin never share or settle each other's key.
 */
function claimKey(
  organisationId: string,
  claimant: { readonly membershipId: string; readonly deviceId: string },
  roomId: string,
  target: string,
  epoch: number
): string {
  return `kodera.confidential.claim.${organisationId}.${claimant.membershipId}.${claimant.deviceId}.${roomId}.${target}.${epoch}`
}
/**
 * Every tab reads, creates and settles a claim slot only while holding its Web Lock, so the
 * read-create-check and the check-remove are each one step across tabs. Without the Web Locks
 * API two tabs could each create a key for one claim: the claim is refused (`storage`).
 */
function withSlot<T>(storageKey: string, step: () => T): Promise<T> {
  const locks = (globalThis.navigator as Navigator | undefined)?.locks
  if (locks === undefined || typeof locks.request !== 'function')
    return Promise.reject(new ConfidentialDeviceUnavailableError('storage'))
  return locks.request(`${storageKey}.slot`, { mode: 'exclusive' }, () => step())
}
/**
 * One operation key per room, target and epoch, shared by every tab and kept in storage until
 * the claim is used or definitively refused, so a lost or in-flight response replays under the
 * same key. A key that cannot be kept durably is never used: the claim is refused before any
 * request (`storage`), because a reload would otherwise meet Core's existing claim under a new
 * key.
 */
function retainedClaimKey(storageKey: string): Promise<string> {
  return withSlot(storageKey, () => {
    try {
      const storage = globalThis.localStorage
      const stored = storage.getItem(storageKey)
      if (stored !== null && UUID.test(stored)) return stored
      const fresh = crypto.randomUUID()
      storage.setItem(storageKey, fresh)
      if (storage.getItem(storageKey) === fresh) return fresh
    } catch {
      /* Storage refused or absent. */
    }
    throw new ConfidentialDeviceUnavailableError('storage')
  })
}

export function channelRoomRelay(options: {
  organisationId: string
  channelId: string
  roomId: string
  deviceId: string
  membershipId: string
  device: ConfidentialDeviceClient
}): ConfidentialRoomRelay {
  const { organisationId, channelId, roomId, deviceId, device } = options
  const claimant = { membershipId: options.membershipId, deviceId }
  /** The operation key this tab used per claim slot: the only one it may settle. */
  const used = new Map<string, string>()
  return {
    list: (after) => listConfidentialRoomEnvelopes(organisationId, roomId, deviceId, after),
    send: (body, key) => sendConfidentialRoomEnvelope(organisationId, roomId, body, key),
    commit: (body, key) => commitConfidentialRoomEpoch(organisationId, roomId, body, key),
    outcome: (operationId, signedBody) =>
      readConfidentialOperation(organisationId, roomId, operationId, 'commit-epoch', signedBody),
    async claimOutcome(targetDeviceId, epoch) {
      const key = used.get(claimKey(organisationId, claimant, roomId, targetDeviceId, epoch))
      if (key === undefined) return null
      // Ed25519 is deterministic: signing again presents the exact request Core received.
      const signed = await device.signClaimKeyPackage(roomId, targetDeviceId, epoch)
      if (!signed.ok) throw new ConfidentialDeviceUnavailableError(signed.code)
      return readConfidentialOperation(
        organisationId,
        roomId,
        key,
        'claim-key-package',
        signed.body
      )
    },
    async claim(targetDeviceId, epoch) {
      // The key first: nothing is signed or sent unless it can be replayed after a reload.
      const storageKey = claimKey(organisationId, claimant, roomId, targetDeviceId, epoch)
      const key = await retainedClaimKey(storageKey)
      used.set(storageKey, key)
      // Ed25519 is deterministic: the same request signs to the same body, so Core replays it.
      const signed = await device.signClaimKeyPackage(roomId, targetDeviceId, epoch)
      if (!signed.ok) throw new ConfidentialDeviceUnavailableError(signed.code)
      return claimConfidentialRoomKeyPackage(organisationId, roomId, signed.body, key)
    },
    async settleClaim(targetDeviceId, epoch) {
      const storageKey = claimKey(organisationId, claimant, roomId, targetDeviceId, epoch)
      const key = used.get(storageKey)
      used.delete(storageKey)
      if (key === undefined) return
      // Another tab may already have settled this key and started a new claim: keep its key.
      await withSlot(storageKey, () => {
        if (globalThis.localStorage.getItem(storageKey) === key)
          globalThis.localStorage.removeItem(storageKey)
      }).catch(() => undefined)
    },
    upload: (ciphertext, sha256) =>
      uploadConfidentialCiphertext(organisationId, channelId, ciphertext, sha256),
    download: (ref, bytes) => downloadConfidentialCiphertext(organisationId, ref, bytes),
    async verify() {
      const discovery = await discoverConfidentialRoom(organisationId, roomId, deviceId)
      const verified = await verifyDiscoveredDevices(organisationId, discovery)
      const bundles = new Map(discovery.verificationBundles.map((b) => [b.deviceId, b]))
      const devices = verified.map((entry) => {
        const bundle = entry.state === 'signed' ? bundles.get(entry.deviceId) : undefined
        return Object.freeze({
          deviceId: entry.deviceId,
          state: entry.state,
          signingKey: bundle?.signingKey ?? null,
          masterKey: bundle?.masterKey ?? null,
          code: entry.code,
        })
      })
      return { roomId: discovery.roomId, channelId: discovery.channelId, devices }
    },
  }
}

/**
 * Owner/admin: create the relay bound to `channelId`, signed by the admitted device. The caller
 * keeps `idempotencyKey` across retries so a lost response replays; the local MLS group is then
 * created by the controller when it opens the resolved room. `exists`: Core already has a relay
 * for this channel (this device was not added to it, or created it in a lost earlier attempt).
 */
export async function createChannelRelayRoom(options: {
  organisationId: string
  channelId: string
  device: ConfidentialDeviceClient
  idempotencyKey: string
}): Promise<'created' | 'exists'> {
  const signed = await options.device.signCreateRoom(options.channelId)
  if (!signed.ok) throw new ConfidentialDeviceUnavailableError(signed.code)
  try {
    await createConfidentialRelayRoom(options.organisationId, signed.body, options.idempotencyKey)
    return 'created'
  } catch (error) {
    if (error instanceof ApiProblem && error.status === 409) return 'exists'
    throw error
  }
}

/**
 * A room stop this device found but has not sealed in its worker yet, kept per claimant and
 * room in this browser's storage, so every tab and every reload seals it before opening the
 * room. It holds only the stop's name.
 */
export function channelHaltObligation(options: {
  organisationId: string
  membershipId: string
  deviceId: string
  roomId: string
}): ConfidentialHaltObligation {
  const key = `kodera.confidential.halt.${options.organisationId}.${options.membershipId}.${options.deviceId}.${options.roomId}`
  const stops: readonly string[] = ['catch-up-required', 're-admission-required']
  return {
    read() {
      try {
        const value = globalThis.localStorage?.getItem(key) ?? null
        return value !== null && stops.includes(value) ? (value as ConfidentialRoomTerminal) : null
      } catch {
        return null
      }
    },
    write(stop) {
      try {
        globalThis.localStorage.setItem(key, stop)
        return globalThis.localStorage.getItem(key) === stop
      } catch {
        return false
      }
    },
    clear() {
      try {
        globalThis.localStorage?.removeItem(key)
      } catch {
        /* The worker holds the sealed stop: a leftover obligation only seals it again. */
      }
    },
  }
}

/** Public master-key pins for this device on this browser (no secret material). */
export function channelTrustStore(
  organisationId: string,
  deviceId: string
): ConfidentialTrustStore {
  const key = `kodera.confidential.trust.${organisationId}.${deviceId}`
  const read = (): Map<string, string> => {
    try {
      const raw = globalThis.localStorage?.getItem(key) ?? null
      const parsed: unknown = raw === null ? {} : JSON.parse(raw)
      const pins = new Map<string, string>()
      if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) return pins
      for (const [id, value] of Object.entries(parsed))
        if (UUID.test(id) && typeof value === 'string' && MASTER_KEY.test(value))
          pins.set(id, value)
      return pins
    } catch {
      return new Map()
    }
  }
  return {
    read,
    pin(deviceId, masterKey) {
      if (!UUID.test(deviceId) || !MASTER_KEY.test(masterKey)) return
      const pins = read()
      pins.set(deviceId, masterKey)
      try {
        globalThis.localStorage?.setItem(key, JSON.stringify(Object.fromEntries(pins)))
      } catch {
        /* Storage refused: the pin is not kept. */
      }
    },
  }
}

export function isDeviceId(value: string): boolean {
  return UUID.test(value)
}
