# `ipfs-public-drive`

Status: Reference implementation (`Apache-2.0`) · **Experimental**

Experimental reference Kodera extension built on
[`@kodera/extension-sdk`](../../packages/extension-sdk) that computes and checks
content identifiers (CIDv1, `raw` / `sha2-256`) for **public, non-confidential** Drive
artifacts, posts a clearly badged `[IPFS · EXPÉRIMENTAL]` card, and answers the `/ipfs-cid`
slash command.

Exercised with synthetic fixtures against the SDK in-memory harness only. It computes and
checks identifiers; it never contacts an IPFS node or gateway, never pins and never uploads.
A gateway origin, when given, is validated and turned into a link, nothing more. Nothing in
this repository installs, hosts or connects this package.

## Why it is restricted to public rooms

Content published on IPFS is addressed by its hash and can be fetched by anyone who holds the
CID, from any node that keeps a copy; it cannot be recalled. Until end-to-end encrypted
private sharing exists, every entry point refuses, **before reading anything else**, a room
that is:

- a direct message (`isDirect`, `kind: "dm"`);
- confidential or encrypted: `io.kodera.room.confidential` in the creation content, any
  `confidential` / `isConfidential` / `is_confidential` / `encrypted` value other than
  `false`, `null` or `""` (Core sends the algorithm, such as `"io.kodera.mls.v1"`, as a
  string), an `encryption` state, or a room boundary other than `ordinary` / `community`;
- restricted or private: `audience: "listed"`, `private`, `restricted`, `public` other than
  `true`, a `visibility` other than `public` / `everyone` / `all` (Core's `restricted`
  included), any member excluded through `denied`, or a `members` list.

A room is accepted only on affirmative proof, never by default (`IPFS_ROOM_REFUSED`, HTTP
403):

- it names its channel (`channelId` or `id`, non-empty and consistent);
- it proves a plaintext boundary (`roomBoundary` / `boundary` of `ordinary` or `community`,
  or `public: true` with no conflicting flag);
- it says `audience: "all"`, with an explicit empty `denied: []` (a missing or `null`
  `denied` proves nothing and is refused).

## Content identifiers

- `computeRawCidV1(bytes)`: `b` + RFC 4648 lowercase base32 (no padding) of
  `0x01 0x55 0x12 0x20 ‖ sha256(bytes)`, with Node's `node:crypto`. The empty input gives
  `bafkreihdwdcefgh4dqkjv67uzcmw7ojee6xedzdetojuzjevtenxquvyku`.
- `parseCidV1(cid)` accepts one shape only: multibase `b`, version `0x01`, codec `raw`
  (`0x55`) or `dag-pb` (`0x70`), multihash `sha2-256` (`0x12`) with a 32-byte digest, and no
  byte after it. CIDv0 (`Qm…`), uppercase, other multibases, non-canonical trailing bits,
  truncated or trailing bytes, other codecs and other hashes are refused by name, and so is
  any path, query, fragment, `..`, `%` or whitespace.
- `verifyBytesMatchCidV1(bytes, cid)` and `cidMatchesSha256Hex(cid, hex)` check a raw CID
  against an artifact's bytes or its SHA-256. A `dag-pb` CID addresses a UnixFS node, not the
  bytes, and never verifies here.

## Gateway origins

`validateIpfsGatewayOrigin(origin)` accepts `https://<domain>` only: no IP literal of any
kind (loopback, RFC 1918, link-local `169.254.0.0/16`, CGNAT and public alike), no
`localhost`, `.local`, `.internal` or other internal suffix, no single-label host, no empty
DNS label (`localhost..`, `a..b.example`), no credentials, no port other than 443, no path,
no query and no fragment. The raw text is checked before URL parsing, so a path that would
normalize away (`https://ipfs.example/a/..`) is still refused.

> **Link origins only.** `validateIpfsGatewayOrigin` validates the origin of a link shown to a
> member. It resolves no DNS name, so a public-looking domain can still point at a private
> address. Never use it as a server-side `fetch` SSRF guard unless the resolved addresses are
> checked and pinned for the connection.

## Slash command (`/ipfs-cid`)

- `/ipfs-cid inspect <cid> [--gateway=https://…]` — codec, digest, `ipfs://` URI and,
  optionally, a path-style gateway link.
- `/ipfs-cid verify <cid> --sha256=<64 hex>` — whether the CID's digest is that SHA-256.

## Webhook (`artifact.published`)

`{ room, artifact: { name, cid, contentBase64 | sha256 }, gateway?, channelId? }`: the room is
checked first, then the channel, then the raw CID against the artifact's content (canonical
base64, at most 512 KiB) or its SHA-256. A CID that matches neither is refused
(`IPFS_CID_MISMATCH`, `IPFS_ARTIFACT_UNVERIFIED`).

The card goes to the verified room's own channel (`room.channelId`) and nowhere else. A
`channelId` in the event, or the `channelId` an installation is configured with, that names
another channel is refused (`channel-mismatch`) and nothing is posted; there is no fallback
channel. `/ipfs-cid` answers under the same rule.

## Verification

```bash
node --test extensions/ipfs-public-drive/test/index.test.mjs
```
