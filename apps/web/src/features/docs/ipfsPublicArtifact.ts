import { permitsPlaintext, type RoomBoundary } from '../confidential/room-boundary'

/**
 * Experimental content identifiers for public Drive artifacts (issue #228).
 *
 * Everything here is local computation: a CIDv1 (`raw` / `sha2-256`) is the SHA-256 of the
 * bytes, from WebCrypto, behind a fixed four-byte header, written in RFC 4648 lowercase base32
 * with the `b` multibase prefix. Nothing is fetched, pinned or uploaded, and no IPFS gateway is
 * ever contacted from the browser: the page's CSP `connect-src` does not allow it, and a
 * content identifier needs no network to compute.
 */

const CIDV1_VERSION = 0x01
const CODEC_RAW = 0x55
const CODEC_DAG_PB = 0x70
const MULTIHASH_SHA2_256 = 0x12
const SHA2_256_DIGEST_BYTES = 0x20
const CIDV1_SHA2_256_BYTES = 36
/** `b` + ceil(36 × 8 / 5) base32 characters. */
export const CIDV1_SHA2_256_LENGTH = 59
const MAX_CID_INPUT_LENGTH = 128
const BASE32_ALPHABET = 'abcdefghijklmnopqrstuvwxyz234567'

export type CidCodec = 'raw' | 'dag-pb'

export interface ParsedCidV1 {
  readonly cid: string
  readonly version: 1
  readonly codec: CidCodec
  readonly multihash: 'sha2-256'
  readonly digestHex: string
}

export type InvalidCidReason =
  | 'empty-or-too-long'
  | 'path'
  | 'cid-v0'
  | 'uppercase'
  | 'multibase'
  | 'alphabet'
  | 'non-canonical'
  | 'version'
  | 'codec'
  | 'multihash'
  | 'truncated'
  | 'trailing-bytes'

export class InvalidCidError extends Error {
  readonly reason: InvalidCidReason

  constructor(reason: InvalidCidReason) {
    super(`Invalid CIDv1: ${reason}`)
    this.name = 'InvalidCidError'
    this.reason = reason
  }
}

export function encodeBase32Lower(bytes: Uint8Array): string {
  let out = ''
  let buffer = 0
  let bits = 0
  for (const byte of bytes) {
    buffer = ((buffer << 8) | byte) & 0xffff
    bits += 8
    while (bits >= 5) {
      out += BASE32_ALPHABET[(buffer >>> (bits - 5)) & 31]
      bits -= 5
    }
  }
  if (bits > 0) out += BASE32_ALPHABET[(buffer << (5 - bits)) & 31]
  return out
}

/** Strict: lowercase alphabet, no padding, fewer than five leftover bits and all of them zero. */
function decodeBase32Lower(text: string): Uint8Array {
  const out: number[] = []
  let buffer = 0
  let bits = 0
  for (const char of text) {
    const value = BASE32_ALPHABET.indexOf(char)
    if (value < 0) throw new InvalidCidError('alphabet')
    buffer = ((buffer << 5) | value) & 0xffff
    bits += 5
    if (bits >= 8) {
      out.push((buffer >>> (bits - 8)) & 0xff)
      bits -= 8
    }
  }
  if (bits >= 5 || (buffer & ((1 << bits) - 1)) !== 0) throw new InvalidCidError('non-canonical')
  return Uint8Array.from(out)
}

function toHex(bytes: Uint8Array): string {
  return Array.from(bytes, (byte) => byte.toString(16).padStart(2, '0')).join('')
}

/**
 * Accepts exactly one shape: `b` multibase (lowercase base32), version 1, codec `raw` (0x55) or
 * `dag-pb` (0x70), a `sha2-256` multihash (0x12) with a 32-byte digest, and nothing after it.
 * CIDv0, uppercase, other multibases, paths, queries, fragments and malformed bytes throw an
 * `InvalidCidError` naming the reason.
 */
