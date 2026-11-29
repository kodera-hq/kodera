import { bytesToHex, constantTimeEqual, hexToBytes, hmacSha256 } from './codec'

export const PROXIMITY_EPOCH_ROTATION_SECS = 900
export const PROXIMITY_EPOCH_SKEW_SECS = 60
export const PROXIMITY_TOKEN_BYTE_LENGTH = 32
export const PROXIMITY_MAX_STATUS_NOTE_CHARS = 80
export const PROXIMITY_DEFAULT_TTL_SECS = 1800
export const PROXIMITY_MAX_TTL_SECS = 7200

export const PROXIMITY_DURATION_PRESETS = [900, 1800, 3600, 7200] as const
export type ProximityDurationSeconds = (typeof PROXIMITY_DURATION_PRESETS)[number]

export type ProximityDistanceBand = 'immediate' | 'near' | 'ambient'

export type ProximityVoluntaryErrorCode =
  | 'InvalidOrganisation'
  | 'InvalidScope'
  | 'InvalidKeyMaterial'
  | 'InvalidStatusNote'
  | 'InvalidDuration'
  | 'InvalidRssi'
  | 'ForbiddenGpsCoordinates'
  | 'MalformedToken'
  | 'ExpiredToken'
  | 'AuthenticationFailed'
  | 'CallerNotCheckedIn'
  | 'WorkspaceAccessDenied'
  | 'BrokerRequestFailed'

export class ProximityVoluntaryError extends Error {
  readonly code: ProximityVoluntaryErrorCode

  constructor(code: ProximityVoluntaryErrorCode, message?: string) {
    super(message ?? code)
    this.name = 'ProximityVoluntaryError'
    this.code = code
  }
}

const UTF8_ENCODER = new TextEncoder()
const CANONICAL_UUID_RE =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/
const FORBIDDEN_GPS_KEYS = new Set([
  'lat',
  'latitude',
  'lon',
  'lng',
  'long',
  'longitude',
  'gps',
  'gpscoordinates',
  'coord',
  'coords',
  'coordinates',
  'geo',
  'geolocation',
  'location',
  'alt',
  'altitude',
  'accuracy',
  'heading',
  'bssid',
])

function normalizeFieldKey(rawKey: string): string {
  return rawKey
    .trim()
    .toLowerCase()
    .replace(/[\s_-]+/g, '')
}

/**
 * Recursive client-side Zero-GPS privacy guard mirroring `/api/v1/proximity/*` (`422`).
 */
export function assertZeroGpsPayload(payload: unknown): void {
  if (payload === null || typeof payload !== 'object') return
  if (Array.isArray(payload)) {
    for (const item of payload) assertZeroGpsPayload(item)
    return
  }
  for (const [key, value] of Object.entries(payload as Record<string, unknown>)) {
    if (FORBIDDEN_GPS_KEYS.has(normalizeFieldKey(key))) {
      throw new ProximityVoluntaryError('ForbiddenGpsCoordinates', `Forbidden field: ${key}`)
    }
    assertZeroGpsPayload(value)
  }
}

function hasControlCharacters(value: string): boolean {
  for (let i = 0; i < value.length; i += 1) {
    const code = value.charCodeAt(i)
    if (code <= 0x1f || (code >= 0x7f && code <= 0x9f)) return true
  }
  return false
}

export function validateProximityStatusNote(rawNote: string): string {
  const trimmed = rawNote.trim()
  if (trimmed.length > PROXIMITY_MAX_STATUS_NOTE_CHARS || hasControlCharacters(trimmed)) {
    throw new ProximityVoluntaryError('InvalidStatusNote')
  }
  return trimmed
}

export function hkdfSha256(
  salt: Uint8Array,
  ikm: Uint8Array,
  info: Uint8Array,
  length: number
): Uint8Array {
  const effectiveSalt = salt.length === 0 ? new Uint8Array(32) : salt
  const prk = hmacSha256(effectiveSalt, ikm)
  const okm = new Uint8Array(length)
  let previous: Uint8Array = new Uint8Array(0)
  let written = 0
  let blockIndex = 1
  while (written < length) {
    const input = new Uint8Array(previous.length + info.length + 1)
    input.set(previous, 0)
    input.set(info, previous.length)
    input[previous.length + info.length] = blockIndex & 0xff
    previous = hmacSha256(prk, input)
    const take = Math.min(previous.length, length - written)
    okm.set(previous.subarray(0, take), written)
    written += take
    blockIndex += 1
  }
  return okm
}

function encodeUint32BE(value: number): Uint8Array {
  const buf = new Uint8Array(4)
  const view = new DataView(buf.buffer)
  view.setUint32(0, value >>> 0, false)
  return buf
}

function concatBytes(...chunks: readonly Uint8Array[]): Uint8Array {
  const total = chunks.reduce((sum, chunk) => sum + chunk.length, 0)
  const out = new Uint8Array(total)
  let offset = 0
  for (const chunk of chunks) {
    out.set(chunk, offset)
    offset += chunk.length
  }
  return out
}

function isAllZero(bytes: Uint8Array): boolean {
  return bytes.every((byte) => byte === 0)
}

export interface DecodedRotatingProximityToken {
  readonly raw: Uint8Array
  readonly tokenHex: string
  readonly epoch: number
  readonly counter: number
  readonly rollingPseudonymHex: string
}

/**
 * Mints a wire-compatible 32-byte `KT\x01` 15-minute rotating HKDF-SHA256 proximity token.
 */
