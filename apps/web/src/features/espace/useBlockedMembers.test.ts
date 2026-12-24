import { act, renderHook, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiProblem } from '../../api/client'
import type { AuthLifetime } from '../../auth/authLifetimeContext'
import {
  listBlockedMembers,
  resolveSenderMemberships,
  type BlockedMemberRecord,
  type BlockedMembersPage,
} from '../workspace/moderation/userBlocksApi'
import type * as UserBlocksApi from '../workspace/moderation/userBlocksApi'
import type { EspaceStoreLike } from './liveViewModel'
import type { BlockedSenders, EspaceSnapshot, WorkspaceRuntimeContext } from './matrix/store'
import { knownBlockedMembers, readBlockedMembers, useBlockedMembers } from './useBlockedMembers'

vi.mock('../workspace/moderation/userBlocksApi', async (importOriginal) => ({
  ...(await importOriginal<typeof UserBlocksApi>()),
  listBlockedMembers: vi.fn(),
  resolveSenderMemberships: vi.fn(),
}))

const list = vi.mocked(listBlockedMembers)
const resolve = vi.mocked(resolveSenderMemberships)

const ORG = '11111111-1111-4111-8111-111111111111'
const OTHER_ORG = '99999999-9999-4999-8999-999999999999'
const CHANNEL = 'a1111111-1111-4111-8111-000000000001'
const ROOM = '!general:acme.kodera.test'
const ME = '@me:acme.kodera.test'
const ALICE = '@alice:acme.kodera.test'
const BOB = '@bob:acme.kodera.test'
const ALICE_MEMBER = '22222222-2222-4222-8222-222222222222'
const BOB_MEMBER = '33333333-3333-4333-8333-333333333333'

const blocked = (membershipId: string, matrixUserId: string | null): BlockedMemberRecord => ({
  id: membershipId,
  membershipId,
  matrixUserId,
  createdAt: '2026-12-01T08:00:00Z',
})
const alice = blocked(ALICE_MEMBER, ALICE)
const bob = blocked(BOB_MEMBER, BOB)
const page = (items: BlockedMemberRecord[], nextCursor: string | null = null) =>
  ({ items, hasMore: nextCursor !== null, nextCursor }) satisfies BlockedMembersPage
const refusal = (status: number) => new ApiProblem({ status, type: null, title: '' })

const snapshot: EspaceSnapshot = {
  status: 'live',
  rooms: [],
  invites: [],
  channels: new Map([[CHANNEL, { state: 'resolved', roomId: ROOM }]]),
}
const lifetime: AuthLifetime = {
  getSnapshot: () => ({}) as ReturnType<AuthLifetime['getSnapshot']>,
  hasUsableCredential: () => true,
  getRetirementStamp: () => ({}),
  subscribe: () => () => undefined,
}

function setup(props: { userId?: string; lifetime?: AuthLifetime | null } = {}) {
  let last: BlockedSenders | undefined
  const setWorkspaceContext = vi.fn((context: WorkspaceRuntimeContext) => {
    last = context.blocked
  })
  const store = {
    setWorkspaceContext,
    getSenders: () => new Set([ME, ALICE, BOB, 'not-an-account']),
  } as unknown as EspaceStoreLike
  const initialProps: { organisationId: string; signedIn?: boolean } = { organisationId: ORG }
  const view = renderHook(
    ({ organisationId, signedIn = true }) =>
      useBlockedMembers({
        store,
        snapshot,
        organisationId,
        channelId: CHANNEL,
        userId: !signedIn ? undefined : 'userId' in props ? props.userId : ME,
        lifetime: props.lifetime === undefined ? lifetime : props.lifetime,
      }),
    { initialProps }
  )
  const hidden = () => [...(last?.matrixIds ?? [])]
  return { ...view, setWorkspaceContext, hidden, last: () => last }
}

const comeBack = () => act(async () => void document.dispatchEvent(new Event('visibilitychange')))

beforeEach(() => {
  list.mockReset()
  resolve.mockReset()
  vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
})
afterEach(() => vi.restoreAllMocks())