export function parseAndValidateCidV1(cid: string): ParsedCidV1 {
  if (typeof cid !== 'string' || cid.length === 0 || cid.length > MAX_CID_INPUT_LENGTH)
    throw new InvalidCidError('empty-or-too-long')
  if (/[/\\?#%\s]/u.test(cid) || cid.includes('..')) throw new InvalidCidError('path')
  if (cid.startsWith('Qm')) throw new InvalidCidError('cid-v0')
  if (cid !== cid.toLowerCase()) throw new InvalidCidError('uppercase')
  if (!cid.startsWith('b')) throw new InvalidCidError('multibase')
  const bytes = decodeBase32Lower(cid.slice(1))
  if (bytes.length < 4) throw new InvalidCidError('truncated')
  if (bytes[0] !== CIDV1_VERSION) throw new InvalidCidError('version')
  if (bytes[1] !== CODEC_RAW && bytes[1] !== CODEC_DAG_PB) throw new InvalidCidError('codec')
  if (bytes[2] !== MULTIHASH_SHA2_256 || bytes[3] !== SHA2_256_DIGEST_BYTES)
    throw new InvalidCidError('multihash')
  if (bytes.length < CIDV1_SHA2_256_BYTES) throw new InvalidCidError('truncated')
  if (bytes.length > CIDV1_SHA2_256_BYTES) throw new InvalidCidError('trailing-bytes')
  return {
    cid,
    version: 1,
    codec: bytes[1] === CODEC_RAW ? 'raw' : 'dag-pb',
    multihash: 'sha2-256',
    digestHex: toHex(bytes.subarray(4)),
  }
}

/** The CIDv1 of `bytes` as one raw block, e.g. `bafkrei…` (59 characters). */
export async function computeRawSha256CidV1(bytes: Uint8Array): Promise<string> {
  // A copy owns a plain ArrayBuffer, whatever backs the caller's view.
  const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', new Uint8Array(bytes)))
  const cidBytes = new Uint8Array(CIDV1_SHA2_256_BYTES)
  cidBytes.set([CIDV1_VERSION, CODEC_RAW, MULTIHASH_SHA2_256, SHA2_256_DIGEST_BYTES], 0)
  cidBytes.set(digest, 4)
  return `b${encodeBase32Lower(cidBytes)}`
}

/**
 * True only when `cid` is a valid raw sha2-256 CIDv1 of exactly these bytes. An invalid CID is
 * `false`, never an exception; a `dag-pb` CID addresses a UnixFS node, not the bytes, and is
 * never equal to the raw CID computed here.
 */
export async function verifyBytesMatchCidV1(bytes: Uint8Array, cid: string): Promise<boolean> {
  let parsed: ParsedCidV1
  try {
    parsed = parseAndValidateCidV1(cid)
  } catch {
    return false
  }
  return (await computeRawSha256CidV1(bytes)) === parsed.cid
}

export function ipfsUriFor(cid: string): string {
  return `ipfs://${parseAndValidateCidV1(cid).cid}`
}

export interface ExperimentalPublicIpfsContext {
  /** The active room's transport boundary; `undefined` (not known) is refused. */
  readonly roomBoundary: RoomBoundary | undefined
  /**
   * Affirmative proof that the active room is open to every member: `true` only when its
   * access facts say so (see `channelAccessIsAffirmativelyPublic`). Anything else is refused.
   */
  readonly publicUnrestricted: boolean
}

/**
 * Fails closed: experimental IPFS identifiers are offered only in a room whose boundary
 * permits plaintext (`ordinary` or `community`) and that is affirmatively open to every
 * member, until end-to-end encrypted private sharing is supported.
 */
export function canUseExperimentalPublicIpfs({
  roomBoundary,
  publicUnrestricted,
}: ExperimentalPublicIpfsContext): boolean {
  return roomBoundary !== undefined && permitsPlaintext(roomBoundary) && publicUnrestricted === true
}

/**
 * The access facts a channel may carry. Core's member-facing channel list does not always
 * populate them, which is why every one of them is optional here and why their absence is a
 * refusal, never a default.
 */
export interface IpfsChannelAccessFacts {
  /** Agent contract audience: only `all` is open to every member; `listed` is restricted. */
  readonly audience?: unknown
  /** Explicit attestation that the channel is open to every member, when no audience is given. */
  readonly publicUnrestricted?: unknown
  /** Core `ChannelAccess.visibility`: `organisation` is open, `restricted` is not. */
  readonly visibility?: unknown
  /**
   * Under `audience: all`, the members the channel excludes: any exclusion is a refusal, and
   * `audience: all` without an explicit empty list (missing, `null`) is refused too.
   */
  readonly denied?: unknown
  readonly isConfidential?: unknown
  readonly is_confidential?: unknown
  /** Core sends the confidential algorithm as a string (`io.kodera.mls.v1`). */
  readonly confidential?: unknown
  readonly isDirect?: unknown
}

const OPEN_VISIBILITIES: ReadonlySet<unknown> = new Set([
  'organisation',
  'public',
  'everyone',
  'all',
])
const isExplicitlyUnencrypted = (value: unknown): boolean =>
  value === undefined || value === null || value === false || value === ''

/**
 * True only on affirmative proof that a channel is open to every member: `audience: 'all'`
 * with an explicit empty `denied: []`, or the host's `publicUnrestricted: true` attestation
 * (with no audience, or `all`), no member `denied`, a visibility
 * that is absent or open, no confidentiality flag and not a direct message. Missing or unknown
 * access data is `false`.
 */
export function channelAccessIsAffirmativelyPublic(
  channel: IpfsChannelAccessFacts | null | undefined
): boolean {
  if (channel === null || channel === undefined || typeof channel !== 'object') return false
  if (channel.isDirect !== undefined && channel.isDirect !== false) return false
  if (
    !isExplicitlyUnencrypted(channel.isConfidential) ||
    !isExplicitlyUnencrypted(channel.is_confidential) ||
    !isExplicitlyUnencrypted(channel.confidential)
  )
    return false
  if (channel.visibility !== undefined && !OPEN_VISIBILITIES.has(channel.visibility)) return false
  if (
    channel.denied !== undefined &&
    !(Array.isArray(channel.denied) && channel.denied.length === 0)
  )
    return false
  if (channel.publicUnrestricted !== undefined && channel.publicUnrestricted !== true) return false
  if (channel.audience !== undefined && channel.audience !== 'all') return false
  // Any `audience: 'all'` policy must explicitly carry an empty `denied` list; missing or `null`
  // `denied` is incomplete even alongside `publicUnrestricted: true`.
  if (
    channel.audience === 'all' &&
    !(Array.isArray(channel.denied) && channel.denied.length === 0)
  ) {
    return false
  }
  return channel.publicUnrestricted === true || channel.audience === 'all'
}

/** The facts one document's own source room must prove for that document to get a CID. */
export interface IpfsDocumentSource {
  /** The source channel's access facts; `undefined` (a workspace page, an unknown room) is refused. */
  readonly access: IpfsChannelAccessFacts | undefined
  /** The source room's boundary; `undefined` (not resolved, not known) is refused. */
  readonly boundary: RoomBoundary | undefined
  /** A direct message room. */
  readonly isDirect: boolean
}

/**
 * Per-document eligibility, from that document's own source room and never from the room
 * that happens to be active: a direct, confidential, restricted or unknown source is `false`.
 */
export function documentSourceIsIpfsEligible({
  access,
  boundary,
  isDirect,
}: IpfsDocumentSource): boolean {
  return (
    isDirect === false &&
    boundary !== undefined &&
    permitsPlaintext(boundary) &&
    channelAccessIsAffirmativelyPublic(access)
  )
}
