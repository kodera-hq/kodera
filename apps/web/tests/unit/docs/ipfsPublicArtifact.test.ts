import { createHash } from 'node:crypto'
import { describe, expect, it } from 'vitest'
import type { RoomBoundary } from '@/features/confidential/room-boundary'
import {
  CIDV1_SHA2_256_LENGTH,
  InvalidCidError,
  canUseExperimentalPublicIpfs,
  channelAccessIsAffirmativelyPublic,
  documentSourceIsIpfsEligible,
  type IpfsChannelAccessFacts,
  computeRawSha256CidV1,
  encodeBase32Lower,
  ipfsUriFor,
  parseAndValidateCidV1,
  verifyBytesMatchCidV1,
  type InvalidCidReason,
} from '@/features/docs/ipfsPublicArtifact'

// Known-answer vectors: the raw-block CIDv1 (sha2-256) of three inputs, as published for IPFS
// and reproduced independently with Python's hashlib + base64.b32encode.
const VECTORS: readonly (readonly [string, string])[] = [
  ['', 'bafkreihdwdcefgh4dqkjv67uzcmw7ojee6xedzdetojuzjevtenxquvyku'],
  ['hello world', 'bafkreifzjut3te2nhyekklss27nh3k72ysco7y32koao5eei66wof36n5e'],
  ['abc', 'bafkreif2pall7dybz7vecqka3zo24irdwabwdi4wc55jznaq75q7eaavvu'],
]
const EMPTY_CID = VECTORS[0]![1]
const HELLO_CID = VECTORS[1]![1]
const EMPTY_DAG_PB_CID = 'bafybeihdwdcefgh4dqkjv67uzcmw7ojee6xedzdetojuzjevtenxquvyku'
const utf8 = (text: string) => new TextEncoder().encode(text)
const sha256 = (text: string) => [...createHash('sha256').update(text).digest()]
const cidFromBytes = (bytes: readonly number[]) => `b${encodeBase32Lower(Uint8Array.from(bytes))}`

const BOUNDARIES: readonly (RoomBoundary | undefined)[] = [
  'ordinary',
  'community',
  'unknown',
  'confidential-unavailable',
  'invalid',
  undefined,
]