export function mintRotatingProximityToken(params: {
  readonly workspaceId: string
  readonly eventScope?: string | undefined
  readonly workspaceMasterKey: Uint8Array
  readonly deviceSeed: Uint8Array
  readonly nowUnixSeconds: number
  readonly counter?: number | undefined
}): DecodedRotatingProximityToken {
  const workspaceId = params.workspaceId.trim().toLowerCase()
  if (
    !CANONICAL_UUID_RE.test(workspaceId) ||
    workspaceId === '00000000-0000-0000-0000-000000000000'
  ) {
    throw new ProximityVoluntaryError('InvalidOrganisation')
  }
  if (
    params.workspaceMasterKey.length !== 32 ||
    params.deviceSeed.length !== 32 ||
    isAllZero(params.workspaceMasterKey) ||
    isAllZero(params.deviceSeed) ||
    constantTimeEqual(params.workspaceMasterKey, params.deviceSeed)
  ) {
    throw new ProximityVoluntaryError('InvalidKeyMaterial')
  }
  const eventScope = (params.eventScope ?? 'default').trim() || 'default'
  const counter = (params.counter ?? 0) >>> 0
  const epoch =
    Math.floor(Math.max(0, Math.trunc(params.nowUnixSeconds)) / PROXIMITY_EPOCH_ROTATION_SECS) >>> 0
  const epochBytes = encodeUint32BE(epoch)

  const pseudonym = hkdfSha256(
    epochBytes,
    params.deviceSeed,
    UTF8_ENCODER.encode(`kodera.proximity.w9.pseudonym.v1:${workspaceId}:${eventScope}`),
    8
  )

  const header = concatBytes(
    new Uint8Array([0x4b, 0x54, 0x01, 0x00]),
    epochBytes,
    encodeUint32BE(counter),
    pseudonym
  )

  const epochMacKey = hkdfSha256(
    UTF8_ENCODER.encode(`${workspaceId}:${eventScope}`),
    params.workspaceMasterKey,
    concatBytes(UTF8_ENCODER.encode('kodera.proximity.w9.epoch-mac.v1:'), epochBytes),
    32
  )
  const orgBytes = UTF8_ENCODER.encode(workspaceId)
  const scopeBytes = UTF8_ENCODER.encode(eventScope)
  const macInput = concatBytes(
    UTF8_ENCODER.encode('kodera.proximity.w9.token-mac.v1:'),
    new Uint8Array([orgBytes.length & 0xff]),
    orgBytes,
    new Uint8Array([scopeBytes.length & 0xff]),
    scopeBytes,
    header
  )
  const macTag = hmacSha256(epochMacKey, macInput).subarray(0, 12)
  const raw = concatBytes(header, macTag)

  return {
    raw,
    tokenHex: bytesToHex(raw),
    epoch,
    counter,
    rollingPseudonymHex: bytesToHex(pseudonym),
  }
}

/** Validates a capability for the exact current epoch, with no server skew extension. */
export function validateEpochProximityLease(params: {
  readonly epochMacKey: Uint8Array
  readonly epoch: number
  readonly epochExpiresAt: number
  readonly nowUnixSeconds: number
}): void {
  if (params.epochMacKey.length !== 32 || isAllZero(params.epochMacKey)) {
    throw new ProximityVoluntaryError('InvalidKeyMaterial')
  }
  if (
    !Number.isSafeInteger(params.epoch) ||
    params.epoch < 0 ||
    params.epoch > 0xffffffff ||
    !Number.isSafeInteger(params.nowUnixSeconds) ||
    params.epochExpiresAt !== (params.epoch + 1) * PROXIMITY_EPOCH_ROTATION_SECS ||
    Math.floor(params.nowUnixSeconds / PROXIMITY_EPOCH_ROTATION_SECS) !== params.epoch
  ) {
    throw new ProximityVoluntaryError('ExpiredToken')
  }
}

/** Mints the unchanged wire transcript with an authenticated, epoch-limited capability. */
export function mintEpochProximityToken(params: {
  readonly workspaceId: string
  readonly eventScope?: string | undefined
  readonly epochMacKey: Uint8Array
  readonly epoch: number
  readonly epochExpiresAt: number
  readonly deviceSeed: Uint8Array
  readonly nowUnixSeconds: number
  readonly counter?: number | undefined
}): DecodedRotatingProximityToken {
  validateEpochProximityLease(params)
  const workspaceId = normalizeWorkspaceUuid(params.workspaceId)
  if (
    !CANONICAL_UUID_RE.test(workspaceId) ||
    workspaceId === '00000000-0000-0000-0000-000000000000'
  ) {
    throw new ProximityVoluntaryError('InvalidOrganisation')
  }
  if (
    params.epochMacKey.length !== 32 ||
    params.deviceSeed.length !== 32 ||
    isAllZero(params.epochMacKey) ||
    isAllZero(params.deviceSeed) ||
    constantTimeEqual(params.epochMacKey, params.deviceSeed)
  ) {
    throw new ProximityVoluntaryError('InvalidKeyMaterial')
  }
  const eventScope = normalizeScope(params.eventScope)
  const counter = params.counter ?? 0
  if (!Number.isInteger(counter) || counter < 0 || counter > 0xffffffff) {
    throw new ProximityVoluntaryError('MalformedToken')
  }
  const epoch = params.epoch
  const epochBytes = encodeUint32BE(epoch)

  const pseudonym = hkdfSha256(
    epochBytes,
    params.deviceSeed,
    UTF8_ENCODER.encode(`kodera.proximity.w9.pseudonym.v1:${workspaceId}:${eventScope}`),
    8
  )

  const header = concatBytes(
    new Uint8Array([0x4b, 0x54, 0x01, 0x00]),
    epochBytes,
    encodeUint32BE(counter),
    pseudonym
  )

  const epochMacKey = params.epochMacKey
  const orgBytes = UTF8_ENCODER.encode(workspaceId)
  const scopeBytes = UTF8_ENCODER.encode(eventScope)
  const macInput = concatBytes(
    UTF8_ENCODER.encode('kodera.proximity.w9.token-mac.v1:'),
    new Uint8Array([orgBytes.length & 0xff]),
    orgBytes,
    new Uint8Array([scopeBytes.length & 0xff]),
    scopeBytes,
    header
  )
  const macTag = hmacSha256(epochMacKey, macInput).subarray(0, 12)
  const raw = concatBytes(header, macTag)

  return {
    raw,
    tokenHex: bytesToHex(raw),
    epoch,
    counter,
    rollingPseudonymHex: bytesToHex(pseudonym),
  }
}

