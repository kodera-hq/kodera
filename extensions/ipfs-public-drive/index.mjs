// Experimental reference implementation: CIDv1 (raw / sha2-256) identifiers for public Drive
// artifacts. It computes and checks content identifiers only. It never fetches from, pins to or
// uploads to an IPFS node or gateway: a gateway origin is validated and turned into a link, and
// nothing else. Every entry point refuses a confidential, restricted or direct-message room
// before it reads anything else, until end-to-end encrypted private sharing exists.
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { isIP } from 'node:net';
import {
  ExtensionSdkError,
  MANIFEST_SCHEMA_VERSION,
  createExtensionClient,
  createWebhookHandler,
  defineSlashCommand,
  parseCommandInvocation,
  validateEndpointUrl,
  validateManifest,
} from '@kodera/extension-sdk';

const rawManifest = JSON.parse(
  readFileSync(new URL('./manifest.json', import.meta.url), 'utf8')
);

const REVERSE_DNS_ID_PREFIX = 'io.kodera.ext.';
const REVERSE_DNS_ID_PATTERN = /^io\.kodera\.ext\.([a-z0-9][a-z0-9-]{1,62})$/;
const SLUG_ID_PATTERN = /^[a-z0-9][a-z0-9-]{1,62}$/;

export const EXPERIMENTAL_BADGE = '[IPFS · EXPÉRIMENTAL]';
export const CONFIDENTIAL_ROOM_MARKER = 'io.kodera.room.confidential';

export const CIDV1_VERSION = 0x01;
export const CODEC_RAW = 0x55;
export const CODEC_DAG_PB = 0x70;
export const MULTIHASH_SHA2_256 = 0x12;
export const SHA2_256_DIGEST_BYTES = 0x20;
/** version + codec + multihash code + digest length + 32-byte digest. */
export const CIDV1_SHA2_256_BYTES = 36;
/** `b` multibase prefix + ceil(36 * 8 / 5) base32 characters. */
export const CIDV1_SHA2_256_LENGTH = 59;
/** Longer inputs are refused before decoding, whatever they hold. */
const MAX_CID_INPUT_LENGTH = 128;
const CODEC_NAMES = Object.freeze({ [CODEC_RAW]: 'raw', [CODEC_DAG_PB]: 'dag-pb' });

const BASE32_ALPHABET = 'abcdefghijklmnopqrstuvwxyz234567';
const BASE32_INDEX = new Map([...BASE32_ALPHABET].map((char, index) => [char, index]));

const ROOM_REFUSAL_MESSAGE =
  "IPFS expérimental refusé : réservé aux salons publics non confidentiels tant que le partage privé chiffré de bout en bout n'est pas disponible.";

/**
 * Validates and normalizes the manifest against `@kodera/extension-sdk`.
 *
 * @param {Record<string, unknown>} [input]
 * @param {{ allowLocalhostHttp?: boolean }} [options]
 */
export function validateIpfsPublicDriveManifest(input = rawManifest, options = {}) {
  if (!input || typeof input !== 'object' || Array.isArray(input)) {
    throw new ExtensionSdkError('INVALID_MANIFEST', 'Extension manifest must be a non-null JSON object.');
  }
  const schemaVersion = String(input.schemaVersion ?? input.schema ?? MANIFEST_SCHEMA_VERSION);
  const rawId = typeof input.id === 'string' ? input.id.trim() : '';
  const reverseMatch = REVERSE_DNS_ID_PATTERN.exec(rawId);
  let slug;
  if (reverseMatch) slug = reverseMatch[1];
  else if (SLUG_ID_PATTERN.test(rawId)) slug = rawId;
  else {
    throw new ExtensionSdkError(
      'INVALID_MANIFEST_ID',
      `Manifest "id" must be a reverse-DNS identifier ("io.kodera.ext.<slug>") or lowercase slug (received "${rawId}").`
    );
  }
  const rawScopes = Array.isArray(input.scopes)
    ? input.scopes
    : Array.isArray(input.permissions)
      ? input.permissions
      : [];
  const commands = (Array.isArray(input.commands) ? input.commands : []).map((entry) => ({
    name: String(entry?.name ?? entry?.command ?? ''),
    description: String(entry?.description ?? ''),
  }));
  const validated = validateManifest(
    { ...input, schemaVersion, id: slug, scopes: rawScopes, commands },
    options
  );
  return Object.freeze({
    ...validated,
    schema: schemaVersion,
    canonicalId: `${REVERSE_DNS_ID_PREFIX}${slug}`,
    slug,
    permissions: validated.scopes,
    commands: Object.freeze(
      validated.commands.map((cmd) =>
        Object.freeze({ name: cmd.name, command: `/${cmd.name}`, description: cmd.description })
      )
    ),
  });
}

