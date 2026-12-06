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
import { confidentialRetryAfterS } from './retryAfter'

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
  /**
   * Core answered that confidential transport is unavailable (503: switched off on this server,
   * or briefly contended). The channel stays confidential: nothing is shown or sent elsewhere.
   */
  | { readonly kind: 'unavailable'; readonly retryAfterS?: number | undefined }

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
    if (error instanceof ApiProblem && error.status === 503) {
      const retryAfterS = confidentialRetryAfterS(error)
      return retryAfterS === undefined
        ? { kind: 'unavailable' }
        : { kind: 'unavailable', retryAfterS }
    }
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
/** Keys settled in this page, kept even when storage refused to record their settlement. */
const settledInPage = new Set<string>()
const SETTLED_KEPT = 8
/** The keys settled for this claim slot, by any tab of this browser (and by this page). */
function settledKeys(storageKey: string): Set<string> {
  const keys = new Set(settledInPage)
  try {
    const raw = globalThis.localStorage.getItem(`${storageKey}.settled`)
    const parsed: unknown = raw === null ? [] : JSON.parse(raw)
    if (Array.isArray(parsed))
      for (const value of parsed) if (typeof value === 'string' && UUID.test(value)) keys.add(value)
  } catch {
    /* Unreadable: only this page's settlements are known. */
  }
  return keys
}
/** The live key in a claim slot: a UUID no tab has settled, or `null`. */
function liveKey(storageKey: string): string | null {
  const stored = globalThis.localStorage.getItem(storageKey)
  return stored !== null && UUID.test(stored) && !settledKeys(storageKey).has(stored)
    ? stored
    : null
}
/**
 * One operation key per room, target and epoch, shared by every tab and kept in storage until
 * the claim is used or definitively refused, so a lost or in-flight response replays under the
 * same key. A key that cannot be kept durably is never used: the claim is refused before any
 * request (`storage`), because a reload would otherwise meet Core's existing claim under a new
 * key. A settled key is never returned: the slot then takes a fresh one.
 */
function retainedClaimKey(storageKey: string): Promise<string> {
  return withSlot(storageKey, () => {
    try {
      const live = liveKey(storageKey)
      if (live !== null) return live
      const storage = globalThis.localStorage
      const fresh = crypto.randomUUID()
      storage.setItem(storageKey, fresh)
      if (storage.getItem(storageKey) === fresh) return fresh
    } catch {
      /* Storage refused or absent. */
    }
    throw new ConfidentialDeviceUnavailableError('storage')
  })
}
/**
 * Settle `key` for every tab: record it as settled, then take it out of the slot (or, when it
 * cannot be removed, leave a tombstone in its place). A settlement nothing could record is an
 * error, never swallowed: the key would otherwise stay live for the other tabs.
 */
function settle(storageKey: string, key: string): Promise<void> {
  return withSlot(storageKey, () => {
    settledInPage.add(key)
    const storage = globalThis.localStorage
    let recorded = false
    try {
      const kept = [...settledKeys(storageKey)].filter((value) => value !== key)
      const next = [...kept.slice(-(SETTLED_KEPT - 1)), key]
      storage.setItem(`${storageKey}.settled`, JSON.stringify(next))
      recorded = settledKeys(storageKey).has(key)
    } catch {
      /* Tried below through the slot itself. */
    }
    try {
      // Another tab may already have settled this key and started a new claim: keep its key.
      if (storage.getItem(storageKey) !== key) return
      storage.removeItem(storageKey)
      if (storage.getItem(storageKey) !== key) return
      storage.setItem(storageKey, `settled:${key}`)
      if (storage.getItem(storageKey) !== key) return
    } catch {
      /* Neither removed nor replaced. */
    }
    if (!recorded) throw new ConfidentialDeviceUnavailableError('storage')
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
      const storageKey = claimKey(organisationId, claimant, roomId, targetDeviceId, epoch)
      const key = used.get(storageKey)
      if (key === undefined) return null
      // Read again: another tab may have settled this key since this page used it.
      const live = await withSlot(storageKey, () => {
        try {
          return liveKey(storageKey) === key
        } catch {
          return false
        }
      })
      if (!live) {
        used.delete(storageKey)
        return null
      }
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
    async claim(targetDeviceId, epoch, ready) {
      // The key first: nothing is signed or sent unless it can be replayed after a reload.
      const storageKey = claimKey(organisationId, claimant, roomId, targetDeviceId, epoch)
      const key = await retainedClaimKey(storageKey)
      used.set(storageKey, key)
      // Ed25519 is deterministic: the same request signs to the same body, so Core replays it.
      const signed = await device.signClaimKeyPackage(roomId, targetDeviceId, epoch)
      if (!signed.ok) throw new ConfidentialDeviceUnavailableError(signed.code)
      // Right before sending: the key is still live (no tab settled it while this one waited),
      // and the caller's check (a stop found meanwhile) still passes.
      const live = await withSlot(storageKey, () => liveKey(storageKey) === key)
      if (!live) {
        used.delete(storageKey)
        throw new Error('The claim key was settled by another tab; claim again.')
      }
      await ready?.()
      return claimConfidentialRoomKeyPackage(organisationId, roomId, signed.body, key)
    },
    async settleClaim(targetDeviceId, epoch) {
      const storageKey = claimKey(organisationId, claimant, roomId, targetDeviceId, epoch)
      const key = used.get(storageKey)
      used.delete(storageKey)
      if (key === undefined) return
      await settle(storageKey, key)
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
        const value = globalThis.localStorage.getItem(key)
        return value !== null && stops.includes(value) ? (value as ConfidentialRoomTerminal) : null
      } catch {
        // It may hold a stop: never read as "none" (fail closed).
        return 'unreadable'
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
