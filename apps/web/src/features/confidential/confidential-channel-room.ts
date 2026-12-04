// Main-thread wiring for one confidential channel: the device worker port, the public relay
// adapter, relay-room creation and the channel → relay-room binding. Nothing here holds keys:
// every request body is signed or sealed in the device worker and crosses as public bytes.
import type { ConfidentialDeviceClient } from './device-worker-client'
import type { ConfidentialRoomRelay, RoomPort } from './confidential-room-controller'
import type { RoomReply } from './confidential-room-protocol'
import {
  claimConfidentialRoomKeyPackage,
  commitConfidentialRoomEpoch,
  createConfidentialRelayRoom,
  downloadConfidentialCiphertext,
  listConfidentialRoomEnvelopes,
  sendConfidentialRoomEnvelope,
  uploadConfidentialCiphertext,
} from './confidential-room-http'
import { discoverConfidentialRoom, verifyDiscoveredDevices } from './confidential-discovery-http'

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/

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

/** The admitted device ID the worker acts as, or `null` when it cannot act. */
export async function deviceRoomIdentity(port: RoomPort, roomId: string): Promise<string | null> {
  let reply: RoomReply
  try {
    reply = await port({ op: 'identity', roomId })
  } catch {
    return null
  }
  return reply.kind === 'identity' ? reply.deviceId : null
}

export function channelRoomRelay(options: {
  organisationId: string
  channelId: string
  roomId: string
  deviceId: string
  device: ConfidentialDeviceClient
}): ConfidentialRoomRelay {
  const { organisationId, channelId, roomId, deviceId, device } = options
  return {
    list: (after) => listConfidentialRoomEnvelopes(organisationId, roomId, deviceId, after),
    send: (body, key) => sendConfidentialRoomEnvelope(organisationId, roomId, body, key),
    commit: (body, key) => commitConfidentialRoomEpoch(organisationId, roomId, body, key),
    async claim(targetDeviceId, epoch) {
      const signed = await device.signClaimKeyPackage(roomId, targetDeviceId, epoch)
      if (!signed.ok) throw new ConfidentialDeviceUnavailableError(signed.code)
      return claimConfidentialRoomKeyPackage(
        organisationId,
        roomId,
        signed.body,
        crypto.randomUUID()
      )
    },
    upload: (ciphertext, sha256) =>
      uploadConfidentialCiphertext(organisationId, channelId, ciphertext, sha256),
    download: (ref, bytes) => downloadConfidentialCiphertext(organisationId, ref, bytes),
    async verify() {
      const discovery = await discoverConfidentialRoom(organisationId, roomId, deviceId)
      const verified = await verifyDiscoveredDevices(organisationId, discovery)
      const keys = new Map(discovery.verificationBundles.map((b) => [b.deviceId, b.signingKey]))
      const devices = verified.map((entry) =>
        Object.freeze({
          deviceId: entry.deviceId,
          state: entry.state,
          signingKey: keys.get(entry.deviceId) ?? null,
        })
      )
      return { channelId: discovery.channelId, devices }
    },
  }
}

/**
 * Owner/admin: create the relay bound to `channelId`, then the MLS group in the worker. The
 * relay create is signed by the admitted device; a refused group creation leaves an empty relay
 * that the same device may create again by ID.
 */
export async function createChannelRelayRoom(options: {
  organisationId: string
  channelId: string
  device: ConfidentialDeviceClient
  port: RoomPort
}): Promise<string> {
  const signed = await options.device.signCreateRoom(options.channelId)
  if (!signed.ok) throw new ConfidentialDeviceUnavailableError(signed.code)
  const created = await createConfidentialRelayRoom(
    options.organisationId,
    signed.body,
    crypto.randomUUID()
  )
  const reply = await options.port({ op: 'create', roomId: created.roomId })
  if (reply.kind !== 'state') {
    throw new ConfidentialDeviceUnavailableError(reply.kind === 'refused' ? reply.code : 'invalid')
  }
  return created.roomId
}

// Core has no channel → relay lookup yet, so the binding is a public, per-browser pointer.
function bindingKey(organisationId: string, channelId: string): string {
  return `kodera.confidential.relay.${organisationId}.${channelId}`
}
export function readChannelRoomBinding(organisationId: string, channelId: string): string | null {
  try {
    const value = globalThis.localStorage?.getItem(bindingKey(organisationId, channelId)) ?? null
    return value !== null && UUID.test(value) ? value : null
  } catch {
    return null
  }
}
export function writeChannelRoomBinding(
  organisationId: string,
  channelId: string,
  roomId: string | null
): void {
  try {
    if (roomId === null) globalThis.localStorage?.removeItem(bindingKey(organisationId, channelId))
    else if (UUID.test(roomId))
      globalThis.localStorage?.setItem(bindingKey(organisationId, channelId), roomId)
  } catch {
    /* Storage refused: the binding lasts for this view only. */
  }
}
export function isRelayRoomId(value: string): boolean {
  return UUID.test(value)
}