export const extensionManifest = validateIpfsPublicDriveManifest(rawManifest);
export const manifest = extensionManifest;

// ---------------------------------------------------------------------------------------------
// RFC 4648 base32, lowercase, no padding: the `b` multibase.
// ---------------------------------------------------------------------------------------------

/**
 * @param {Uint8Array} bytes
 * @returns {string}
 */
export function encodeBase32Lower(bytes) {
  let out = '';
  let buffer = 0;
  let bits = 0;
  for (const byte of bytes) {
    buffer = ((buffer << 8) | byte) & 0xffff;
    bits += 8;
    while (bits >= 5) {
      out += BASE32_ALPHABET[(buffer >>> (bits - 5)) & 31];
      bits -= 5;
    }
  }
  if (bits > 0) out += BASE32_ALPHABET[(buffer << (5 - bits)) & 31];
  return out;
}

/**
 * Strict decoder: lowercase alphabet only, no padding, and the bits left over after the last
 * whole byte must be fewer than five and all zero, so that one byte string has one spelling.
 *
 * @param {string} text
 * @returns {Uint8Array}
 */
export function decodeBase32Lower(text) {
  const out = [];
  let buffer = 0;
  let bits = 0;
  for (const char of text) {
    const value = BASE32_INDEX.get(char);
    if (value === undefined) {
      throw new ExtensionSdkError('IPFS_CID_ALPHABET', 'CID contains a character outside the lowercase RFC 4648 base32 alphabet.');
    }
    buffer = ((buffer << 5) | value) & 0xffff;
    bits += 5;
    if (bits >= 8) {
      out.push((buffer >>> (bits - 8)) & 0xff);
      bits -= 8;
    }
  }
  if (bits >= 5 || (buffer & ((1 << bits) - 1)) !== 0) {
    throw new ExtensionSdkError('IPFS_CID_NON_CANONICAL', 'CID base32 encoding is not canonical (stray trailing bits).');
  }
  return Uint8Array.from(out);
}

// ---------------------------------------------------------------------------------------------
// CIDv1 (raw | dag-pb, sha2-256)
// ---------------------------------------------------------------------------------------------

/**
 * @param {Uint8Array} digest
 * @param {number} codec
 */
function encodeCidV1(digest, codec) {
  const bytes = new Uint8Array(CIDV1_SHA2_256_BYTES);
  bytes.set([CIDV1_VERSION, codec, MULTIHASH_SHA2_256, SHA2_256_DIGEST_BYTES], 0);
  bytes.set(digest, 4);
  return `b${encodeBase32Lower(bytes)}`;
}

/** @param {Uint8Array} bytes */
const toHex = (bytes) => Buffer.from(bytes).toString('hex');

/**
 * Parses a CIDv1 and accepts exactly one shape: multibase `b` (lowercase base32), version 1,
 * codec `raw` (0x55) or `dag-pb` (0x70), multihash `sha2-256` (0x12) with a 32-byte digest, and
 * nothing after the digest. Everything else is refused with a named code.
 *
 * @param {unknown} raw
 * @returns {Readonly<{ cid: string, version: 1, codec: 'raw' | 'dag-pb', codecCode: number, multihash: 'sha2-256', digestHex: string }>}
 */
