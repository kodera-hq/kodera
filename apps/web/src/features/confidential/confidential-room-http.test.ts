import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  ConfidentialRelayResponseError,
  parseConfidentialEnvelopePage,
  parseConfidentialEpochCommitted,
  parseConfidentialOperationOutcome,
  workerEnvelope,
} from './confidential-room-http'

const ROOM = '00000000-0000-4000-8000-0000000000e1'
const A = '00000000-0000-4000-8000-00000000000a'
const B = '00000000-0000-4000-8000-00000000000b'
const KEY_A = btoa(String.fromCharCode(...new Uint8Array(32).fill(1)))
const KEY_B = btoa(String.fromCharCode(...new Uint8Array(32).fill(2)))
const CIPHERTEXT = btoa(String.fromCharCode(...new Uint8Array(32).fill(3)))

function envelope(sequence: number, kind: string, extra: object = {}) {
  return {
    id: `00000000-0000-4000-8000-${sequence.toString(16).padStart(12, '0')}`,
    kind,
    epoch: 1,
    sequence,
    senderDeviceId: A,
    ciphertext: CIPHERTEXT,
    ...extra,
  }
}
function page(envelopes: object[], nextAfter: number) {
  return {
    roomId: ROOM,
    algorithm: 'io.kodera.mls.v1',
    epoch: 1,
    rekeyRequired: false,
    hasMore: false,
    nextAfter,
    devices: [{ deviceId: A, signingKey: KEY_A }],
    envelopes,
  }
}
const roster = [
  { deviceId: A, signingKey: KEY_A },
  { deviceId: B, signingKey: KEY_B },
]

describe('the confidential relay feed parser', () => {
  it('carries the roster of a commit or Welcome epoch, and strips it for the worker', () => {
    const parsed = parseConfidentialEnvelopePage(
      page([envelope(3, 'commit', { roster }), envelope(4, 'welcome', { roster })], 4),
      ROOM,
      2
    )
    expect(parsed.envelopes[0]!.roster?.map((entry) => entry.deviceId)).toEqual([A, B])
    expect(parsed.envelopes[0]!.roster?.[1]!.publicKey).toEqual(new Uint8Array(32).fill(2))
    expect(Object.keys(workerEnvelope(parsed.envelopes[0]!)).sort()).toEqual([
      'ciphertext',
      'epoch',
      'id',
      'kind',
      'senderDeviceId',
      'sequence',
    ])
    // A roster on an application envelope, a duplicate or empty roster is refused.
    for (const bad of [
      envelope(3, 'application', { roster }),
      envelope(3, 'commit', { roster: [roster[0], roster[0]] }),
      envelope(3, 'commit', { roster: [] }),
    ])
      expect(() => parseConfidentialEnvelopePage(page([bad], 3), ROOM, 2)).toThrow(
        ConfidentialRelayResponseError
      )
  })

  it('accepts only the cursor Core emits: the last envelope, or the request on an empty page', () => {
    expect(parseConfidentialEnvelopePage(page([], 9), ROOM, 9).nextAfter).toBe(9)
    expect(
      parseConfidentialEnvelopePage(page([envelope(10, 'application')], 10), ROOM, 9).nextAfter
    ).toBe(10)
    for (const [envelopes, nextAfter] of [
      [[], 12],
      [[envelope(10, 'application')], 11],
      [[envelope(10, 'application')], 9],
    ] as const)
      expect(() => parseConfidentialEnvelopePage(page([...envelopes], nextAfter), ROOM, 9)).toThrow(
        ConfidentialRelayResponseError
      )
  })
})

describe('Core answers to the relay commit', () => {
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_CORE_API_URL', 'https://core.example.test/api/v1')
  })
  afterEach(() => {
    vi.unstubAllEnvs()
    vi.unstubAllGlobals()
  })
  it('marks only a refusal Core replayed from its idempotency store', async () => {
    const answer = (replayed: boolean) =>
      new Response(
        JSON.stringify({
          type: 'https://kodera.io/problems/conflict',
          title: 'Conflict',
          status: 409,
        }),
        {
          status: 409,
          headers: {
            'Content-Type': 'application/problem+json',
            ...(replayed ? { 'Idempotency-Replayed': 'true' } : {}),
          },
        }
      )
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValueOnce(answer(false)).mockResolvedValueOnce(answer(true))
    )
    const { commitConfidentialRoomEpoch } = await import('./confidential-room-http')
    const body = new TextEncoder().encode('{"epoch":0}')
    const key = '00000000-0000-4000-8000-0000000000aa'
    const ORG = '00000000-0000-4000-8000-0000000000f0'
    const first = await commitConfidentialRoomEpoch(ORG, ROOM, body, key).catch((e: unknown) => e)
    expect(first).toMatchObject({ status: 409, replayed: false })
    const again = await commitConfidentialRoomEpoch(ORG, ROOM, body, key).catch((e: unknown) => e)
    expect(again).toMatchObject({ status: 409, replayed: true })
  })
})

