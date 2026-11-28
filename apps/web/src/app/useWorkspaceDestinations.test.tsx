import { act, renderHook, waitFor } from '@testing-library/react'
import { beforeEach, expect, it, vi } from 'vitest'
import type { components } from '../api/schema'
import { useWorkspaceDestinations } from './useWorkspaceDestinations'

const mocks = vi.hoisted(() => ({
  list: vi.fn(),
  snapshot: { generation: 1, credentialGeneration: 1, status: 'ready' as const },
}))
vi.mock('../features/passport/passportClient', () => ({ listPassportWorkspaces: mocks.list }))
vi.mock('../auth/oidc', () => ({
  authAdapter: { getAccessToken: () => 'access-token', getSnapshot: () => mocks.snapshot },
}))
const me: components['schemas']['Me'] = {
  id: 'person',
  email: 'person@example.test',
  locale: 'fr',
  staff: false,
  identities: [],
  organisations: [
    {
      organisation: { id: 'current', slug: 'small-team', name: 'Small Team', realm: 'community' },
      membership_id: 'member',
      role: 'org_owner',
      state: 'active',
    },
  ],
}
const directory = {
  user: { id: me.id },
  workspaces: [
    {
      organisation_id: 'sibling',
      organisation_slug: 'sovereign-team',
      organisation_name: 'Sovereign Team',
      realm: 'sovereign-team',
    },
  ],
}
beforeEach(() => {
  mocks.list.mockReset()
  mocks.snapshot = { generation: 1, credentialGeneration: 1, status: 'ready' }
})

it('renders current memberships immediately and then adds asynchronously discovered realms', async () => {
  let resolve!: (value: typeof directory) => void
  mocks.list.mockReturnValue(
    new Promise((r) => {
      resolve = r
    })
  )
  const { result } = renderHook(() => useWorkspaceDestinations(me, mocks.snapshot, true))
  expect(result.current.map((e) => e.slug)).toEqual(['small-team'])
  expect(mocks.list).toHaveBeenCalledWith({ sessionToken: 'access-token' })
  await act(async () => resolve(directory))
  expect(result.current.map((e) => e.slug)).toEqual(['small-team', 'sovereign-team'])
})

it('fails open to Me when Passport is unavailable', async () => {
  mocks.list.mockRejectedValue(new Error('offline'))
  const { result } = renderHook(() => useWorkspaceDestinations(me, mocks.snapshot, true))
  await waitFor(() => expect(mocks.list).toHaveBeenCalledTimes(1))
  expect(result.current.map((e) => e.slug)).toEqual(['small-team'])
})

it('discards late results from a retired session and hides previously discovered siblings', async () => {
  let resolve!: (value: typeof directory) => void
  mocks.list
    .mockReturnValueOnce(
      new Promise((r) => {
        resolve = r
      })
    )
    .mockResolvedValue(directory)
  const { result, rerender } = renderHook(() => useWorkspaceDestinations(me, mocks.snapshot, true))
  mocks.snapshot = { generation: 2, credentialGeneration: 2, status: 'ready' }
  await act(async () => resolve(directory))
  expect(result.current).toHaveLength(1)
  rerender()
  await waitFor(() => expect(result.current).toHaveLength(2))
  mocks.snapshot = { generation: 3, credentialGeneration: 3, status: 'ready' }
  mocks.list.mockReturnValue(new Promise(() => {}))
  rerender()
  expect(result.current).toHaveLength(1)
})

it('does no discovery while Me belongs to a different auth authority', () => {
  renderHook(() => useWorkspaceDestinations(me, mocks.snapshot, false))
  expect(mocks.list).not.toHaveBeenCalled()
})

it('ignores a Passport directory for another person', async () => {
  mocks.list.mockResolvedValue({ ...directory, user: { id: 'other-person' } })
  const { result } = renderHook(() => useWorkspaceDestinations(me, mocks.snapshot, true))
  await act(async () => {})
  expect(result.current).toHaveLength(1)
})

it('ignores a response when its credential has been replaced within the session', async () => {
  let resolve!: (value: typeof directory) => void
  mocks.list.mockReturnValue(
    new Promise((r) => {
      resolve = r
    })
  )
  const { result } = renderHook(() => useWorkspaceDestinations(me, mocks.snapshot, true))
  mocks.snapshot = { ...mocks.snapshot, credentialGeneration: 2 }
  await act(async () => resolve(directory))
  expect(result.current).toHaveLength(1)
})

it('does not query the customer Passport directory for staff', () => {
  renderHook(() => useWorkspaceDestinations({ ...me, staff: true }, mocks.snapshot, true))
  expect(mocks.list).not.toHaveBeenCalled()
})

it.each([401, 403])(
  'purges sibling workspaces immediately after credential renewal and a %s refusal',
  async (status) => {
    mocks.list.mockResolvedValueOnce(directory)
    const { result, rerender } = renderHook(() =>
      useWorkspaceDestinations(me, mocks.snapshot, true)
    )
    await waitFor(() => expect(result.current).toHaveLength(2))
    let reject!: (error: unknown) => void
    mocks.list.mockReturnValueOnce(
      new Promise((_, fail) => {
        reject = fail
      })
    )
    mocks.snapshot = { ...mocks.snapshot, credentialGeneration: 2 }
    rerender()
    expect(result.current.map((entry) => entry.slug)).toEqual(['small-team'])
    await act(async () => reject({ status }))
    expect(result.current.map((entry) => entry.slug)).toEqual(['small-team'])
  }
)