describe('reading the whole list', () => {
  const signal = new AbortController().signal

  it('follows the cursor to the last page', async () => {
    list.mockResolvedValueOnce(page([alice], 'c1')).mockResolvedValueOnce(page([bob]))
    await expect(readBlockedMembers(ORG, signal)).resolves.toEqual({
      outcome: 'complete',
      members: [alice, bob],
    })
    expect(list.mock.calls[1]![1]).toMatchObject({ cursor: 'c1' })
  })

  it('takes a 404 on the first page for a Core without blocks', async () => {
    list.mockRejectedValueOnce(refusal(404))
    await expect(readBlockedMembers(ORG, signal)).resolves.toEqual({
      outcome: 'unsupported',
      members: [],
    })
  })

  it('keeps the pages read before one that fails', async () => {
    list.mockResolvedValueOnce(page([alice], 'c1')).mockRejectedValueOnce(refusal(404))
    await expect(readBlockedMembers(ORG, signal)).resolves.toEqual({
      outcome: 'partial',
      members: [alice],
    })
  })

  it('stops on a cursor it has already followed', async () => {
    list.mockResolvedValue(page([], 'c1'))
    await expect(readBlockedMembers(ORG, signal)).resolves.toMatchObject({ outcome: 'partial' })
    expect(list).toHaveBeenCalledTimes(2)
  })

  it('brings somebody back only on a complete list', () => {
    expect(knownBlockedMembers([alice], { outcome: 'partial', members: [bob] })).toEqual([
      alice,
      bob,
    ])
    expect(knownBlockedMembers([alice], { outcome: 'unsupported', members: [] })).toEqual([alice])
    expect(knownBlockedMembers([alice], { outcome: 'complete', members: [bob] })).toEqual([bob])
  })

  it('takes a 404 for a failure once a page was read', async () => {
    const support = { confirmed: false }
    list.mockResolvedValueOnce(page([]))
    await readBlockedMembers(ORG, signal, support)
    expect(support.confirmed).toBe(true)
    list.mockRejectedValueOnce(refusal(404))
    await expect(readBlockedMembers(ORG, signal, support)).resolves.toEqual({
      outcome: 'partial',
      members: [],
    })
  })

  it('never forgets the Matrix account of somebody still listed', () => {
    const unnamed = blocked(ALICE_MEMBER, null)
    for (const outcome of ['partial', 'complete'] as const)
      expect(knownBlockedMembers([alice], { outcome, members: [unnamed] })).toEqual([alice])
    // The same member on two pages of one answer.
    expect(knownBlockedMembers([], { outcome: 'partial', members: [alice, unnamed] })).toEqual([
      alice,
    ])
    // An account learned since, or another one, replaces what was known.
    expect(knownBlockedMembers([unnamed], { outcome: 'partial', members: [alice] })).toEqual([
      alice,
    ])
    const moved = blocked(ALICE_MEMBER, '@alice2:acme.kodera.test')
    expect(knownBlockedMembers([alice], { outcome: 'partial', members: [moved] })).toEqual([moved])
  })
})

