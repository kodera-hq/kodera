import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiProblem, NetworkError } from '../../../api/client'
import {
  blockMember,
  filterBlockedTimelineEvents,
  InvalidBlocksAnswer,
  listBlockedMembers,
  resolveSenderMemberships,
  unblockMember,
} from './userBlocksApi'

const CORE = 'https://core.example.test/api/v1'
const ORG = '11111111-1111-4111-8111-111111111111'
const CHANNEL = 'a1111111-1111-4111-8111-000000000001'
const MEMBER = '22222222-2222-4222-8222-222222222222'
const OTHER = '33333333-3333-4333-8333-333333333333'
const KEY = '44444444-4444-4444-8444-444444444444'
const ALICE = '@alice:acme.kodera.test'
const BOB = '@bob:acme.kodera.test'

const record = (membershipId = MEMBER, matrixUserId: string | null = ALICE) => ({
  id: '55555555-5555-4555-8555-555555555555',
  membershipId,
  matrixUserId,
  createdAt: '2026-12-01T08:00:00Z',
})

const NIL = '00000000-0000-0000-0000-000000000000'
/** Each is a valid record but for one thing; a list and a receipt must both refuse it. */
const malformedRecords: [string, Record<string, unknown>][] = [
  ['an extra field', { ...record(), reason: 'spam' }],
  ['an extra null field', { ...record(), displayName: null }],
  ['another field in place of the Matrix account', { ...record(), matrixUserId: undefined, a: 1 }],
  ['a nil id', { ...record(), id: NIL }],
  ['a nil membership', { ...record(), membershipId: NIL }],
  ['a date that is none', { ...record(), createdAt: 'yesterday' }],
  ['30 February', { ...record(), createdAt: '2026-02-30T00:00:00Z' }],
  ['29 February of a common year', { ...record(), createdAt: '2026-02-29T00:00:00Z' }],
  ['31 April in another time zone', { ...record(), createdAt: '2026-04-31T12:00:00+02:00' }],
]

const json = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

const network = vi.fn<(request: Request) => Promise<Response>>()
const lastRequest = () => network.mock.calls.at(-1)![0]

beforeEach(() => {
  network.mockReset()
  vi.stubEnv('VITE_CORE_API_URL', CORE)
  vi.stubGlobal('fetch', network)
})
afterEach(() => {
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})

describe('listing the blocked members', () => {
  it('reads a page and gives the cursor of the next one', async () => {
    network.mockResolvedValue(
      json(200, { data: [record(), record(OTHER, null)], has_more: true, next_cursor: 'c 2' })
    )
    await expect(listBlockedMembers(ORG)).resolves.toEqual({
      items: [record(), record(OTHER, null)],
      hasMore: true,
      nextCursor: 'c 2',
    })
    expect(lastRequest().method).toBe('GET')
    expect(lastRequest().url).toBe(`${CORE}/organisations/${ORG}/workspace/blocks?limit=50`)

    network.mockResolvedValue(json(200, { data: [], has_more: false, next_cursor: null }))
    await listBlockedMembers(ORG, { cursor: 'c 2', limit: 200 })
    const query = new URL(lastRequest().url).searchParams
    expect([query.get('cursor'), query.get('limit')]).toEqual(['c 2', '200'])
  })

  it.each([
    ['no list', { has_more: false, next_cursor: null }],
    ['no has_more', { data: [], next_cursor: null }],
    ['more without a cursor', { data: [], has_more: true, next_cursor: null }],
    ['a cursor without more', { data: [], has_more: false, next_cursor: 'c' }],
    ['the same member twice', { data: [record(), record()], has_more: false, next_cursor: null }],
    [
      'a membership that is no UUID',
      { data: [record('member')], has_more: false, next_cursor: null },
    ],
    [
      'a Matrix account that is none',
      { data: [record(MEMBER, 'alice')], has_more: false, next_cursor: null },
    ],
    [
      'no Matrix account field',
      {
        data: [{ ...record(), matrixUserId: undefined }],
        has_more: false,
        next_cursor: null,
      },
    ],
    ['a cursor too long', { data: [], has_more: true, next_cursor: 'c'.repeat(513) }],
  ])('refuses an answer with %s', async (_case, body) => {
    network.mockResolvedValue(json(200, body))
    await expect(listBlockedMembers(ORG)).rejects.toBeInstanceOf(InvalidBlocksAnswer)
  })

  it.each(malformedRecords)('refuses a record with %s', async (_case, item) => {
    network.mockResolvedValue(json(200, { data: [item], has_more: false, next_cursor: null }))
    await expect(listBlockedMembers(ORG)).rejects.toBeInstanceOf(InvalidBlocksAnswer)
  })

  it.each(['2028-02-29T23:59:59Z', '2026-12-31T23:30:00.123456-05:00'])(
    'takes %s for a date',
    async (createdAt) => {
      const item = { ...record(), createdAt }
      network.mockResolvedValue(json(200, { data: [item], has_more: false, next_cursor: null }))
      await expect(listBlockedMembers(ORG)).resolves.toMatchObject({ items: [item] })
    }
  )

  it('follows a cursor of 512 characters', async () => {
    const cursor = 'c'.repeat(512)
    network.mockResolvedValue(json(200, { data: [], has_more: true, next_cursor: cursor }))
    await expect(listBlockedMembers(ORG, { cursor })).resolves.toMatchObject({ nextCursor: cursor })
  })

  it('refuses more members than it asked for', async () => {
    network.mockResolvedValue(
      json(200, { data: [record(), record(OTHER)], has_more: false, next_cursor: null })
    )
    await expect(listBlockedMembers(ORG, { limit: 1 })).rejects.toBeInstanceOf(InvalidBlocksAnswer)
  })

  it('passes a refusal and an unreachable Core through', async () => {
    network.mockResolvedValue(json(404, {}))
    await expect(listBlockedMembers(ORG)).rejects.toMatchObject({ name: 'ApiProblem', status: 404 })
    network.mockRejectedValue(new TypeError('offline'))
    await expect(listBlockedMembers(ORG)).rejects.toBeInstanceOf(NetworkError)
  })

  it('sends nothing for an impossible request', async () => {
    await expect(listBlockedMembers('acme')).rejects.toThrow(TypeError)
    await expect(listBlockedMembers(NIL)).rejects.toThrow(TypeError)
    await expect(listBlockedMembers(ORG, { cursor: '' })).rejects.toThrow(TypeError)
    await expect(listBlockedMembers(ORG, { cursor: 'c'.repeat(513) })).rejects.toThrow(TypeError)
    await expect(listBlockedMembers(ORG, { limit: 0 })).rejects.toThrow(RangeError)
    await expect(listBlockedMembers(ORG, { limit: 201 })).rejects.toThrow(RangeError)
    expect(network).not.toHaveBeenCalled()
  })
})