export function verifyRotatingProximityToken(params: {
  readonly tokenHex: string
  readonly workspaceId: string
  readonly eventScope?: string | undefined
  readonly workspaceMasterKey: Uint8Array
  readonly nowUnixSeconds: number
}): DecodedRotatingProximityToken {
  const workspaceId = params.workspaceId.trim().toLowerCase()
  if (
    !CANONICAL_UUID_RE.test(workspaceId) ||
    workspaceId === '00000000-0000-0000-0000-000000000000'
  ) {
    throw new ProximityVoluntaryError('InvalidOrganisation')
  }
  if (params.workspaceMasterKey.length !== 32 || isAllZero(params.workspaceMasterKey)) {
    throw new ProximityVoluntaryError('InvalidKeyMaterial')
  }
  let raw: Uint8Array
  try {
    raw = hexToBytes(params.tokenHex)
  } catch {
    throw new ProximityVoluntaryError('MalformedToken')
  }
  if (
    raw.length !== PROXIMITY_TOKEN_BYTE_LENGTH ||
    raw[0] !== 0x4b ||
    raw[1] !== 0x54 ||
    raw[2] !== 0x01 ||
    raw[3] !== 0x00
  ) {
    throw new ProximityVoluntaryError('MalformedToken')
  }
  const view = new DataView(raw.buffer, raw.byteOffset, raw.byteLength)
  const epoch = view.getUint32(4, false)
  const counter = view.getUint32(8, false)
  const pseudonym = raw.subarray(12, 20)
  const suppliedMac = raw.subarray(20, 32)

  const now = Math.max(0, Math.trunc(params.nowUnixSeconds))
  const currentEpoch = Math.floor(now / PROXIMITY_EPOCH_ROTATION_SECS) >>> 0
  const allowedEpochs = [currentEpoch]
  const offset = now % PROXIMITY_EPOCH_ROTATION_SECS
  if (offset < PROXIMITY_EPOCH_SKEW_SECS && currentEpoch > 0) allowedEpochs.push(currentEpoch - 1)
  if (offset >= PROXIMITY_EPOCH_ROTATION_SECS - PROXIMITY_EPOCH_SKEW_SECS) {
    allowedEpochs.push(currentEpoch + 1)
  }
  if (!allowedEpochs.includes(epoch)) {
    throw new ProximityVoluntaryError('ExpiredToken')
  }

  const eventScope = (params.eventScope ?? 'default').trim() || 'default'
  const epochBytes = encodeUint32BE(epoch)
  const epochMacKey = hkdfSha256(
    UTF8_ENCODER.encode(`${workspaceId}:${eventScope}`),
    params.workspaceMasterKey,
    concatBytes(UTF8_ENCODER.encode('kodera.proximity.w9.epoch-mac.v1:'), epochBytes),
    32
  )
  const orgBytes = UTF8_ENCODER.encode(workspaceId)
  const scopeBytes = UTF8_ENCODER.encode(eventScope)
  const macInput = concatBytes(
    UTF8_ENCODER.encode('kodera.proximity.w9.token-mac.v1:'),
    new Uint8Array([orgBytes.length & 0xff]),
    orgBytes,
    new Uint8Array([scopeBytes.length & 0xff]),
    scopeBytes,
    raw.subarray(0, 20)
  )
  const expectedMac = hmacSha256(epochMacKey, macInput).subarray(0, 12)
  if (!constantTimeEqual(expectedMac, suppliedMac)) {
    throw new ProximityVoluntaryError('AuthenticationFailed')
  }

  return {
    raw,
    tokenHex: bytesToHex(raw),
    epoch,
    counter,
    rollingPseudonymHex: bytesToHex(pseudonym),
  }
}