describe('Core answers about a relay operation', () => {
  const KEY = '00000000-0000-4000-8000-0000000000aa'
  const base = { idempotencyKey: KEY, roomEpoch: 4, requestEpoch: 3 }
  const SHA = 'a'.repeat(64)
  it('parses accepted and refused, bound to the operation and request epoch, with the room epoch', () => {
    expect(
      parseConfidentialOperationOutcome(
        {
          ...base,
          outcome: 'accepted',
          operation: 'commit',
          epoch: 4,
          commitSequence: 9,
          commitSha256: SHA,
        },
        KEY
      )
    ).toEqual({
      outcome: 'accepted',
      operation: 'commit',
      requestEpoch: 3,
      roomEpoch: 4,
      epoch: 4,
      commitSequence: 9,
      commitSha256: SHA,
    })
    expect(
      parseConfidentialOperationOutcome(
        {
          ...base,
          outcome: 'accepted',
          operation: 'claim',
          epoch: 3,
          targetDeviceId: B,
          keyPackageId: A,
        },
        KEY
      )
    ).toEqual({
      outcome: 'accepted',
      operation: 'claim',
      requestEpoch: 3,
      roomEpoch: 4,
      epoch: 3,
      targetDeviceId: B,
    })
    expect(
      parseConfidentialOperationOutcome(
        { ...base, outcome: 'refused', operation: 'commit', reason: 'refused', status: 403 },
        KEY
      )
    ).toEqual({
      outcome: 'refused',
      operation: 'commit',
      requestEpoch: 3,
      roomEpoch: 4,
      reason: 'refused',
      status: 403,
    })
    expect(
      parseConfidentialOperationOutcome(
        { ...base, outcome: 'refused', operation: 'claim', reason: 'superseded' },
        KEY
      )
    ).toEqual({
      outcome: 'refused',
      operation: 'claim',
      requestEpoch: 3,
      roomEpoch: 4,
      reason: 'superseded',
      status: null,
    })
    // Another operation's answer, no operation, request or room epoch, a malformed digest, an
    // unknown reason, a refusal without its status, outside 4xx or a 429 (Core never records
    // one), a superseded answer whose room is not past the request's epoch, an extra field, or
    // a body saying `unknown` (Core says it knows nothing with a 404, never with a body).
    const superseded = { ...base, outcome: 'refused', operation: 'commit', reason: 'superseded' }
    const { requestEpoch: _epoch, ...noEpoch } = superseded
    const { roomEpoch: _room, ...noRoom } = superseded
    for (const [value, key] of [
      [superseded, '00000000-0000-4000-8000-0000000000ab'],
      [{ ...superseded, operation: null }, KEY],
      [{ ...superseded, operation: 'send' }, KEY],
      [noEpoch, KEY],
      [noRoom, KEY],
      [{ ...superseded, requestEpoch: -1 }, KEY],
      [{ ...superseded, roomEpoch: 3 }, KEY],
      [{ ...superseded, roomEpoch: 2 }, KEY],
      [
        {
          ...base,
          outcome: 'refused',
          operation: 'commit',
          reason: 'refused',
          status: 403,
          roomEpoch: '4',
        },
        KEY,
      ],
      [
        {
          ...base,
          outcome: 'refused',
          operation: 'commit',
          reason: 'refused',
          status: 403,
          roomEpoch: -1,
        },
        KEY,
      ],
      [{ ...base, outcome: 'refused', operation: 'commit', reason: 'refused', status: 429 }, KEY],
      [{ ...superseded, extra: 1 }, KEY],
      [{ ...base, outcome: 'unknown', operation: 'commit' }, KEY],
      [{ ...base, outcome: 'refused', operation: 'commit', reason: 'maybe' }, KEY],
      [{ ...base, outcome: 'refused', operation: 'commit', reason: 'refused' }, KEY],
      [{ ...base, outcome: 'refused', operation: 'commit', reason: 'refused', status: 503 }, KEY],
      [
        { ...base, outcome: 'refused', operation: 'commit', reason: 'superseded', status: 409 },
        KEY,
      ],
      [
        {
          ...base,
          outcome: 'accepted',
          operation: 'commit',
          epoch: 4,
          commitSequence: 9,
          commitSha256: 'A'.repeat(64),
        },
        KEY,
      ],
    ] as const)
      expect(() => parseConfidentialOperationOutcome(value, key)).toThrow(
        ConfidentialRelayResponseError
      )
  })

  it('requires the accepted commit digest on a commit answer', () => {
    const committed = {
      epoch: 4,
      commitEnvelopeId: A,
      commitSequence: 9,
      headSequence: 9,
      deviceIds: [A, B],
      commitSha256: SHA,
    }
    expect(parseConfidentialEpochCommitted(committed).commitSha256).toBe(SHA)
    // Without roster evidence Core names no roster: accepted, and none is made up.
    const { deviceIds: _roster, ...rosterless } = committed
    expect(parseConfidentialEpochCommitted(rosterless)).not.toHaveProperty('deviceIds')
    expect(() => parseConfidentialEpochCommitted({ ...committed, deviceIds: null })).toThrow(
      ConfidentialRelayResponseError
    )
    const { commitSha256: _sha, ...without } = committed
    for (const value of [without, { ...committed, commitSha256: 'A'.repeat(64) }])
      expect(() => parseConfidentialEpochCommitted(value)).toThrow(ConfidentialRelayResponseError)
  })

  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_CORE_API_URL', 'https://core.example.test/api/v1')
  })
  afterEach(() => {
    vi.unstubAllEnvs()
    vi.unstubAllGlobals()
  })
  it('presents the exact signed request, and nothing names a device or epoch apart from it', async () => {
    const problem = (status: number, type: string) =>
      new Response(
        JSON.stringify({ type: `https://kodera.io/problems/${type}`, title: 'x', status }),
        {
          status,
          headers: { 'Content-Type': 'application/problem+json' },
        }
      )
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(problem(404, 'not-found'))
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({ ...base, outcome: 'refused', operation: 'claim', reason: 'superseded' }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        )
      )
      .mockResolvedValueOnce(problem(403, 'forbidden'))
    vi.stubGlobal('fetch', fetch)
    const { readConfidentialOperation } = await import('./confidential-room-http')
    const ORG = '00000000-0000-4000-8000-0000000000f0'
    // Not the canonical form a parser would print again: the exact signed bytes are sent.
    const signed = `{"deviceId": "${A}", "epoch": 3, "note": "\\u00e9", "signature": "c2ln"}`
    expect(
      await readConfidentialOperation(
        ORG,
        ROOM,
        KEY,
        'commit-epoch',
        new TextEncoder().encode(signed)
      )
    ).toEqual({ outcome: 'unknown', operation: 'commit', requestEpoch: 3 })
    // Core's uniform 404 decides nothing: it reads `unknown`, about the request presented.
    const request = fetch.mock.calls[0]![0] as Request
    const url = new URL(request.url)
    expect(request.method).toBe('POST')
    expect(url.pathname).toBe(
      `/api/v1/organisations/${ORG}/confidential/rooms/${ROOM}/operations/${KEY}`
    )
    expect([...url.searchParams]).toEqual([])
    // The read only reads: it names its operation in the path and carries no Idempotency-Key.
    expect(request.headers.has('Idempotency-Key')).toBe(false)
    expect(await request.text()).toBe(`{"operation":"commit-epoch","request":${signed}}`)
    const claim = `{"deviceId":"${A}","epoch":3,"signature":"c2ln","targetDeviceId":"${B}"}`
    expect(
      await readConfidentialOperation(
        ORG,
        ROOM,
        KEY,
        'claim-key-package',
        new TextEncoder().encode(claim)
      )
    ).toEqual({
      outcome: 'refused',
      operation: 'claim',
      requestEpoch: 3,
      roomEpoch: 4,
      reason: 'superseded',
      status: null,
    })
    // Any other failure is not an answer.
    await expect(
      readConfidentialOperation(ORG, ROOM, KEY, 'commit-epoch', new TextEncoder().encode(signed))
    ).rejects.toMatchObject({ status: 403 })
  })
})
