/** Room metadata describes transport policy; it never proves successful decryption. */
export const CONFIDENTIAL_MARKER = 'io.kodera.room.confidential'
export const ROOM_ENCRYPTION = 'm.room.encryption'
export type RoomAlgorithm = 'io.kodera.mls.v1' | 'm.megolm.v1.aes-sha2'
export type RoomBoundary =
  | 'unknown'
  | 'ordinary'
  | 'community'
  | 'confidential-unavailable'
  | 'confidential-unverified'
  | 'confidential-verified'
  | 'invalid'
/** Boundaries of a marked confidential room. None of them ever admits plaintext. */
export type ConfidentialBoundary = Extract<RoomBoundary, `confidential-${string}`>
export interface RoomStateValue {
  readonly sender: string | undefined
  readonly content: unknown
}
const record = (value: unknown): value is Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value)

/** Sticky per-session classification prevents removal of a marker from enabling plaintext. */
export class RoomBoundaryTracker {
  readonly #protected = new Set<string>()

  markProtected(roomId: string): void {
    this.#protected.add(roomId)
  }

  observe(
    roomId: string,
    creation: RoomStateValue | undefined,
    encryption: RoomStateValue | undefined,
    trustedCreator: string,
    publicCommunity = false
  ): RoomBoundary {
    const content = creation?.content
    const markerPresent = record(content) && Object.hasOwn(content, CONFIDENTIAL_MARKER)
    const encrypted = encryption !== undefined
    if (markerPresent || encrypted) this.#protected.add(roomId)
    if (!record(content)) return this.#protected.has(roomId) ? 'invalid' : 'unknown'
    if (!markerPresent) {
      if (this.#protected.has(roomId)) return 'invalid'
      return publicCommunity ? 'community' : 'ordinary'
    }
    const algorithm = content[CONFIDENTIAL_MARKER]
    const initial = encryption?.content
    if (
      publicCommunity ||
      !trustedCreator.startsWith('@') ||
      !trustedCreator.includes(':') ||
      (algorithm !== 'io.kodera.mls.v1' && algorithm !== 'm.megolm.v1.aes-sha2') ||
      creation?.sender !== trustedCreator ||
      encryption?.sender !== trustedCreator ||
      !record(initial) ||
      Object.keys(initial).length !== 1 ||
      initial.algorithm !== algorithm
    )
      return 'invalid'
    // A syntactically valid state is insufficient: the shipped native facade has no room actor.
    return 'confidential-unavailable'
  }
}

export function permitsPlaintext(boundary: RoomBoundary): boolean {
  return boundary === 'ordinary' || boundary === 'community'
}

export function isConfidentialBoundary(
  boundary: RoomBoundary | undefined
): boundary is ConfidentialBoundary {
  return (
    boundary === 'confidential-unavailable' ||
    boundary === 'confidential-unverified' ||
    boundary === 'confidential-verified'
  )
}

/** Public evidence about a live confidential session; none of it is key material. */
export interface ConfidentialSessionEvidence {
  /** The worker holds a restored or joined room handle with no unpublished epoch change. */
  readonly sessionReady: boolean
  readonly rekeyRequired: boolean
  /** Current relay roster: device UUID and canonical base64 Ed25519 signing key. */
  readonly roster: readonly { readonly deviceId: string; readonly signingKey: string }[]
  /** Locally checked cross-signing results (`verifyDiscoveredDevices`) with each bundle's keys. */
  readonly devices: readonly {
    readonly deviceId: string
    readonly state: 'signed' | 'missing' | 'invalid'
    readonly signingKey: string | null
    readonly masterKey: string | null
  }[]
  /**
   * Master keys a person pinned on this browser after comparing the security code over a
   * trusted channel, by device UUID. A valid bundle alone proves key possession, not identity.
   */
  readonly trusted: ReadonlyMap<string, string>
  /** This device, known to the worker: trusted when the roster carries its own signing key. */
  readonly own: { readonly deviceId: string; readonly signingKey: string } | null
}

/**
 * `confidential-verified` only when the session is usable, the discovered device set equals the
 * roster, this device appears with its own signing key, and every other roster device has a
 * locally verified cross-signing bundle for exactly its roster signing key whose master key a
 * person pinned after comparing codes. Anything less is `confidential-unverified` (still
 * encrypted, clearly labelled); no session at all stays `confidential-unavailable`.
 * No outcome ever permits plaintext.
 */
export function classifyConfidentialSession(
  evidence: ConfidentialSessionEvidence
): ConfidentialBoundary {
  if (!evidence.sessionReady || evidence.roster.length === 0) return 'confidential-unavailable'
  if (evidence.rekeyRequired || evidence.own === null) return 'confidential-unverified'
  const verified = new Map(evidence.devices.map((device) => [device.deviceId, device]))
  if (verified.size !== evidence.devices.length || verified.size !== evidence.roster.length)
    return 'confidential-unverified'
  for (const member of evidence.roster) {
    // Discovery must describe exactly the roster's devices (the own device included): equal
    // sizes alone would let `[own, B]` pass against a discovery set of `[B, C]`.
    if (!verified.has(member.deviceId)) return 'confidential-unverified'
    if (member.deviceId === evidence.own.deviceId) {
      if (member.signingKey !== evidence.own.signingKey) return 'confidential-unverified'
      continue
    }
    const device = verified.get(member.deviceId)
    if (
      device?.state !== 'signed' ||
      device.signingKey !== member.signingKey ||
      device.masterKey === null ||
      evidence.trusted.get(member.deviceId) !== device.masterKey
    )
      return 'confidential-unverified'
  }
  if (!evidence.roster.some((member) => member.deviceId === evidence.own?.deviceId))
    return 'confidential-unverified'
  return 'confidential-verified'
}

export class ConfidentialRoomUnavailable extends Error {
  constructor() {
    super('The room has no verified encryption session. No content was sent.')
    this.name = 'ConfidentialRoomUnavailable'
  }
}