describe('the blocked people of the open workspace', () => {
  it('hides them from the store, and brings back the ones unblocked elsewhere', async () => {
    list.mockResolvedValueOnce(page([alice, bob]))
    const view = setup()
    await waitFor(() => expect(view.hidden()).toEqual([ALICE, BOB]))
    list.mockResolvedValueOnce(page([bob]))
    await comeBack()
    await waitFor(() => expect(view.hidden()).toEqual([BOB]))
  })

  it('keeps them hidden when the list cannot be read again', async () => {
    list.mockResolvedValueOnce(page([alice]))
    const view = setup()
    await waitFor(() => expect(view.hidden()).toEqual([ALICE]))
    list.mockRejectedValueOnce(refusal(503))
    await comeBack()
    expect(list).toHaveBeenCalledTimes(2)
    expect(view.hidden()).toEqual([ALICE])
  })

  it('keeps the sender hidden when a partial read no longer names the account', async () => {
    list.mockResolvedValueOnce(page([alice]))
    const view = setup()
    await waitFor(() => expect(view.hidden()).toEqual([ALICE]))
    list
      .mockResolvedValueOnce(page([blocked(ALICE_MEMBER, null)], 'c1'))
      .mockRejectedValueOnce(refusal(503))
    await comeBack()
    expect(list).toHaveBeenCalledTimes(3)
    expect(view.hidden()).toEqual([ALICE])
  })

  it('keeps them and asks again after a 404 from a Core that had the list', async () => {
    vi.useFakeTimers()
    try {
      list.mockResolvedValueOnce(page([alice]))
      const view = setup()
      await act(() => vi.advanceTimersByTimeAsync(0))
      expect(view.hidden()).toEqual([ALICE])
      list.mockRejectedValueOnce(refusal(404))
      await comeBack()
      expect(view.hidden()).toEqual([ALICE])
      list.mockResolvedValueOnce(page([bob]))
      await act(() => vi.advanceTimersByTimeAsync(30_000))
      expect(list).toHaveBeenCalledTimes(3)
      expect(view.hidden()).toEqual([BOB])
    } finally {
      vi.useRealTimers()
    }
  })

  it('does not ask an older Core without the list again', async () => {
    vi.useFakeTimers()
    try {
      list.mockRejectedValue(refusal(404))
      setup()
      await act(() => vi.advanceTimersByTimeAsync(60_000))
      expect(list).toHaveBeenCalledTimes(1)
    } finally {
      vi.useRealTimers()
    }
  })

  it('empties the store at sign-out, and starts from nothing at the next sign-in', async () => {
    list.mockResolvedValueOnce(page([alice, blocked(BOB_MEMBER, null)]))
    resolve.mockResolvedValue(new Map([[BOB, BOB_MEMBER]]))
    const view = setup()
    await waitFor(() => expect(view.last()?.senderToMembership.size).toBe(1))
    const nobody = { matrixIds: new Set(), membershipIds: new Set(), senderToMembership: new Map() }

    view.rerender({ organisationId: ORG, signedIn: false })
    expect(view.last()).toEqual(nobody)

    list.mockReturnValueOnce(new Promise(() => undefined))
    view.rerender({ organisationId: ORG, signedIn: true })
    expect(list).toHaveBeenCalledTimes(2)
    expect(view.last()).toEqual(nobody)
  })

  it('asks about the senders again after a sign-out', async () => {
    list.mockResolvedValueOnce(page([blocked(ALICE_MEMBER, null)]))
    resolve.mockResolvedValue(new Map([[ALICE, ALICE_MEMBER]]))
    const view = setup()
    await waitFor(() => expect(view.last()?.senderToMembership.size).toBe(1))

    view.rerender({ organisationId: ORG, signedIn: false })
    list.mockResolvedValueOnce(page([blocked(ALICE_MEMBER, null)]))
    view.rerender({ organisationId: ORG, signedIn: true })
    await waitFor(() => expect(view.last()?.senderToMembership.size).toBe(1))
    expect(resolve).toHaveBeenCalledTimes(2)
  })

  it('empties the store when the view ends', async () => {
    list.mockResolvedValueOnce(page([alice]))
    const view = setup()
    await waitFor(() => expect(view.hidden()).toEqual([ALICE]))
    view.unmount()
    expect(view.hidden()).toEqual([])
    expect(view.last()?.membershipIds.size).toBe(0)
  })

  it('forgets them in another organisation, even before its list is read', async () => {
    list.mockResolvedValueOnce(page([alice]))
    const view = setup()
    await waitFor(() => expect(view.hidden()).toEqual([ALICE]))
    list.mockReturnValueOnce(new Promise(() => undefined))
    view.rerender({ organisationId: OTHER_ORG })
    expect(view.hidden()).toEqual([])
    expect(list.mock.lastCall![0]).toBe(OTHER_ORG)
  })

  it('drops the answer of an organisation since left', async () => {
    let answer: (value: BlockedMembersPage) => void = () => undefined
    list.mockReturnValueOnce(new Promise((done) => (answer = done)))
    list.mockResolvedValueOnce(page([bob]))
    const view = setup()
    view.rerender({ organisationId: OTHER_ORG })
    await waitFor(() => expect(view.hidden()).toEqual([BOB]))
    await act(async () => answer(page([alice])))
    expect(view.hidden()).toEqual([BOB])
  })

  it('finds a blocked member without a Matrix account by the channel’s senders', async () => {
    list.mockResolvedValueOnce(page([blocked(ALICE_MEMBER, null)]))
    resolve.mockResolvedValueOnce(new Map([[ALICE, ALICE_MEMBER]]))
    const view = setup()
    await waitFor(() => expect(view.last()?.senderToMembership.get(ALICE)).toBe(ALICE_MEMBER))
    expect(view.last()?.membershipIds).toEqual(new Set([ALICE_MEMBER]))
    // Each sender is asked about once, and the member never.
    expect(resolve).toHaveBeenCalledTimes(1)
    expect(resolve).toHaveBeenCalledWith(ORG, CHANNEL, [ALICE, BOB])
  })

  it('asks nothing about senders while every blocked member has an account', async () => {
    list.mockResolvedValueOnce(page([alice]))
    const view = setup()
    await waitFor(() => expect(view.hidden()).toEqual([ALICE]))
    expect(resolve).not.toHaveBeenCalled()
  })

  it.each([
    ['a store that is not the member’s own', { userId: undefined }],
    ['no signed-in session', { lifetime: null }],
  ])('leaves %s alone', (_case, props) => {
    const view = setup(props as Parameters<typeof setup>[0])
    expect(list).not.toHaveBeenCalled()
    expect(view.setWorkspaceContext).not.toHaveBeenCalled()
  })
})