export function parseCidV1(raw) {
  if (typeof raw !== 'string' || raw.length === 0 || raw.length > MAX_CID_INPUT_LENGTH) {
    throw new ExtensionSdkError('IPFS_CID_INVALID', 'CID must be a non-empty string of at most 128 characters.');
  }
  if (/[/\\?#%\s]/u.test(raw) || raw.includes('..')) {
    throw new ExtensionSdkError('IPFS_CID_PATH_REFUSED', 'CID must be a bare identifier: no path, query, fragment, escape or whitespace.');
  }
  if (raw.startsWith('Qm')) {
    throw new ExtensionSdkError('IPFS_CID_V0_REFUSED', 'CIDv0 (base58 "Qm…") is refused; use a lowercase base32 CIDv1.');
  }
  if (raw !== raw.toLowerCase()) {
    throw new ExtensionSdkError('IPFS_CID_UPPERCASE_REFUSED', 'CID must use the lowercase base32 multibase ("b…").');
  }
  if (!raw.startsWith('b')) {
    throw new ExtensionSdkError('IPFS_CID_MULTIBASE_REFUSED', 'CID must use the lowercase base32 multibase prefix "b".');
  }
  const bytes = decodeBase32Lower(raw.slice(1));
  if (bytes.length < 4) {
    throw new ExtensionSdkError('IPFS_CID_TRUNCATED', 'CID is too short to hold a version, codec and multihash.');
  }
  if (bytes[0] !== CIDV1_VERSION) {
    throw new ExtensionSdkError('IPFS_CID_VERSION', 'Only CID version 1 is accepted.');
  }
  if (bytes[1] !== CODEC_RAW && bytes[1] !== CODEC_DAG_PB) {
    throw new ExtensionSdkError('IPFS_CID_CODEC', 'Only the raw (0x55) and dag-pb (0x70) codecs are accepted.');
  }
  if (bytes[2] !== MULTIHASH_SHA2_256 || bytes[3] !== SHA2_256_DIGEST_BYTES) {
    throw new ExtensionSdkError('IPFS_CID_MULTIHASH', 'Only a sha2-256 multihash with a 32-byte digest is accepted.');
  }
  if (bytes.length < CIDV1_SHA2_256_BYTES) {
    throw new ExtensionSdkError('IPFS_CID_TRUNCATED', 'CID digest is shorter than 32 bytes.');
  }
  if (bytes.length > CIDV1_SHA2_256_BYTES) {
    throw new ExtensionSdkError('IPFS_CID_TRAILING_BYTES', 'CID carries bytes after its 32-byte digest.');
  }
  // One identifier, one spelling: the strict decoder already refused stray trailing bits, so
  // exactly 36 decoded bytes can only come from the 59-character canonical form.
  const digest = bytes.subarray(4);
  return Object.freeze({
    cid: raw,
    version: 1,
    codec: CODEC_NAMES[bytes[1]],
    codecCode: bytes[1],
    multihash: 'sha2-256',
    digestHex: toHex(digest),
  });
}

/**
 * The CIDv1 of `bytes` as a single raw block: `b` + base32(0x01 0x55 0x12 0x20 sha256(bytes)).
 *
 * @param {Uint8Array} bytes
 * @returns {string}
 */
export function computeRawCidV1(bytes) {
  if (!(bytes instanceof Uint8Array)) {
    throw new ExtensionSdkError('IPFS_BYTES_INVALID', 'computeRawCidV1 expects a Uint8Array.');
  }
  const digest = createHash('sha256').update(bytes).digest();
  return encodeCidV1(digest, CODEC_RAW);
}

/**
 * True only when `cid` is a raw sha2-256 CIDv1 whose digest is the SHA-256 of `bytes`. A dag-pb
 * CID addresses a UnixFS node, not the bytes themselves, so it never verifies here.
 *
 * @param {Uint8Array} bytes
 * @param {string} cid
 */
export function verifyBytesMatchCidV1(bytes, cid) {
  // A raw CID string never equals a dag-pb one, so a dag-pb CID cannot match here.
  return computeRawCidV1(bytes) === parseCidV1(cid).cid;
}

/**
 * True only when `cid` is a raw sha2-256 CIDv1 whose digest equals `sha256Hex`.
 *
 * @param {string} cid
 * @param {unknown} sha256Hex
 */
export function cidMatchesSha256Hex(cid, sha256Hex) {
  if (typeof sha256Hex !== 'string' || !/^[0-9a-f]{64}$/u.test(sha256Hex)) {
    throw new ExtensionSdkError('IPFS_SHA256_INVALID', 'SHA-256 must be 64 lowercase hexadecimal characters.');
  }
  const parsed = parseCidV1(cid);
  return parsed.codec === 'raw' && parsed.digestHex === sha256Hex;
}

/** @param {string} cid */
export function ipfsUri(cid) {
  return `ipfs://${parseCidV1(cid).cid}`;
}

// ---------------------------------------------------------------------------------------------
// Gateway origin
// ---------------------------------------------------------------------------------------------

const INTERNAL_SUFFIX = /(?:^|\.)(?:localhost|local|internal|lan|home|corp|intranet|arpa|test|invalid)$/u;
const DNS_LABEL = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/u;

/**
 * The parsed (already normalized) hostname must be a public DNS name: at most one trailing
 * root dot, then two or more non-empty LDH labels, and no internal suffix.
 *
 * @param {string} parsedHostname
 */
function assertCanonicalPublicHostname(parsedHostname) {
  const lower = parsedHostname.toLowerCase();
  if (lower.endsWith('..')) {
    throw new ExtensionSdkError('SSRF_FORBIDDEN_HOST', 'Gateway hostname has more than one trailing dot.');
  }
  const host = lower.endsWith('.') ? lower.slice(0, -1) : lower;
  const labels = host.split('.');
  if (!labels.every((label) => label.length > 0 && DNS_LABEL.test(label))) {
    throw new ExtensionSdkError('SSRF_FORBIDDEN_HOST', 'Gateway hostname has an empty or invalid DNS label.');
  }
  if (labels.length < 2 || INTERNAL_SUFFIX.test(host)) {
    throw new ExtensionSdkError('SSRF_FORBIDDEN_HOST', `Gateway hostname "${host}" is not a public domain name.`);
  }
}

/**
 * Accepts a public HTTPS gateway origin and nothing more: `https:` only, a registered domain
 * name of at least two labels (never an IP literal, `localhost`, `.local`, `.internal` or another
 * internal suffix), no credentials, no port other than 443, no path, no query and no fragment.
 *
 * The raw authority and path are checked before `new URL()` runs, because URL parsing would
 * otherwise normalize away what must be refused: `localhost..` keeps an empty label, and
 * `https://ipfs.example/a/..` collapses to the bare origin. A raw `@` is refused outright. The
 * parsed hostname is then re-checked too, because parsing also turns fullwidth dots (U+3002)
 * and percent-encoded dots into ASCII ones the raw check could not see.
 *
 * This validates the origin of a link shown to a member. It is not a server-side SSRF guard:
 * it resolves no DNS name, so it must never gate a `fetch` without DNS-resolution pinning.
 *
 * @param {unknown} rawOrigin
 * @returns {string} The origin, `https://<host>`
 */
export function validateIpfsGatewayOrigin(rawOrigin) {
  if (typeof rawOrigin !== 'string' || rawOrigin.trim() !== rawOrigin || rawOrigin.length === 0) {
    throw new ExtensionSdkError('IPFS_GATEWAY_INVALID', 'Gateway origin must be a non-empty string without surrounding whitespace.');
  }
  if (rawOrigin.includes('?') || rawOrigin.includes('#')) {
    throw new ExtensionSdkError('IPFS_GATEWAY_QUERY_REFUSED', 'Gateway origin must not carry a query or a fragment.');
  }
  if (rawOrigin.includes('\\')) {
    throw new ExtensionSdkError('IPFS_GATEWAY_PATH_REFUSED', 'Gateway origin must not carry a path or a backslash.');
  }
  // Raw shape, before any normalization: `scheme://authority` then nothing or a single `/`.
  const rawMatch = /^([A-Za-z][A-Za-z0-9+.-]*):\/\/([^/]*)([\s\S]*)$/u.exec(rawOrigin);
  if (!rawMatch) {
    throw new ExtensionSdkError('IPFS_GATEWAY_INVALID', 'Gateway origin must be written "https://<host>".');
  }
  const [, , rawAuthority, rawPath] = rawMatch;
  if (rawPath !== '' && rawPath !== '/') {
    throw new ExtensionSdkError('IPFS_GATEWAY_PATH_REFUSED', 'Gateway origin must not carry a path.');
  }
  // Any raw `@` is refused: `https://@host/` parses to an empty username and password, so the
  // parsed credentials alone cannot be trusted to have seen it.
  if (rawAuthority.includes('@')) {
    throw new ExtensionSdkError('SSRF_EMBEDDED_CREDENTIALS', 'Gateway origin must not embed credentials.');
  }
  if (!rawAuthority.startsWith('[')) {
    const rawHost = rawAuthority.replace(/:[0-9]*$/u, '');
    // One trailing dot (the DNS root) is tolerated; any other empty label is not.
    const labels = (rawHost.endsWith('.') ? rawHost.slice(0, -1) : rawHost).split('.');
    if (labels.some((label) => label.length === 0)) {
      throw new ExtensionSdkError('SSRF_FORBIDDEN_HOST', 'Gateway hostname has an empty DNS label.');
    }
  }
  let preParsed;
  try {
    preParsed = new URL(rawOrigin);
  } catch {
    throw new ExtensionSdkError('IPFS_GATEWAY_INVALID', 'Gateway origin is not a valid URL.');
  }
  // Checked here first, so this guard does not rest on the SDK's for credentials.
  if (preParsed.username || preParsed.password) {
    throw new ExtensionSdkError('SSRF_EMBEDDED_CREDENTIALS', 'Gateway origin must not embed credentials.');
  }
  // The SDK refuses plain http, internal names and every private or reserved address.
  const validated = validateEndpointUrl(rawOrigin);
  const parsed = new URL(validated);
  const host = parsed.hostname.toLowerCase().replace(/\.$/u, '');
  const unbracketed = host.startsWith('[') && host.endsWith(']') ? host.slice(1, -1) : host;
  if (isIP(unbracketed) !== 0 || host.startsWith('[')) {
    throw new ExtensionSdkError('IPFS_GATEWAY_IP_LITERAL', 'Gateway origin must be a domain name, never an IP literal.');
  }
  // URL parsing folds fullwidth dots (U+3002) and percent-encoding into ASCII, so the raw label
  // check above can miss what the parsed hostname now says: re-check the canonical host.
  assertCanonicalPublicHostname(parsed.hostname);
  if (parsed.port !== '') {
    throw new ExtensionSdkError('IPFS_GATEWAY_PORT_REFUSED', 'Gateway origin must use the default HTTPS port 443.');
  }
  if (parsed.pathname !== '/' && parsed.pathname !== '') {
    throw new ExtensionSdkError('IPFS_GATEWAY_PATH_REFUSED', 'Gateway origin must not carry a path.');
  }
  return `https://${host}`;
}

/**
 * A path-style gateway link (`https://<gateway>/ipfs/<cid>`), built from a validated origin and
 * a validated CID only. Nothing is fetched.
 *
 * @param {string} origin
 * @param {string} cid
 */
export function buildIpfsGatewayUrl(origin, cid) {
  return `${validateIpfsGatewayOrigin(origin)}/ipfs/${parseCidV1(cid).cid}`;
}

// ---------------------------------------------------------------------------------------------
// Room guard
// ---------------------------------------------------------------------------------------------

const isRecord = (value) => value !== null && typeof value === 'object' && !Array.isArray(value);
const PLAINTEXT_BOUNDARIES = Object.freeze(['ordinary', 'community']);
/** `visibility` values that say "every member"; anything else (`restricted`, `private`, …) refuses. */
const PUBLIC_VISIBILITIES = Object.freeze(['public', 'everyone', 'all']);
/** The only values a confidentiality flag may hold in a room that is explicitly unencrypted. */
const isExplicitlyUnencrypted = (value) =>
  value === undefined || value === null || value === false || value === '';
/** @param {unknown} value */
const nonEmptyId = (value) => (typeof value === 'string' && value.trim() !== '' ? value.trim() : null);

/**
 * @param {string} reason
 */
function refuseRoom(reason) {
  const error = new ExtensionSdkError('IPFS_ROOM_REFUSED', `${ROOM_REFUSAL_MESSAGE} (${reason})`, 403);
  error.reason = reason;
  return error;
}

/**
 * Fails closed, and asks for affirmative proof. A room is accepted only when its context:
 *
 * - names its channel (`channelId` or `id`, non-empty, and the same when both are given);
 * - proves a plaintext boundary: `roomBoundary` / `boundary` of `ordinary` or `community`, or
 *   `public: true` with no conflicting flag;
 * - says it is open to every member: `audience: 'all'` with an explicit empty `denied: []`
 *   (missing or `null` is refused), no `members` list,
 *   and a `visibility`, if any, of `public`, `everyone` or `all`.
 *
 * Anything that says direct message, confidential (any truthy or non-empty `confidential`,
 * such as the `"io.kodera.mls.v1"` algorithm Core sends for an MLS channel), encrypted,
 * private, restricted (`visibility: "restricted"`), or a boundary other than `ordinary` /
 * `community` is refused. Missing context is a refusal, not a default.
 *
 * @param {unknown} room
 * @returns {Readonly<{ roomId: string | null, channelId: string, audience: 'all', boundary: string | null }>}
 */
export function assertPublicIpfsRoom(room) {
  if (!isRecord(room)) throw refuseRoom('missing-room-context');
  const kind = typeof room.kind === 'string' ? room.kind.toLowerCase() : '';
  if (room.isDirect === true || room.direct === true || kind === 'dm' || kind === 'direct') {
    throw refuseRoom('direct-message');
  }
  const creation = room.creationContent;
  if (
    !isExplicitlyUnencrypted(room.confidential) ||
    !isExplicitlyUnencrypted(room.isConfidential) ||
    !isExplicitlyUnencrypted(room.is_confidential) ||
    !isExplicitlyUnencrypted(room.encrypted) ||
    room.encryption !== undefined ||
    (creation !== undefined && !isRecord(creation)) ||
    (isRecord(creation) && Object.hasOwn(creation, CONFIDENTIAL_ROOM_MARKER))
  ) {
    throw refuseRoom('confidential');
  }
  const boundaries = [room.roomBoundary, room.boundary].filter((value) => value !== undefined);
  if (boundaries.some((value) => !PLAINTEXT_BOUNDARIES.includes(value))) {
    throw refuseRoom('boundary-not-plaintext');
  }
  if (boundaries.length === 2 && boundaries[0] !== boundaries[1]) {
    throw refuseRoom('boundary-conflict');
  }
  if (
    room.audience === 'listed' ||
    room.private === true ||
    room.restricted === true ||
    (room.public !== undefined && room.public !== true) ||
    (room.visibility !== undefined && !PUBLIC_VISIBILITIES.includes(room.visibility))
  ) {
    throw refuseRoom('restricted');
  }
  if (boundaries.length === 0 && room.public !== true) throw refuseRoom('boundary-unknown');
  if (room.audience !== 'all') throw refuseRoom('audience-unknown');
  // Under `audience: 'all'` the Agent API names the members a room excludes in `denied`: any
  // exclusion means it is not open to every member. A partial object that does not say so
  // explicitly (`denied` missing or `null`) proves nothing. A `members` list contradicts `all`.
  if (room.denied === undefined || room.denied === null) throw refuseRoom('members-unknown');
  if (!Array.isArray(room.denied) || room.denied.length > 0) throw refuseRoom('members-denied');
  if (Array.isArray(room.members) ? room.members.length > 0 : room.members != null) {
    throw refuseRoom('audience-conflict');
  }
  const channelId = nonEmptyId(room.channelId);
  const id = nonEmptyId(room.id);
  if ((room.channelId !== undefined && channelId === null) || (room.id !== undefined && id === null)) {
    throw refuseRoom('channel-unknown');
  }
  if (channelId !== null && id !== null && channelId !== id) throw refuseRoom('channel-conflict');
  const verifiedChannelId = channelId ?? id;
  if (verifiedChannelId === null) throw refuseRoom('channel-unknown');
  return Object.freeze({
    roomId: typeof room.roomId === 'string' ? room.roomId : null,
    channelId: verifiedChannelId,
    audience: 'all',
    boundary: boundaries.length > 0 ? boundaries[0] : null,
  });
}

/**
 * The channel to speak in is the verified room's, and only that: any separately supplied
 * channel (an event's own `channelId`, or the one an installation is pinned to) that names
 * another channel is refused, so a public room cannot carry a post into an unchecked channel.
 *
 * @param {Readonly<{ channelId: string }>} verifiedRoom
 * @param {readonly unknown[]} claimedChannelIds
 */
function bindVerifiedChannel(verifiedRoom, claimedChannelIds) {
  for (const claimed of claimedChannelIds) {
    if (claimed === undefined || claimed === null) continue;
    if (nonEmptyId(claimed) !== verifiedRoom.channelId) throw refuseRoom('channel-mismatch');
  }
  return verifiedRoom.channelId;
}

// ---------------------------------------------------------------------------------------------
// Text
// ---------------------------------------------------------------------------------------------

/**
 * Untrusted artifact names become one line of plain text: no control characters, no markup,
 * no Markdown emphasis or link syntax.
 *
 * @param {unknown} value
 * @param {string} fallback
 * @param {number} [maxLength]
 */
export function sanitizeArtifactName(value, fallback, maxLength = 120) {
  if (typeof value !== 'string') return fallback;
  const cleaned = value
    .replace(/[\p{Cc}\p{Cf}]+/gu, ' ')
    .replace(/[<>[\]()*_`~|\\]/gu, '')
    .replace(/\s{2,}/gu, ' ')
    .trim();
  if (!cleaned) return fallback;
  return cleaned.length > maxLength ? `${cleaned.slice(0, maxLength)}…` : cleaned;
}

// ---------------------------------------------------------------------------------------------
// /ipfs-cid
// ---------------------------------------------------------------------------------------------

/**
 * `/ipfs-cid inspect <cid> [--gateway=https://…]` or
 * `/ipfs-cid verify <cid> --sha256=<64 hex> [--gateway=https://…]`.
 *
 * The answer names the verified room's channel only; an `input.channelId` or a
 * `pinnedChannelId` that names another channel is a refusal.
 *
 * @param {{ rawCommand?: string, args?: string, channelId?: unknown, pinnedChannelId?: string, actorId?: string, room?: unknown }} input
 */
export function handleIpfsCidCommand(input = {}) {
  // The room, and the channel it answers in, are checked before the command line is read.
  const room = assertPublicIpfsRoom(input.room);
  const channelId = bindVerifiedChannel(room, [input.channelId, input.pinnedChannelId]);
  const rawCommandLine =
    typeof input.rawCommand === 'string' && input.rawCommand.trim().startsWith('/')
      ? input.rawCommand.trim()
      : `/ipfs-cid ${String(input.args ?? '').trim()}`.trim();
  const parsed = parseCommandInvocation(rawCommandLine);
  const action = parsed.subcommand ?? 'inspect';
  if (action !== 'inspect' && action !== 'verify') {
    throw new ExtensionSdkError('IPFS_COMMAND_UNKNOWN', 'Usage: /ipfs-cid inspect <cid> | /ipfs-cid verify <cid> --sha256=<hex>.');
  }
  const cidInput = parsed.flags.cid ?? parsed.args[0];
  const cid = parseCidV1(typeof cidInput === 'string' ? cidInput : '');
  const gatewayUrl =
    typeof parsed.flags.gateway === 'string' ? buildIpfsGatewayUrl(parsed.flags.gateway, cid.cid) : null;

  let verified = null;
  if (action === 'verify') {
    verified = cidMatchesSha256Hex(cid.cid, parsed.flags.sha256);
  }
  const verdict =
    verified === null ? '' : verified ? ' — empreinte SHA-256 vérifiée' : ' — empreinte SHA-256 DIFFÉRENTE';
  const text = [
    `${EXPERIMENTAL_BADGE} CIDv1 (${cid.codec} / ${cid.multihash}) \`${cid.cid}\` dans <#${channelId}>${verdict}`,
    `URI : ipfs://${cid.cid}${gatewayUrl ? ` · Passerelle : ${gatewayUrl}` : ''}`,
  ].join('\n');
  return {
    text,
    ephemeral: true,
    experimental: true,
    action,
    cid: cid.cid,
    codec: cid.codec,
    digestHex: cid.digestHex,
    ipfsUri: `ipfs://${cid.cid}`,
    gatewayUrl,
    verified,
  };
}

/**
 * The member-facing answer to `/ipfs-cid`: a refused room gets an ephemeral explanation and
 * nothing else (no identifier is parsed, computed or posted); every other error is thrown.
 *
 * @param {Parameters<typeof handleIpfsCidCommand>[0]} input
 */
export function respondToIpfsCidCommand(input = {}) {
  try {
    return handleIpfsCidCommand(input);
  } catch (error) {
    if (!(error instanceof ExtensionSdkError) || error.code !== 'IPFS_ROOM_REFUSED') throw error;
    return {
      text: `${EXPERIMENTAL_BADGE} ${ROOM_REFUSAL_MESSAGE}`,
      ephemeral: true,
      experimental: true,
      refused: true,
      reason: /** @type {{ reason?: string }} */ (error).reason ?? 'refused',
    };
  }
}

export const ipfsCidCommand = defineSlashCommand({
  name: '/ipfs-cid',
  description:
    "Expérimental : inspecter ou vérifier un CIDv1 d'artefact public du Drive (salons publics non confidentiels uniquement)",
  scopes: ['messages:write', 'commands:register'],
  handler: (ctx) =>
    respondToIpfsCidCommand({
      args: ctx.args,
      channelId: ctx.channelId,
      actorId: ctx.actorId,
      room: /** @type {{ room?: unknown }} */ (ctx).room,
    }),
});
/** The SDK conformance suite's generic name for an extension's slash command. */
export const slashCommand = ipfsCidCommand;

// ---------------------------------------------------------------------------------------------
// Webhook: artifact.published
// ---------------------------------------------------------------------------------------------

const MAX_ARTIFACT_BYTES = 512 * 1024;

/**
 * @param {unknown} value
 * @returns {Uint8Array}
 */
function decodeArtifactBase64(value) {
  if (typeof value !== 'string' || !/^[A-Za-z0-9+/]*={0,2}$/u.test(value) || value.length % 4 !== 0) {
    throw new ExtensionSdkError('IPFS_ARTIFACT_ENCODING', 'Artifact content must be canonical padded base64.');
  }
  const bytes = Buffer.from(value, 'base64');
  if (bytes.toString('base64') !== value) {
    throw new ExtensionSdkError('IPFS_ARTIFACT_ENCODING', 'Artifact content must be canonical padded base64.');
  }
  if (bytes.length > MAX_ARTIFACT_BYTES) {
    throw new ExtensionSdkError('IPFS_ARTIFACT_TOO_LARGE', 'Artifact content exceeds 512 KiB; send its SHA-256 instead.');
  }
  return new Uint8Array(bytes);
}

/**
 * A publication card for a public Drive artifact whose CID has been checked against its bytes
 * (`contentBase64`) or its SHA-256 (`sha256`). A CID that checks against neither is refused.
 *
 * The card is addressed to the verified `payload.room` channel and to nothing else: a
 * `payload.channelId`, or a pinned `channelId` option, that names another channel is refused,
 * and there is no fallback channel.
 *
 * @param {Record<string, unknown>} payload
 * @param {{ channelId?: string, gatewayOrigin?: string }} [options]
 */
export function buildIpfsArtifactCard(payload, options = {}) {
  if (!isRecord(payload)) {
    throw new ExtensionSdkError('IPFS_PAYLOAD_INVALID', 'Webhook payload must be an object.');
  }
  // The room, and the channel the card goes to, are checked before the artifact is read.
  const room = assertPublicIpfsRoom(payload.room);
  const channelId = bindVerifiedChannel(room, [payload.channelId, options.channelId]);
  const artifact = isRecord(payload.artifact) ? payload.artifact : {};
  const parsed = parseCidV1(artifact.cid);
  if (parsed.codec !== 'raw') {
    throw new ExtensionSdkError('IPFS_CID_CODEC_UNVERIFIABLE', 'Only raw CIDs can be checked against an artifact’s own bytes.');
  }
  let verifiedBy;
  if (artifact.contentBase64 !== undefined) {
    if (!verifyBytesMatchCidV1(decodeArtifactBase64(artifact.contentBase64), parsed.cid)) {
      throw new ExtensionSdkError('IPFS_CID_MISMATCH', 'Artifact bytes do not match the announced CID.');
    }
    verifiedBy = 'content';
  } else if (artifact.sha256 !== undefined) {
    if (!cidMatchesSha256Hex(parsed.cid, artifact.sha256)) {
      throw new ExtensionSdkError('IPFS_CID_MISMATCH', 'Artifact SHA-256 does not match the announced CID.');
    }
    verifiedBy = 'sha256';
  } else {
    throw new ExtensionSdkError('IPFS_ARTIFACT_UNVERIFIED', 'An artifact needs its content or its SHA-256 for its CID to be checked.');
  }

  const name = sanitizeArtifactName(artifact.name, 'Artefact public du Drive');
  const gatewayOrigin = payload.gateway ?? options.gatewayOrigin;
  const gatewayUrl =
    gatewayOrigin === undefined ? null : buildIpfsGatewayUrl(String(gatewayOrigin), parsed.cid);
  const uri = `ipfs://${parsed.cid}`;
  const idempotencyKey = `ipfs:artifact.published:${channelId}:${parsed.cid}`;
  const text = [
    `${EXPERIMENTAL_BADGE} Artefact public **${name}** — CIDv1 (raw / sha2-256) \`${parsed.cid}\``,
    `URI : ${uri}${gatewayUrl ? ` · Passerelle : ${gatewayUrl}` : ''}`,
    'Expérimental : réservé aux contenus publics non confidentiels. Un contenu publié sur IPFS ne peut pas être retiré du réseau.',
  ].join('\n');
  const block = {
    type: 'ipfs_public_artifact_card',
    experimental: true,
    name,
    cid: parsed.cid,
    codec: parsed.codec,
    multihash: parsed.multihash,
    digestHex: parsed.digestHex,
    ipfsUri: uri,
    gatewayUrl,
    verifiedBy,
    audience: room.audience,
  };
  return {
    channelId,
    cid: parsed.cid,
    ipfsUri: uri,
    gatewayUrl,
    verifiedBy,
    idempotencyKey,
    text,
    blocks: [block],
  };
}

/**
 * A replay-protected webhook handler: `artifact.published` and `command.invoked`. Every
 * answer and post goes to the verified room's own channel. `channelId`, when configured, pins
 * the one channel this installation may speak in: another room's event is refused.
 *
 * @param {{ secret: string, channelId?: string, gatewayOrigin?: string, client?: ReturnType<typeof createExtensionClient> }} config
 */
export function createIpfsPublicDriveWebhookHandler(config) {
  const pinnedChannelId = config.channelId;
  if (pinnedChannelId !== undefined && nonEmptyId(pinnedChannelId) === null) {
    throw new ExtensionSdkError('IPFS_CONFIG_INVALID', 'A configured channelId must be a non-empty string.');
  }
  const gatewayOrigin =
    config.gatewayOrigin === undefined ? undefined : validateIpfsGatewayOrigin(config.gatewayOrigin);
  const configuredClient = config.client;
  return createWebhookHandler({
    secret: config.secret,
    client: configuredClient,
    handlers: {
      'artifact.published': async (payload, { client }) => {
        const card = buildIpfsArtifactCard(payload, {
          ...(pinnedChannelId === undefined ? {} : { channelId: pinnedChannelId }),
          gatewayOrigin,
        });
        const activeClient = client ?? configuredClient;
        if (!activeClient) {
          return { posted: false, cid: card.cid, idempotencyKey: card.idempotencyKey, text: card.text, blocks: card.blocks };
        }
        const delivery = await activeClient.postChannelMessage({
          channelId: card.channelId,
          text: card.text,
          blocks: card.blocks,
          idempotencyKey: card.idempotencyKey,
        });
        return { posted: true, cid: card.cid, idempotencyKey: card.idempotencyKey, delivery };
      },
      'command.invoked': async (payload) =>
        respondToIpfsCidCommand({
          args: String(payload.args ?? ''),
          channelId: payload.channelId,
          ...(pinnedChannelId === undefined ? {} : { pinnedChannelId }),
          actorId: String(payload.actorId ?? 'usr_membre'),
          room: payload.room,
        }),
    },
  });
}

/** The SDK conformance suite's generic name for an extension's webhook handler factory. */
export const createExtensionWebhookHandler = createIpfsPublicDriveWebhookHandler;

export default {
  manifest,
  extensionManifest,
  EXPERIMENTAL_BADGE,
  ipfsCidCommand,
  handleIpfsCidCommand,
  respondToIpfsCidCommand,
  parseCidV1,
  computeRawCidV1,
  verifyBytesMatchCidV1,
  cidMatchesSha256Hex,
  ipfsUri,
  validateIpfsGatewayOrigin,
  buildIpfsGatewayUrl,
  assertPublicIpfsRoom,
  buildIpfsArtifactCard,
  createIpfsPublicDriveWebhookHandler,
};