/** Verifies one issued epoch without deriving any future authority; caller owns replay admission. */
export function verifyEpochProximityToken(params: {
  readonly tokenHex: string
  readonly workspaceId: string
  readonly eventScope?: string | undefined
  readonly epochMacKey: Uint8Array
  readonly epoch: number
  readonly epochExpiresAt: number
  readonly nowUnixSeconds: number
}): DecodedRotatingProximityToken {
  validateEpochProximityLease(params)
  const workspaceId = normalizeWorkspaceUuid(params.workspaceId)
  if (
    !CANONICAL_UUID_RE.test(workspaceId) ||
    workspaceId === '00000000-0000-0000-0000-000000000000'
  ) {
    throw new ProximityVoluntaryError('InvalidOrganisation')
  }
  if (params.epochMacKey.length !== 32 || isAllZero(params.epochMacKey)) {
    throw new ProximityVoluntaryError('InvalidKeyMaterial')
  }
  let raw: Uint8Array
  try {
    raw = hexToBytes(params.tokenHex)
  } catch {
    throw new ProximityVoluntaryError('MalformedToken')
  }
  if (
    raw.length !== PROXIMITY_TOKEN_BYTE_LENGTH ||
    raw[0] !== 0x4b ||
    raw[1] !== 0x54 ||
    raw[2] !== 0x01 ||
    raw[3] !== 0x00
  ) {
    throw new ProximityVoluntaryError('MalformedToken')
  }
  const view = new DataView(raw.buffer, raw.byteOffset, raw.byteLength)
  const epoch = view.getUint32(4, false)
  const counter = view.getUint32(8, false)
  const pseudonym = raw.subarray(12, 20)
  const suppliedMac = raw.subarray(20, 32)

  if (epoch !== params.epoch) throw new ProximityVoluntaryError('ExpiredToken')

  const eventScope = normalizeScope(params.eventScope)
  const epochMacKey = params.epochMacKey
  const orgBytes = UTF8_ENCODER.encode(workspaceId)
  const scopeBytes = UTF8_ENCODER.encode(eventScope)
  const macInput = concatBytes(
    UTF8_ENCODER.encode('kodera.proximity.w9.token-mac.v1:'),
    new Uint8Array([orgBytes.length & 0xff]),
    orgBytes,
    new Uint8Array([scopeBytes.length & 0xff]),
    scopeBytes,
    raw.subarray(0, 20)
  )
  const expectedMac = hmacSha256(epochMacKey, macInput).subarray(0, 12)
  if (!constantTimeEqual(expectedMac, suppliedMac)) {
    throw new ProximityVoluntaryError('AuthenticationFailed')
  }

  return {
    raw,
    tokenHex: bytesToHex(raw),
    epoch,
    counter,
    rollingPseudonymHex: bytesToHex(pseudonym),
  }
}

/**
 * Stateful BLE RSSI distance-band classifier (`[-127, 20]` dBm, rejecting Bluetooth `127` sentinel)
 * with dead-zone hysteresis (`-55/-61` and `-75/-81`).
 */
export class RssiDistanceClassifier {
  private currentBand: ProximityDistanceBand | null = null
  readonly immediateEnterDbm: number
  readonly immediateExitDbm: number
  readonly nearEnterDbm: number
  readonly nearExitDbm: number

  constructor(options?: {
    readonly immediateEnterDbm?: number | undefined
    readonly immediateExitDbm?: number | undefined
    readonly nearEnterDbm?: number | undefined
    readonly nearExitDbm?: number | undefined
  }) {
    this.immediateEnterDbm = options?.immediateEnterDbm ?? -55
    this.immediateExitDbm = options?.immediateExitDbm ?? -61
    this.nearEnterDbm = options?.nearEnterDbm ?? -75
    this.nearExitDbm = options?.nearExitDbm ?? -81
  }

  observe(rssiDbm: number): ProximityDistanceBand {
    if (!Number.isInteger(rssiDbm) || rssiDbm < -127 || rssiDbm > 20) {
      throw new ProximityVoluntaryError('InvalidRssi')
    }
    let next: ProximityDistanceBand
    if (this.currentBand === null) {
      next =
        rssiDbm >= this.immediateEnterDbm
          ? 'immediate'
          : rssiDbm >= this.nearEnterDbm
            ? 'near'
            : 'ambient'
    } else if (this.currentBand === 'immediate') {
      next =
        rssiDbm >= this.immediateExitDbm
          ? 'immediate'
          : rssiDbm >= this.nearExitDbm
            ? 'near'
            : 'ambient'
    } else if (this.currentBand === 'near') {
      next =
        rssiDbm >= this.immediateEnterDbm
          ? 'immediate'
          : rssiDbm >= this.nearExitDbm
            ? 'near'
            : 'ambient'
    } else {
      next =
        rssiDbm >= this.immediateEnterDbm
          ? 'immediate'
          : rssiDbm >= this.nearEnterDbm
            ? 'near'
            : 'ambient'
    }
    this.currentBand = next
    return next
  }

  reset(): void {
    this.currentBand = null
  }
}

export interface VoluntaryProximityPeer {
  readonly peerId: string
  readonly handle: string
  readonly statusNote: string
  readonly distanceBand: ProximityDistanceBand
  readonly viaLanMdnsQuic: boolean
  readonly rssiDbm?: number | undefined
  readonly expiresAtUnixSeconds: number
}

export interface VoluntaryCheckInRecord {
  readonly workspaceId: string
  readonly eventScope: string
  readonly rollingPseudonymHex: string
  readonly tokenHex: string
  readonly statusNote: string
  readonly checkedInAtUnixSeconds: number
  readonly expiresAtUnixSeconds: number
  readonly durationSeconds: ProximityDurationSeconds
}

export interface ProximityVoluntaryCheckInInput {
  readonly workspaceId: string
  readonly eventScope?: string | undefined
  readonly durationSeconds: ProximityDurationSeconds
  readonly statusNote: string
  readonly nowUnixSeconds?: number | undefined
}

export interface ProximityVoluntaryBrokerAdapter {
  checkIn(input: ProximityVoluntaryCheckInInput): Promise<{
    readonly record: VoluntaryCheckInRecord
    readonly peers: readonly VoluntaryProximityPeer[]
  }>
  listNearby(params: {
    readonly workspaceId: string
    readonly eventScope?: string | undefined
    readonly nowUnixSeconds?: number | undefined
  }): Promise<readonly VoluntaryProximityPeer[]>
  leaveProximity(params: {
    readonly workspaceId: string
    readonly eventScope?: string | undefined
  }): Promise<void>
}

interface StoredParticipant {
  readonly participantId: string
  readonly workspaceId: string
  readonly eventScope: string
  readonly record: VoluntaryCheckInRecord
  readonly distanceBand: ProximityDistanceBand
  readonly viaLanMdnsQuic: boolean
  readonly rssiDbm?: number | undefined
}

