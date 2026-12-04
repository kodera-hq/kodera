import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  ConfidentialRelayResponseError,
  parseConfidentialEnvelopePage,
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