describe('experimental public IPFS identifiers (issue #228)', () => {
  it.each(VECTORS)('computes the raw sha2-256 CIDv1 of %j exactly', async (input, cid) => {
    const computed = await computeRawSha256CidV1(utf8(input))
    expect(computed).toBe(cid)
    expect(computed).toHaveLength(CIDV1_SHA2_256_LENGTH)
    expect(computed.startsWith('bafkrei')).toBe(true)
    expect(parseAndValidateCidV1(computed).digestHex).toBe(
      createHash('sha256').update(input).digest('hex')
    )
  })

  it('verifies the exact bytes and rejects a single tampered byte, a dag-pb CID and malformed CIDs', async () => {
    const bytes = utf8('hello world')
    expect(await verifyBytesMatchCidV1(bytes, HELLO_CID)).toBe(true)
    const tampered = Uint8Array.from(bytes)
    tampered[0] = tampered[0]! ^ 0x01
    expect(await verifyBytesMatchCidV1(tampered, HELLO_CID)).toBe(false)
    expect(await verifyBytesMatchCidV1(utf8('hello world '), HELLO_CID)).toBe(false)
    expect(await verifyBytesMatchCidV1(new Uint8Array(), EMPTY_DAG_PB_CID)).toBe(false)
    expect(
      await verifyBytesMatchCidV1(bytes, 'QmbWqxBEKC3P8tqsKc98xmWNzrzDtRLMiMPL8wBuTGsMnR')
    ).toBe(false)
    expect(await verifyBytesMatchCidV1(bytes, HELLO_CID.toUpperCase())).toBe(false)
    expect(await verifyBytesMatchCidV1(bytes, `${HELLO_CID}/index.html`)).toBe(false)
  })

  it('accepts raw and dag-pb sha2-256 CIDv1 and builds the ipfs:// URI', () => {
    expect(parseAndValidateCidV1(EMPTY_CID)).toEqual({
      cid: EMPTY_CID,
      version: 1,
      codec: 'raw',
      multihash: 'sha2-256',
      digestHex: 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855',
    })
    expect(parseAndValidateCidV1(EMPTY_DAG_PB_CID).codec).toBe('dag-pb')
    expect(ipfsUriFor(HELLO_CID)).toBe(`ipfs://${HELLO_CID}`)
    expect(() => ipfsUriFor('QmbWqxBEKC3P8tqsKc98xmWNzrzDtRLMiMPL8wBuTGsMnR')).toThrow(
      InvalidCidError
    )
  })

  const refusals: readonly (readonly [string, InvalidCidReason])[] = [
    ['QmbWqxBEKC3P8tqsKc98xmWNzrzDtRLMiMPL8wBuTGsMnR', 'cid-v0'],
    [EMPTY_CID.toUpperCase(), 'uppercase'],
    [`z${EMPTY_CID.slice(1)}`, 'multibase'],
    [`${EMPTY_CID}/secret.md`, 'path'],
    [`../${EMPTY_CID}`, 'path'],
    [`${EMPTY_CID}..`, 'path'],
    [`${EMPTY_CID}?download=1`, 'path'],
    [`${EMPTY_CID}#x`, 'path'],
    [`${EMPTY_CID}%00`, 'path'],
    ['', 'empty-or-too-long'],
    [`b${'a'.repeat(200)}`, 'empty-or-too-long'],
    [`${EMPTY_CID.slice(0, -1)}0`, 'alphabet'],
    [`${EMPTY_CID.slice(0, -1)}v`, 'non-canonical'],
    [`${EMPTY_CID}a`, 'non-canonical'],
    [cidFromBytes([0x00, 0x55, 0x12, 0x20, ...sha256('')]), 'version'],
    [cidFromBytes([0x01, 0x71, 0x12, 0x20, ...sha256('')]), 'codec'],
    [cidFromBytes([0x01, 0x55, 0x13, 0x40, ...sha256(''), ...sha256('')]), 'multihash'],
    [cidFromBytes([0x01, 0x55, 0x12, 0x20, ...sha256('').slice(0, 31)]), 'truncated'],
    [cidFromBytes([0x01, 0x55, 0x12, 0x20, ...sha256(''), 0x00]), 'trailing-bytes'],
  ]
  it.each(refusals)('refuses %j as %s', (input, reason) => {
    expect(() => parseAndValidateCidV1(input)).toThrow(
      expect.objectContaining({ name: 'InvalidCidError', reason })
    )
  })

  it('allows experimental public IPFS only for ordinary or community rooms proven public', () => {
    for (const roomBoundary of BOUNDARIES) {
      for (const publicUnrestricted of [false, true]) {
        const expected =
          (roomBoundary === 'ordinary' || roomBoundary === 'community') && publicUnrestricted
        expect(canUseExperimentalPublicIpfs({ roomBoundary, publicUnrestricted })).toBe(expected)
      }
    }
  })

  it('needs affirmative proof that a channel is open to everyone: missing access data fails closed', () => {
    const accepted: readonly IpfsChannelAccessFacts[] = [
      { audience: 'all', denied: [] },
      { audience: 'all', denied: [], visibility: 'organisation', confidential: null },
      {
        audience: 'all',
        denied: [],
        publicUnrestricted: true,
        is_confidential: false,
        isConfidential: '',
      },
      { publicUnrestricted: true },
    ]
    for (const facts of accepted) expect(channelAccessIsAffirmativelyPublic(facts)).toBe(true)
    const refused: readonly (IpfsChannelAccessFacts | null | undefined)[] = [
      undefined,
      null,
      // Core's member-facing channel: neither audience nor visibility.
      {},
      { visibility: 'organisation' },
      { denied: [] },
      { audience: 'listed' },
      { audience: 'everyone' },
      { audience: 'listed', publicUnrestricted: true },
      { audience: 'all', publicUnrestricted: true },
      { audience: 'all', denied: [], publicUnrestricted: false },
      { publicUnrestricted: 'true' },
      { audience: 'all', denied: [], visibility: 'restricted' },
      { audience: 'all', denied: [], visibility: 'private' },
      { audience: 'all', denied: [], visibility: 'unheard-of' },
      { audience: 'all', denied: ['user_1'] },
      { audience: 'all', denied: 'user_1' },
      { audience: 'all', denied: null },
      // A partial `audience: 'all'` object: no explicit empty `denied` proves nothing.
      { audience: 'all' },
      { audience: 'all', denied: undefined },
      { audience: 'all', visibility: 'organisation', confidential: null },
      { audience: 'all', denied: null, publicUnrestricted: true },
      { audience: 'all', denied: ['user_1'], publicUnrestricted: true },
      { audience: 'all', denied: [], confidential: 'io.kodera.mls.v1' },
      { audience: 'all', denied: [], confidential: true },
      { audience: 'all', denied: [], is_confidential: true },
      { audience: 'all', denied: [], isConfidential: 'io.kodera.mls.v1' },
      { audience: 'all', denied: [], isDirect: true },
      { audience: 'all', denied: [], isDirect: 'yes' },
    ]
    for (const facts of refused) expect(channelAccessIsAffirmativelyPublic(facts)).toBe(false)
  })

  it('judges a document by its own source room, never by the active one', () => {
    const open: IpfsChannelAccessFacts = { audience: 'all', denied: [] }
    expect(
      documentSourceIsIpfsEligible({ access: open, boundary: 'ordinary', isDirect: false })
    ).toBe(true)
    expect(
      documentSourceIsIpfsEligible({ access: open, boundary: 'community', isDirect: false })
    ).toBe(true)
    expect(
      documentSourceIsIpfsEligible({ access: open, boundary: 'ordinary', isDirect: true })
    ).toBe(false)
    expect(
      documentSourceIsIpfsEligible({ access: open, boundary: undefined, isDirect: false })
    ).toBe(false)
    for (const boundary of BOUNDARIES.filter((b) => b !== 'ordinary' && b !== 'community'))
      expect(documentSourceIsIpfsEligible({ access: open, boundary, isDirect: false })).toBe(false)
    expect(
      documentSourceIsIpfsEligible({ access: undefined, boundary: 'ordinary', isDirect: false })
    ).toBe(false)
    expect(
      documentSourceIsIpfsEligible({ access: {}, boundary: 'ordinary', isDirect: false })
    ).toBe(false)
  })
})