/**
 * Deterministic zero-persistence voluntary check-in broker matching `/api/v1/proximity/*` rules:
 * strict Zero-GPS refusal, workspace + eventScope isolation, mutual opt-in visibility, TTL auto-purge,
 * and instant wipe on `leaveProximity`.
 */
export class InMemoryProximityVoluntaryBroker {
  private readonly workspaceMasterKey: Uint8Array
  private readonly entries = new Map<string, StoredParticipant>()
  private emissionCounter = 0

  constructor(workspaceMasterKey: Uint8Array) {
    if (workspaceMasterKey.length !== 32 || isAllZero(workspaceMasterKey)) {
      throw new ProximityVoluntaryError('InvalidKeyMaterial')
    }
    this.workspaceMasterKey = new Uint8Array(workspaceMasterKey)
  }

  forParticipant(
    participantId: string,
    deviceSeed: Uint8Array,
    radioMeta?: {
      readonly rssiDbm?: number | undefined
      readonly viaLanMdnsQuic?: boolean | undefined
    }
  ): ProximityVoluntaryBrokerAdapter {
    const classifier = new RssiDistanceClassifier()
    return {
      checkIn: async (input) => {
        assertZeroGpsPayload(input)
        if (!PROXIMITY_DURATION_PRESETS.includes(input.durationSeconds)) {
          throw new ProximityVoluntaryError('InvalidDuration')
        }
        const now = Math.trunc(input.nowUnixSeconds ?? Date.now() / 1000)
        this.purgeExpired(now)
        const eventScope = (input.eventScope ?? 'default').trim() || 'default'
        const statusNote = validateProximityStatusNote(input.statusNote)
        const minted = mintRotatingProximityToken({
          workspaceId: input.workspaceId,
          eventScope,
          workspaceMasterKey: this.workspaceMasterKey,
          deviceSeed,
          nowUnixSeconds: now,
          counter: this.emissionCounter,
        })
        this.emissionCounter = (this.emissionCounter + 1) >>> 0

        const verified = verifyRotatingProximityToken({
          tokenHex: minted.tokenHex,
          workspaceId: input.workspaceId,
          eventScope,
          workspaceMasterKey: this.workspaceMasterKey,
          nowUnixSeconds: now,
        })

        const record: VoluntaryCheckInRecord = {
          workspaceId: input.workspaceId.trim().toLowerCase(),
          eventScope,
          rollingPseudonymHex: verified.rollingPseudonymHex,
          tokenHex: verified.tokenHex,
          statusNote,
          checkedInAtUnixSeconds: now,
          expiresAtUnixSeconds: now + input.durationSeconds,
          durationSeconds: input.durationSeconds,
        }
        const band =
          radioMeta?.rssiDbm !== undefined ? classifier.observe(radioMeta.rssiDbm) : 'near'

        this.entries.set(this.keyOf(record.workspaceId, eventScope, participantId), {
          participantId,
          workspaceId: record.workspaceId,
          eventScope,
          record,
          distanceBand: band,
          viaLanMdnsQuic: radioMeta?.viaLanMdnsQuic ?? true,
          rssiDbm: radioMeta?.rssiDbm,
        })

        return {
          record,
          peers: this.peersFor(record.workspaceId, eventScope, participantId, now),
        }
      },

      listNearby: async (params) => {
        assertZeroGpsPayload(params)
        const now = Math.trunc(params.nowUnixSeconds ?? Date.now() / 1000)
        this.purgeExpired(now)
        const workspaceId = params.workspaceId.trim().toLowerCase()
        const eventScope = (params.eventScope ?? 'default').trim() || 'default'
        if (!this.entries.has(this.keyOf(workspaceId, eventScope, participantId))) {
          throw new ProximityVoluntaryError('CallerNotCheckedIn')
        }
        return this.peersFor(workspaceId, eventScope, participantId, now)
      },

      leaveProximity: async (params) => {
        assertZeroGpsPayload(params)
        const workspaceId = params.workspaceId.trim().toLowerCase()
        const eventScope = (params.eventScope ?? 'default').trim() || 'default'
        this.entries.delete(this.keyOf(workspaceId, eventScope, participantId))
        classifier.reset()
      },
    }
  }

  private keyOf(workspaceId: string, eventScope: string, participantId: string): string {
    return `${workspaceId}::${eventScope}::${participantId}`
  }

  private purgeExpired(nowUnixSeconds: number): void {
    for (const [key, entry] of this.entries.entries()) {
      if (nowUnixSeconds >= entry.record.expiresAtUnixSeconds) {
        this.entries.delete(key)
      }
    }
  }

  private peersFor(
    workspaceId: string,
    eventScope: string,
    callerId: string,
    nowUnixSeconds: number
  ): VoluntaryProximityPeer[] {
    this.purgeExpired(nowUnixSeconds)
    const out: VoluntaryProximityPeer[] = []
    for (const entry of this.entries.values()) {
      if (
        entry.workspaceId === workspaceId &&
        entry.eventScope === eventScope &&
        entry.participantId !== callerId
      ) {
        out.push({
          peerId: entry.record.rollingPseudonymHex,
          handle: `prox-${entry.record.rollingPseudonymHex.slice(0, 8)}`,
          statusNote: entry.record.statusNote,
          distanceBand: entry.distanceBand,
          viaLanMdnsQuic: entry.viaLanMdnsQuic,
          rssiDbm: entry.rssiDbm,
          expiresAtUnixSeconds: entry.record.expiresAtUnixSeconds,
        })
      }
    }
    return out
  }
}

