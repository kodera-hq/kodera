import { QueryClient, QueryClientProvider, useQuery } from '@tanstack/react-query'
import { act, render, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { useCachedWorkspace } from './workspaceCache'
import type { WorkspaceRead } from './queries'

function workspaceRead(displayName: string): WorkspaceRead {
  return {
    workspace: {
      id: 'ws-1',
      organisation_id: 'org-1',
      display_name: displayName,
      state: 'initialised',
      setup: { state: 'ready', reason: null },
      can_initialise: false,
      categories: [],
      uncategorised_channels: [],
    },
    requestId: undefined,
  }
}

describe('useCachedWorkspace', () => {
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('ignores observer attach, fetch, unrelated, and child keys while reacting to update and removal', async () => {
    const errorSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    const client = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    })
    const cache = client.getQueryCache()
    const rawSubscribe = cache.subscribe.bind(cache)
    let notifyCount = 0

    vi.spyOn(cache, 'subscribe').mockImplementation((cb) =>
      rawSubscribe((event) => {
        const origGetData = client.getQueryData.bind(client)
        const spy = vi.spyOn(client, 'getQueryData').mockImplementation((...args) => {
          notifyCount++
          return origGetData(...args)
        })
        try {
          cb(event)
        } finally {
          spy.mockRestore()
        }
      })
    )

    function Reader({ orgId }: { orgId: string }) {
      const ws = useCachedWorkspace(orgId)
      return <div data-testid="cached">{ws?.display_name ?? 'empty'}</div>
    }

    const view = render(
      <QueryClientProvider client={client}>
        <Reader orgId="org-1" />
      </QueryClientProvider>
    )

    const callsAfterMount = notifyCount
    expect(view.getByTestId('cached').textContent).toBe('empty')

    // Unrelated query, child key & other-org workspace writes/removals must not notify Reader.
    act(() => {
      client.setQueryData(['unrelated', 'org-1'], { ok: true })
      client.setQueryData(['workspace', 'org-1', 'child'], { ok: true })
      client.setQueryData(['workspace', 'org-2'], workspaceRead('Other Org'))
      client.removeQueries({ queryKey: ['workspace', 'org-2'], exact: true })
    })
    expect(notifyCount).toBe(callsAfterMount)

    // Observer attachment + in-flight fetch on ['workspace', 'org-1'] must not notify Reader.
    function Sibling({ orgId }: { orgId: string }) {
      useQuery({
        queryKey: ['workspace', orgId],
        queryFn: () => new Promise<WorkspaceRead>(() => {}),
      })
      return null
    }
    render(
      <QueryClientProvider client={client}>
        <Sibling orgId="org-1" />
      </QueryClientProvider>
    )
    expect(notifyCount).toBe(callsAfterMount)

    // Exact workspace key update notifies Reader.
    act(() => {
      client.setQueryData(['workspace', 'org-1'], workspaceRead('Updated Org'))
    })
    await waitFor(() => {
      expect(view.getByTestId('cached').textContent).toBe('Updated Org')
    })
    expect(notifyCount).toBeGreaterThan(callsAfterMount)
    const callsAfterUpdate = notifyCount

    // Exact workspace key removal resets Reader back to empty.
    act(() => {
      client.removeQueries({ queryKey: ['workspace', 'org-1'], exact: true })
    })
    await waitFor(() => {
      expect(view.getByTestId('cached').textContent).toBe('empty')
    })
    expect(notifyCount).toBeGreaterThan(callsAfterUpdate)
    expect(errorSpy).not.toHaveBeenCalled()
  })
})