describe('blocking a member', () => {
  it.each([201, 200])('gives the block that stands on %i', async (status) => {
    network.mockResolvedValue(json(status, record()))
    await expect(blockMember(ORG, MEMBER, KEY)).resolves.toEqual(record())
    const request = lastRequest()
    expect(request.method).toBe('POST')
    expect(request.url).toBe(`${CORE}/organisations/${ORG}/workspace/blocks`)
    expect(request.headers.get('Idempotency-Key')).toBe(KEY)
    expect(request.headers.get('Content-Type')).toBe('application/json')
    await expect(request.json()).resolves.toEqual({ membershipId: MEMBER })
  })

  it('makes its own key when the caller gives none', async () => {
    network.mockResolvedValue(json(201, record()))
    await blockMember(ORG, MEMBER)
    expect(lastRequest().headers.get('Idempotency-Key')).toMatch(/^[0-9a-f-]{36}$/)
  })

  it('refuses a receipt for someone else', async () => {
    network.mockResolvedValue(json(201, record(OTHER)))
    await expect(blockMember(ORG, MEMBER, KEY)).rejects.toBeInstanceOf(InvalidBlocksAnswer)
  })

  it.each(malformedRecords)('refuses a receipt with %s', async (_case, receipt) => {
    network.mockResolvedValue(json(201, receipt))
    await expect(blockMember(ORG, MEMBER, KEY)).rejects.toBeInstanceOf(InvalidBlocksAnswer)
  })

  it.each([401, 403, 404, 422, 429, 503])('raises Core’s %i', async (status) => {
    network.mockResolvedValue(json(status, {}))
    const failure = await blockMember(ORG, MEMBER, KEY).catch((error: unknown) => error)
    expect(failure).toBeInstanceOf(ApiProblem)
    expect((failure as ApiProblem).status).toBe(status)
  })

  it('sends nothing for a membership or a key that is no UUID', async () => {
    await expect(blockMember(ORG, 'member', KEY)).rejects.toThrow(TypeError)
    await expect(blockMember(ORG, MEMBER, 'key')).rejects.toThrow(TypeError)
    await expect(blockMember(ORG, NIL, KEY)).rejects.toThrow(TypeError)
    await expect(blockMember(ORG, MEMBER, NIL)).rejects.toThrow(TypeError)
    expect(network).not.toHaveBeenCalled()
  })
})