export type ProximityRadioTransport = 'ble' | 'mdns_quic' | 'hybrid'

export interface ProximityHttpResult {
  readonly status: number
  readonly body: unknown
}

export type ProximityApiTransport = (request: {
  readonly method: 'GET' | 'POST'
  readonly path: string
  readonly query?: Readonly<Record<string, string>> | undefined
  readonly body?: Readonly<Record<string, unknown>> | undefined
}) => Promise<ProximityHttpResult>

export interface ProximityBootstrapMaterial {
  readonly workspaceId: string
  readonly eventScope: string
  readonly epochMacKey: Uint8Array
  readonly epochExpiresAt: number
  readonly epoch: number
  readonly epochRotationSeconds: number
}

export interface ProximityObservedTokenObservation {
  readonly beaconTokenHex: string
  readonly distanceBand?: ProximityDistanceBand | undefined
  readonly transport?: ProximityRadioTransport | undefined
}

export interface HttpProximityBrokerSession extends ProximityVoluntaryBrokerAdapter {
  bootstrap(params: {
    readonly workspaceId: string
    readonly eventScope?: string | undefined
  }): Promise<ProximityBootstrapMaterial>
  resolveObservedTokens(params: {
    readonly workspaceId: string
    readonly eventScope?: string | undefined
    readonly observedTokens: readonly ProximityObservedTokenObservation[]
  }): Promise<readonly VoluntaryProximityPeer[]>
}

function normalizeWorkspaceUuid(rawWorkspaceId: string): string {
  const workspaceId = rawWorkspaceId.trim().toLowerCase()
  if (
    !CANONICAL_UUID_RE.test(workspaceId) ||
    workspaceId === '00000000-0000-0000-0000-000000000000'
  ) {
    throw new ProximityVoluntaryError('InvalidOrganisation')
  }
  return workspaceId
}

function normalizeScope(rawScope?: string): string {
  const scope = (rawScope ?? 'default').trim() || 'default'
  if (scope.length > 64 || !/^[a-zA-Z0-9][a-zA-Z0-9._:-]*$/.test(scope)) {
    throw new ProximityVoluntaryError('InvalidScope')
  }
  return scope
}

function isObjectRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function throwForProximityHttpFailure(result: ProximityHttpResult): never {
  const body = isObjectRecord(result.body) ? result.body : {}
  const problemType = typeof body['type'] === 'string' ? body['type'] : ''
  const reason = typeof body['reason'] === 'string' ? body['reason'] : ''

  if (
    problemType.endsWith('/gps-coordinates-forbidden') ||
    reason === 'gps_coordinates_forbidden'
  ) {
    throw new ProximityVoluntaryError('ForbiddenGpsCoordinates')
  }
  if (result.status === 401) {
    throw new ProximityVoluntaryError('AuthenticationFailed')
  }
  if (
    result.status === 403 &&
    (problemType.endsWith('/opt-in-required') || reason === 'caller_not_checked_in')
  ) {
    throw new ProximityVoluntaryError('CallerNotCheckedIn')
  }
  if (result.status === 403 || result.status === 404) {
    throw new ProximityVoluntaryError('WorkspaceAccessDenied')
  }
  if (reason === 'token_epoch_expired' || problemType.endsWith('/expired-proximity-token')) {
    throw new ProximityVoluntaryError('ExpiredToken')
  }
  if (reason === 'invalid_beacon_proof' || problemType.endsWith('/invalid-proximity-proof')) {
    throw new ProximityVoluntaryError('AuthenticationFailed')
  }
  if (reason === 'status_note_too_long' || reason === 'invalid_status_note') {
    throw new ProximityVoluntaryError('InvalidStatusNote')
  }
  if (reason === 'ttl_out_of_bounds' || reason === 'invalid_ttl_seconds') {
    throw new ProximityVoluntaryError('InvalidDuration')
  }
  throw new ProximityVoluntaryError('BrokerRequestFailed', `HTTP ${result.status}`)
}

function parseWirePeer(item: unknown): VoluntaryProximityPeer {
  if (!isObjectRecord(item)) {
    throw new ProximityVoluntaryError('BrokerRequestFailed', 'Malformed peer payload')
  }
  const handle = typeof item['handle'] === 'string' ? item['handle'] : ''
  const pseudonym = typeof item['rolling_pseudonym'] === 'string' ? item['rolling_pseudonym'] : ''
  const statusNote = typeof item['status_note'] === 'string' ? item['status_note'] : ''
  const bandRaw = item['distance_band']
  const distanceBand: ProximityDistanceBand =
    bandRaw === 'immediate' || bandRaw === 'near' || bandRaw === 'ambient' ? bandRaw : 'near'
  const transportRaw = item['transport']
  const viaLanMdnsQuic = transportRaw === 'mdns_quic' || transportRaw === 'hybrid'
  const expiresAt = typeof item['expires_at'] === 'number' ? Math.trunc(item['expires_at']) : 0
  if (!handle || expiresAt <= 0) {
    throw new ProximityVoluntaryError('BrokerRequestFailed', 'Incomplete peer summary')
  }
  return {
    peerId: pseudonym || handle,
    handle,
    statusNote,
    distanceBand,
    viaLanMdnsQuic,
    expiresAtUnixSeconds: expiresAt,
  }
}

/**
 * Obtains the scoped workspace beacon key (`POST /api/v1/proximity/bootstrap`) required to mint
 * wire-compatible `KT\x01` 15-minute rotating HKDF-SHA256 proximity tokens.
 */