describe('unblocking a member', () => {
  it('names the membership in the path', async () => {
    network.mockResolvedValue(new Response(null, { status: 204 }))
    await expect(unblockMember(ORG, MEMBER)).resolves.toBeUndefined()
    expect(lastRequest().method).toBe('DELETE')
    expect(lastRequest().url).toBe(`${CORE}/organisations/${ORG}/workspace/blocks/${MEMBER}`)
  })

  it('takes nothing but 204 for a success', async () => {
    network.mockResolvedValue(json(200, {}))
    await expect(unblockMember(ORG, MEMBER)).rejects.toBeInstanceOf(InvalidBlocksAnswer)
    network.mockResolvedValue(json(404, {}))
    await expect(unblockMember(ORG, MEMBER)).rejects.toMatchObject({ status: 404 })
  })
})

describe('the memberships behind senders', () => {
  it('gives the ones Core verified', async () => {
    network.mockResolvedValue(json(200, { channelId: CHANNEL, members: { [ALICE]: MEMBER } }))
    await expect(resolveSenderMemberships(ORG, CHANNEL, [ALICE, BOB])).resolves.toEqual(
      new Map([[ALICE, MEMBER]])
    )
    await expect(lastRequest().json()).resolves.toEqual({
      channelId: CHANNEL,
      matrixUserIds: [ALICE, BOB],
    })
  })

  it.each([
    ['another channel', { channelId: ORG, members: {} }],
    ['a sender nobody asked about', { channelId: CHANNEL, members: { [BOB]: MEMBER } }],
    ['a membership that is no UUID', { channelId: CHANNEL, members: { [ALICE]: 'member' } }],
    ['a nil membership', { channelId: CHANNEL, members: { [ALICE]: NIL } }],
    ['a sender that is no Matrix account', { channelId: CHANNEL, members: { alice: MEMBER } }],
  ])('refuses an answer for %s', async (_case, body) => {
    network.mockResolvedValue(json(200, body))
    await expect(resolveSenderMemberships(ORG, CHANNEL, [ALICE])).rejects.toBeInstanceOf(
      InvalidBlocksAnswer
    )
  })

  const people = (count: number) =>
    Array.from({ length: count }, (_, at) => `@user${at}:acme.kodera.test`)

  it('asks about each sender once, and about 50 at most', async () => {
    network.mockImplementation(async () => json(200, { channelId: CHANNEL, members: {} }))
    await resolveSenderMemberships(ORG, CHANNEL, [ALICE, BOB, ALICE])
    await expect(lastRequest().json()).resolves.toMatchObject({ matrixUserIds: [ALICE, BOB] })
    await resolveSenderMemberships(ORG, CHANNEL, [...people(50), ...people(50)])
    await expect(lastRequest().json()).resolves.toMatchObject({ matrixUserIds: people(50) })
    expect(network).toHaveBeenCalledTimes(2)

    await expect(resolveSenderMemberships(ORG, CHANNEL, people(51))).rejects.toThrow(RangeError)
    expect(network).toHaveBeenCalledTimes(2)
  })

  it('sends nothing when there is nobody to ask about', async () => {
    await expect(resolveSenderMemberships(ORG, CHANNEL, [])).resolves.toEqual(new Map())
    expect(network).not.toHaveBeenCalled()
  })

  it('sends nothing for a sender that is no Matrix account', async () => {
    await expect(resolveSenderMemberships(ORG, CHANNEL, [ALICE, 'bob'])).rejects.toThrow(TypeError)
    expect(network).not.toHaveBeenCalled()
  })
})

describe('leaving the blocked people out of a timeline', () => {
  const event = (id: string, sender: string, type = 'm.room.message') => ({ id, sender, type })
  const events = [
    event('1', ALICE),
    event('2', BOB),
    event('3', ALICE, 'm.reaction'),
    event('4', ALICE, 'io.kodera.poll.end'),
  ]
  const ids = (list: readonly { id: string }[]) => list.map(({ id }) => id)
  const nobody = new Set<string>()

  it('drops what a blocked Matrix account sent, but not the end of a poll', () => {
    const shown = filterBlockedTimelineEvents(events, new Set([ALICE]), nobody, new Map())
    expect(ids(shown)).toEqual(['2', '4'])
  })

  it('drops a sender known only by the blocked membership', () => {
    const senders = new Map([
      [ALICE, OTHER],
      [BOB, MEMBER],
    ])
    const shown = filterBlockedTimelineEvents(events, nobody, new Set([MEMBER]), senders)
    expect(ids(shown)).toEqual(['1', '3', '4'])
  })

  it('keeps a sender whose membership is not known', () => {
    expect(filterBlockedTimelineEvents(events, nobody, new Set([MEMBER]), new Map())).toBe(events)
  })

  it('gives the same array when nothing is left out', () => {
    expect(filterBlockedTimelineEvents(events, nobody, nobody, new Map())).toBe(events)
    expect(
      filterBlockedTimelineEvents(events, new Set(['@carol:acme.kodera.test']), nobody, new Map())
    ).toBe(events)
  })
})