export async function bootstrapProximityWorkspace(params: {
  readonly transport: ProximityApiTransport
  readonly workspaceId: string
  readonly eventScope?: string | undefined
  readonly nowUnixSeconds?: number | undefined
}): Promise<ProximityBootstrapMaterial> {
  assertZeroGpsPayload({ workspaceId: params.workspaceId, eventScope: params.eventScope })
  const workspaceId = normalizeWorkspaceUuid(params.workspaceId)
  const eventScope = normalizeScope(params.eventScope)

  const response = await params.transport({
    method: 'POST',
    path: '/api/v1/proximity/bootstrap',
    body: {
      workspace_id: workspaceId,
      event_scope: eventScope,
    },
  })
  if (response.status !== 200) {
    throwForProximityHttpFailure(response)
  }
  if (!isObjectRecord(response.body)) {
    throw new ProximityVoluntaryError('BrokerRequestFailed', 'Malformed bootstrap response')
  }
  const keyHex = response.body['epoch_mac_key']
  const epoch = response.body['epoch']
  const rotationSeconds = response.body['epoch_rotation_seconds']
  const epochExpiresAt = response.body['epoch_expires_at']
  if (
    Object.keys(response.body).sort().join(',') !==
      'epoch,epoch_expires_at,epoch_mac_key,epoch_rotation_seconds,event_scope,workspace_id' ||
    response.body['workspace_id'] !== workspaceId ||
    response.body['event_scope'] !== eventScope ||
    typeof epochExpiresAt !== 'number' ||
    typeof keyHex !== 'string' ||
    keyHex.length !== 64 ||
    !/^[0-9a-f]{64}$/.test(keyHex) ||
    typeof epoch !== 'number' ||
    !Number.isInteger(epoch) ||
    epoch < 0 ||
    rotationSeconds !== PROXIMITY_EPOCH_ROTATION_SECS
  ) {
    throw new ProximityVoluntaryError('InvalidKeyMaterial', 'Invalid bootstrap key material')
  }
  const epochMacKey = hexToBytes(keyHex)
  if (epochMacKey.length !== 32 || isAllZero(epochMacKey)) {
    throw new ProximityVoluntaryError('InvalidKeyMaterial')
  }
  validateEpochProximityLease({
    epochMacKey,
    epoch,
    epochExpiresAt,
    nowUnixSeconds: params.nowUnixSeconds ?? Math.floor(Date.now() / 1000),
  })
  return {
    workspaceId,
    eventScope,
    epochMacKey,
    epochExpiresAt,
    epoch,
    epochRotationSeconds: rotationSeconds,
  }
}

/**
 * End-to-end client bootstrap + `KT\x01` HKDF token mint + voluntary `/api/v1/proximity/checkin`
 * + initial `/api/v1/proximity/nearby` snapshot.
 */
export async function bootstrapAndCheckInProximity(params: {
  readonly transport: ProximityApiTransport
  readonly workspaceId: string
  readonly deviceSeed: Uint8Array
  readonly durationSeconds: ProximityDurationSeconds
  readonly statusNote: string
  readonly eventScope?: string | undefined
  readonly handle?: string | undefined
  readonly radioTransport?: ProximityRadioTransport | undefined
  readonly distanceBand?: ProximityDistanceBand | undefined
  readonly nowUnixSeconds?: number | undefined
  readonly counter?: number | undefined
}): Promise<{
  readonly bootstrap: ProximityBootstrapMaterial
  readonly record: VoluntaryCheckInRecord
  readonly peers: readonly VoluntaryProximityPeer[]
}> {
  assertZeroGpsPayload({
    workspaceId: params.workspaceId,
    eventScope: params.eventScope,
    durationSeconds: params.durationSeconds,
    statusNote: params.statusNote,
    handle: params.handle,
  })
  if (!PROXIMITY_DURATION_PRESETS.includes(params.durationSeconds)) {
    throw new ProximityVoluntaryError('InvalidDuration')
  }
  const statusNote = validateProximityStatusNote(params.statusNote)
  const bootstrap = await bootstrapProximityWorkspace({
    transport: params.transport,
    workspaceId: params.workspaceId,
    eventScope: params.eventScope,
    nowUnixSeconds: params.nowUnixSeconds,
  })
  const effectiveNow =
    params.nowUnixSeconds !== undefined
      ? Math.trunc(params.nowUnixSeconds)
      : Math.floor(Date.now() / 1000)
  let minted: DecodedRotatingProximityToken
  try {
    minted = mintEpochProximityToken({
      workspaceId: bootstrap.workspaceId,
      eventScope: bootstrap.eventScope,
      epochMacKey: bootstrap.epochMacKey,
      epoch: bootstrap.epoch,
      epochExpiresAt: bootstrap.epochExpiresAt,
      deviceSeed: params.deviceSeed,
      nowUnixSeconds: effectiveNow,
      counter: params.counter ?? 0,
    })
  } finally {
    // HTTP check-in retains no radio capability; raw bootstrap callers own their lease lifecycle.
    bootstrap.epochMacKey.fill(0)
  }

  const checkInBody: Record<string, unknown> = {
    workspace_id: bootstrap.workspaceId,
    beacon_token: minted.tokenHex,
    event_scope: bootstrap.eventScope,
    ttl_seconds: params.durationSeconds,
    status_note: statusNote,
    transport: params.radioTransport ?? 'hybrid',
    distance_band: params.distanceBand ?? 'near',
  }
  if (params.handle !== undefined && params.handle.trim() !== '') {
    checkInBody['handle'] = params.handle.trim()
  }

  const checkInRes = await params.transport({
    method: 'POST',
    path: '/api/v1/proximity/checkin',
    body: checkInBody,
  })
  if (checkInRes.status !== 201) {
    throwForProximityHttpFailure(checkInRes)
  }
  if (!isObjectRecord(checkInRes.body) || checkInRes.body['gps_persisted'] !== false) {
    throw new ProximityVoluntaryError('BrokerRequestFailed', 'Malformed checkin response')
  }
  const expiresAt =
    typeof checkInRes.body['expires_at'] === 'number'
      ? Math.trunc(checkInRes.body['expires_at'])
      : effectiveNow + params.durationSeconds
  const serverPseudonym =
    typeof checkInRes.body['rolling_pseudonym'] === 'string'
      ? checkInRes.body['rolling_pseudonym']
      : minted.rollingPseudonymHex

  const nearbyRes = await params.transport({
    method: 'GET',
    path: '/api/v1/proximity/nearby',
    query: {
      workspace_id: bootstrap.workspaceId,
      event_scope: bootstrap.eventScope,
    },
  })
  if (nearbyRes.status !== 200) {
    throwForProximityHttpFailure(nearbyRes)
  }
  const rawPeers =
    isObjectRecord(nearbyRes.body) && Array.isArray(nearbyRes.body['peers'])
      ? nearbyRes.body['peers']
      : []

  return {
    bootstrap,
    record: {
      workspaceId: bootstrap.workspaceId,
      eventScope: bootstrap.eventScope,
      rollingPseudonymHex: serverPseudonym,
      tokenHex: minted.tokenHex,
      statusNote,
      checkedInAtUnixSeconds: expiresAt - params.durationSeconds,
      expiresAtUnixSeconds: expiresAt,
      durationSeconds: params.durationSeconds,
    },
    peers: rawPeers.map(parseWirePeer),
  }
}

/**
 * Real-service HTTP implementation of `ProximityVoluntaryBrokerAdapter` backed by
 * `/api/v1/proximity/{bootstrap,checkin,nearby,resolve,checkout}`.
 */
export function createHttpProximityVoluntaryBroker(options: {
  readonly transport: ProximityApiTransport
  readonly deviceSeed: Uint8Array
  readonly handle?: string | undefined
  readonly radioTransport?: ProximityRadioTransport | undefined
  readonly rssiDbm?: number | undefined
}): HttpProximityBrokerSession {
  if (options.deviceSeed.length !== 32 || isAllZero(options.deviceSeed)) {
    throw new ProximityVoluntaryError('InvalidKeyMaterial')
  }
  const seedCopy = new Uint8Array(options.deviceSeed)
  const classifier = new RssiDistanceClassifier()
  let counter = 0

  return {
    bootstrap: (params) =>
      bootstrapProximityWorkspace({
        transport: options.transport,
        workspaceId: params.workspaceId,
        eventScope: params.eventScope,
      }),

    checkIn: async (input) => {
      const distanceBand =
        options.rssiDbm !== undefined ? classifier.observe(options.rssiDbm) : 'near'
      const nextCounter = counter
      counter = (counter + 1) >>> 0
      const { record, peers } = await bootstrapAndCheckInProximity({
        transport: options.transport,
        workspaceId: input.workspaceId,
        eventScope: input.eventScope,
        deviceSeed: seedCopy,
        durationSeconds: input.durationSeconds,
        statusNote: input.statusNote,
        handle: options.handle,
        radioTransport: options.radioTransport,
        distanceBand,
        nowUnixSeconds: input.nowUnixSeconds,
        counter: nextCounter,
      })
      return { record, peers }
    },

    listNearby: async (params) => {
      assertZeroGpsPayload(params)
      const workspaceId = normalizeWorkspaceUuid(params.workspaceId)
      const eventScope = normalizeScope(params.eventScope)
      const res = await options.transport({
        method: 'GET',
        path: '/api/v1/proximity/nearby',
        query: {
          workspace_id: workspaceId,
          event_scope: eventScope,
        },
      })
      if (res.status !== 200) {
        throwForProximityHttpFailure(res)
      }
      const rawPeers =
        isObjectRecord(res.body) && Array.isArray(res.body['peers']) ? res.body['peers'] : []
      return rawPeers.map(parseWirePeer)
    },

    resolveObservedTokens: async (params) => {
      assertZeroGpsPayload(params)
      const workspaceId = normalizeWorkspaceUuid(params.workspaceId)
      const eventScope = normalizeScope(params.eventScope)
      const observedPayload = params.observedTokens.map((item) => {
        const entry: Record<string, unknown> = { beacon_token: item.beaconTokenHex }
        if (item.distanceBand !== undefined) entry['distance_band'] = item.distanceBand
        if (item.transport !== undefined) entry['transport'] = item.transport
        return entry
      })
      const res = await options.transport({
        method: 'POST',
        path: '/api/v1/proximity/resolve',
        body: {
          workspace_id: workspaceId,
          event_scope: eventScope,
          observed_tokens: observedPayload,
        },
      })
      if (res.status !== 200) {
        throwForProximityHttpFailure(res)
      }
      const rawPeers =
        isObjectRecord(res.body) && Array.isArray(res.body['peers']) ? res.body['peers'] : []
      return rawPeers.map(parseWirePeer)
    },

    leaveProximity: async (params) => {
      assertZeroGpsPayload(params)
      const workspaceId = normalizeWorkspaceUuid(params.workspaceId)
      const eventScope = normalizeScope(params.eventScope)
      const res = await options.transport({
        method: 'POST',
        path: '/api/v1/proximity/checkout',
        body: {
          workspace_id: workspaceId,
          event_scope: eventScope,
        },
      })
      if (res.status !== 200) {
        throwForProximityHttpFailure(res)
      }
      classifier.reset()
    },
  }
}
