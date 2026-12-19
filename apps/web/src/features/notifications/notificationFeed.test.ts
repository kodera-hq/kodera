import { describe, expect, it, vi } from 'vitest'
import { NotificationFeed } from './notificationFeed'

const item = (overrides: Record<string, unknown> = {}) => ({
  id: crypto.randomUUID(),
  kind: 'mention',
  resourceId: crypto.randomUUID(),
  createdAt: '2026-11-12T09:00:00Z',
  readAt: null,
  ...overrides,
})

describe('the notification feed', () => {
  it('counts the unread ones, accepts every contract kind including reminder, and drops what Core should never send', async () => {
    const contractKinds = ['mention', 'invitation', 'moderation', 'document', 'reminder'] as const
    const feed = new NotificationFeed(async () => ({
      data: [
        ...contractKinds.map((kind) => item({ kind })),
        item({ kind: 'mention', readAt: '2026-11-12T10:00:00Z' }),
        item({ kind: 'payment' }),
        item({ createdAt: 'never' }),
        item({ id: 4 }),
        null,
      ],
    }))
    await feed.refresh()
    expect(feed.getSnapshot()).toMatchObject({ status: 'ready', unread: 5 })
    expect(feed.getSnapshot().items).toHaveLength(6)
    expect(
      feed
        .getSnapshot()
        .items.slice(0, 5)
        .map((entry) => entry.kind)
    ).toEqual(contractKinds)
  })

  it('says when Core cannot be reached, keeping what it showed', async () => {
    const list = vi
      .fn()
      .mockResolvedValueOnce({ data: [item()] })
      .mockRejectedValueOnce(new Error('x'))
    const feed = new NotificationFeed(list)
    await feed.refresh()
    await feed.refresh()
    expect(feed.getSnapshot()).toMatchObject({ status: 'unavailable', unread: 1 })
  })

  it('marks every unread one read, and shows them unread again when Core refuses', async () => {
    const markRead = vi.fn().mockResolvedValueOnce(undefined).mockRejectedValueOnce(new Error('x'))
    const unread = [item(), item()]
    const feed = new NotificationFeed(async () => ({ data: unread }), markRead)
    await feed.refresh()
    await feed.markAllRead()
    expect(markRead).toHaveBeenCalledWith(unread.map((i) => i.id))
    expect(feed.getSnapshot().unread).toBe(0)

    const again = new NotificationFeed(async () => ({ data: [item()] }), markRead)
    await again.refresh()
    await again.markAllRead()
    expect(again.getSnapshot().unread).toBe(1)
  })

  it('loads additional cursor pages without duplicating items and stops when has_more is false', async () => {
    const first = item({ id: 'n-1' })
    const second = item({ id: 'n-2' })
    const third = item({ id: 'n-3', readAt: '2026-11-12T10:00:00Z' })
    const list = vi
      .fn()
      .mockResolvedValueOnce({ data: [first, second], has_more: true, next_cursor: 'cur-1' })
      .mockResolvedValueOnce({ data: [second, third], has_more: false, next_cursor: null })
    const feed = new NotificationFeed(list)
    await feed.refresh()
    expect(feed.getSnapshot()).toMatchObject({
      status: 'ready',
      unread: 2,
      hasMore: true,
      loadingMore: false,
    })
    await feed.loadMore()
    expect(list).toHaveBeenNthCalledWith(2, 'cur-1')
    expect(feed.getSnapshot().items.map((i) => i.id)).toEqual(['n-1', 'n-2', 'n-3'])
    expect(feed.getSnapshot()).toMatchObject({
      status: 'ready',
      unread: 2,
      hasMore: false,
      loadingMore: false,
    })
  })

  it('keeps loaded items, sets loadMoreFailed, and clears loadingMore if loadMore fails', async () => {
    const list = vi
      .fn()
      .mockResolvedValueOnce({ data: [item({ id: 'n-1' })], has_more: true, next_cursor: 'cur-1' })
      .mockRejectedValueOnce(new Error('network'))
    const feed = new NotificationFeed(list)
    await feed.refresh()
    await feed.loadMore()
    expect(feed.getSnapshot()).toMatchObject({
      status: 'ready',
      unread: 1,
      hasMore: true,
      loadingMore: false,
      loadMoreFailed: true,
    })
    expect(feed.getSnapshot().items).toHaveLength(1)
  })

  it('deduplicates duplicate IDs returned on page 1 during refresh', async () => {
    const dup = item({ id: 'n-dup' })
    const other = item({ id: 'n-other' })
    const feed = new NotificationFeed(async () => ({ data: [dup, dup, other], has_more: false }))
    await feed.refresh()
    expect(feed.getSnapshot().items.map((i) => i.id)).toEqual(['n-dup', 'n-other'])
    expect(feed.getSnapshot().unread).toBe(2)
  })

  it('preserves older loaded pages and next cursor across periodic refresh polls', async () => {
    const n0 = item({ id: 'n-0' })
    const n1 = item({ id: 'n-1' })
    const n2 = item({ id: 'n-2' })
    const n3 = item({ id: 'n-3' })
    const list = vi
      .fn()
      .mockResolvedValueOnce({ data: [n1], has_more: true, next_cursor: 'cur-2' })
      .mockResolvedValueOnce({ data: [n2], has_more: true, next_cursor: 'cur-3' })
      .mockResolvedValueOnce({ data: [n0, n1], has_more: true, next_cursor: 'cur-2-fresh' })
      .mockResolvedValueOnce({ data: [n3], has_more: false, next_cursor: null })
    const feed = new NotificationFeed(list)
    await feed.refresh()
    await feed.loadMore()
    expect(feed.getSnapshot().items.map((i) => i.id)).toEqual(['n-1', 'n-2'])
    // Minute poll refreshes page 1 with a new item n-0 without dropping older item n-2.
    await feed.refresh()
    expect(feed.getSnapshot().items.map((i) => i.id)).toEqual(['n-0', 'n-1', 'n-2'])
    expect(feed.getSnapshot().hasMore).toBe(true)
    // Subsequent loadMore continues from cur-3 rather than re-fetching page 2.
    await feed.loadMore()
    expect(list).toHaveBeenNthCalledWith(4, 'cur-3')
    expect(feed.getSnapshot().items.map((i) => i.id)).toEqual(['n-0', 'n-1', 'n-2', 'n-3'])
    expect(feed.getSnapshot().hasMore).toBe(false)
  })

  it('drops a stale loadMore response when refresh commits while loadMore is in flight and clears loadingMore', async () => {
    let resolvePage2!: (value: unknown) => void
    const list = vi
      .fn()
      .mockResolvedValueOnce({ data: [item({ id: 'n-1' })], has_more: true, next_cursor: 'cur-1' })
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            resolvePage2 = resolve
          })
      )
      .mockResolvedValueOnce({
        data: [item({ id: 'n-fresh' })],
        has_more: false,
        next_cursor: null,
      })
    const feed = new NotificationFeed(list)
    await feed.refresh()
    const inFlightLoadMore = feed.loadMore()
    expect(feed.getSnapshot().loadingMore).toBe(true)
    await feed.refresh()
    resolvePage2({ data: [item({ id: 'n-stale' })], has_more: true, next_cursor: 'cur-stale' })
    await inFlightLoadMore
    expect(feed.getSnapshot().items.map((i) => i.id)).toEqual(['n-fresh'])
    expect(feed.getSnapshot().loadingMore).toBe(false)
    expect(feed.getSnapshot().hasMore).toBe(false)
  })

  it('enforces the 500-item loaded cap and clears hasMore once reached', async () => {
    const page1 = Array.from({ length: 300 }, (_, i) => item({ id: `p1-${i}` }))
    const page2 = Array.from({ length: 250 }, (_, i) => item({ id: `p2-${i}` }))
    const list = vi
      .fn()
      .mockResolvedValueOnce({ data: page1, has_more: true, next_cursor: 'cur-2' })
      .mockResolvedValueOnce({ data: page2, has_more: true, next_cursor: 'cur-3' })
    const feed = new NotificationFeed(list)
    await feed.refresh()
    await feed.loadMore()
    expect(feed.getSnapshot().items).toHaveLength(500)
    expect(feed.getSnapshot().hasMore).toBe(false)
  })

  it('batches markRead across chunks of 200, rolls back only failed middle chunk, and continues remaining chunks', async () => {
    const rows = Array.from({ length: 450 }, (_, i) => item({ id: `n-${i}` }))
    const markRead = vi
      .fn()
      .mockResolvedValueOnce(undefined)
      .mockRejectedValueOnce(new Error('503'))
      .mockResolvedValueOnce(undefined)
    const feed = new NotificationFeed(async () => ({ data: rows, has_more: false }), markRead)
    await feed.refresh()
    await feed.markAllRead()
    expect(markRead).toHaveBeenCalledTimes(3)
    expect(markRead.mock.calls[0]?.[0]).toHaveLength(200)
    expect(markRead.mock.calls[1]?.[0]).toHaveLength(200)
    expect(markRead.mock.calls[2]?.[0]).toHaveLength(50)
    // Chunks 1 (200) and 3 (50) remain read; only chunk 2 (200) is restored unread.
    expect(feed.getSnapshot().unread).toBe(200)
  })

  it('stops sending remaining markRead chunks if reset() runs between chunks', async () => {
    const rows = Array.from({ length: 250 }, (_, i) => item({ id: `n-${i}` }))
    let resolveFirstChunk!: () => void
    const markRead = vi
      .fn()
      .mockImplementationOnce(
        () =>
          new Promise<void>((resolve) => {
            resolveFirstChunk = resolve
          })
      )
      .mockResolvedValueOnce(undefined)
    const feed = new NotificationFeed(async () => ({ data: rows, has_more: false }), markRead)
    await feed.refresh()
    const pending = feed.markAllRead()
    feed.reset()
    resolveFirstChunk()
    await pending
    expect(markRead).toHaveBeenCalledTimes(1)
    expect(feed.getSnapshot().items).toHaveLength(0)
  })

  it('still rolls back a failed markRead when a concurrent refresh also fails', async () => {
    let rejectMarkRead!: (err: Error) => void
    const list = vi
      .fn()
      .mockResolvedValueOnce({ data: [item({ id: 'n-1' })], has_more: false })
      .mockRejectedValueOnce(new Error('offline'))
    const markRead = vi.fn().mockImplementationOnce(
      () =>
        new Promise<void>((_resolve, reject) => {
          rejectMarkRead = reject
        })
    )
    const feed = new NotificationFeed(list, markRead)
    await feed.refresh()
    const pendingMark = feed.markAllRead()
    expect(feed.getSnapshot().unread).toBe(0)
    await feed.refresh()
    expect(feed.getSnapshot().status).toBe('unavailable')
    rejectMarkRead(new Error('503'))
    await pendingMark
    expect(feed.getSnapshot().unread).toBe(1)
    expect(feed.getSnapshot().status).toBe('unavailable')
  })

  it('re-establishes pagination continuity when more than a full page of new notifications arrives', async () => {
    const olderPage1 = Array.from({ length: 50 }, (_, i) => item({ id: `old-p1-${i}` }))
    const olderPage2 = Array.from({ length: 10 }, (_, i) => item({ id: `old-p2-${i}` }))
    const newest50 = Array.from({ length: 50 }, (_, i) => item({ id: `new-${i}` }))
    const bridgedItem = item({ id: 'new-50-gap' })
    const list = vi
      .fn()
      .mockResolvedValueOnce({ data: olderPage1, has_more: true, next_cursor: 'cur-old-2' })
      .mockResolvedValueOnce({ data: olderPage2, has_more: false, next_cursor: null })
      .mockResolvedValueOnce({ data: newest50, has_more: true, next_cursor: 'cur-gap' })
      .mockResolvedValueOnce({
        data: [bridgedItem, ...olderPage1.slice(0, 5)],
        has_more: false,
        next_cursor: null,
      })
    const feed = new NotificationFeed(list)
    await feed.refresh()
    await feed.loadMore()
    expect(feed.getSnapshot().hasMore).toBe(false)
    // 51 new items arrive -> page 1 has zero overlap with old-p1/old-p2; cursor resets to cur-gap!
    await feed.refresh()
    expect(feed.getSnapshot().items.map((i) => i.id)).toEqual(newest50.map((i) => i.id))
    expect(feed.getSnapshot().hasMore).toBe(true)
    await feed.loadMore()
    expect(list).toHaveBeenNthCalledWith(4, 'cur-gap')
    expect(feed.getSnapshot().items.some((i) => i.id === 'new-50-gap')).toBe(true)
  })

  it('clears cached older pages and cursor when refresh returns an authoritative empty terminal page', async () => {
    const list = vi
      .fn()
      .mockResolvedValueOnce({ data: [item({ id: 'n-1' })], has_more: true, next_cursor: 'cur-2' })
      .mockResolvedValueOnce({ data: [item({ id: 'n-2' })], has_more: true, next_cursor: 'cur-3' })
      .mockResolvedValueOnce({ data: [], has_more: false, next_cursor: null })
    const feed = new NotificationFeed(list)
    await feed.refresh()
    await feed.loadMore()
    expect(feed.getSnapshot().items).toHaveLength(2)
    await feed.refresh()
    expect(feed.getSnapshot()).toMatchObject({
      status: 'ready',
      items: [],
      unread: 0,
      hasMore: false,
    })
  })

  it('replaces cached older pages when refresh returns a non-empty overlapping terminal page', async () => {
    const a = item({ id: 'n-a' })
    const b = item({ id: 'n-b' })
    const c = item({ id: 'n-c' })
    const d = item({ id: 'n-d' })
    const list = vi
      .fn()
      .mockResolvedValueOnce({ data: [a, b], has_more: true, next_cursor: 'cur-2' })
      .mockResolvedValueOnce({ data: [c, d], has_more: true, next_cursor: 'cur-3' })
      .mockResolvedValueOnce({ data: [a], has_more: false, next_cursor: null })
    const feed = new NotificationFeed(list)
    await feed.refresh()
    await feed.loadMore()
    expect(feed.getSnapshot().items.map((i) => i.id)).toEqual(['n-a', 'n-b', 'n-c', 'n-d'])
    await feed.refresh()
    expect(feed.getSnapshot().items.map((i) => i.id)).toEqual(['n-a'])
    expect(feed.getSnapshot()).toMatchObject({
      status: 'ready',
      unread: 1,
      hasMore: false,
    })
  })

  it('drops notifications removed from a non-terminal refreshed first page without resurrecting them', async () => {
    const a = item({ id: 'n-a' })
    const b = item({ id: 'n-b' })
    const c = item({ id: 'n-c' })
    const d = item({ id: 'n-d' })
    const list = vi
      .fn()
      .mockResolvedValueOnce({ data: [a, b], has_more: true, next_cursor: 'cur-2' })
      .mockResolvedValueOnce({ data: [c, d], has_more: true, next_cursor: 'cur-3' })
      .mockResolvedValueOnce({ data: [b, c], has_more: true, next_cursor: 'cur-3-fresh' })
    const feed = new NotificationFeed(list)
    await feed.refresh()
    await feed.loadMore()
    await feed.refresh()
    expect(feed.getSnapshot().items.map((i) => i.id)).toEqual(['n-b', 'n-c', 'n-d'])
    expect(feed.getSnapshot().unread).toBe(3)
  })

  it('keeps a successfully marked-read notification read when an earlier refresh resolves late', async () => {
    const n1 = item({ id: 'n-1' })
    const n2 = item({ id: 'n-2' })
    const n3 = item({ id: 'n-3' })
    let resolveStaleRefresh!: (value: unknown) => void
    const list = vi
      .fn()
      .mockResolvedValueOnce({ data: [n1, n2], has_more: true, next_cursor: 'cur-2' })
      .mockResolvedValueOnce({ data: [n3], has_more: false, next_cursor: null })
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            resolveStaleRefresh = resolve
          })
      )
      .mockResolvedValueOnce({
        data: [item({ id: 'n-0' }), n1],
        has_more: true,
        next_cursor: 'cur-2-fresh',
      })
    const markRead = vi.fn().mockResolvedValue(undefined)
    const feed = new NotificationFeed(list, markRead)
    await feed.refresh()
    await feed.loadMore()
    // Start a refresh while n-2 is still unread on the server.
    const staleRefresh = feed.refresh()
    // Mark n-2 read and persist before stale refresh returns.
    await feed.markRead(['n-2'])
    expect(feed.getSnapshot().unread).toBe(2)
    // Stale refresh resolves with n-2 readAt: null -> must NOT revert n-2 to unread!
    resolveStaleRefresh({ data: [n1, n2], has_more: true, next_cursor: 'cur-2' })
    await staleRefresh
    const afterStale = feed.getSnapshot().items.find((i) => i.id === 'n-2')
    expect(afterStale).toBeDefined()
    expect(typeof afterStale?.readAt).toBe('string')
    expect(feed.getSnapshot().unread).toBe(2)
    // Even after a subsequent paginated poll pushes n-2 past page 1, n-2 stays present and read.
    await feed.refresh()
    const afterPoll = feed.getSnapshot().items.find((i) => i.id === 'n-2')
    expect(afterPoll).toBeDefined()
    expect(typeof afterPoll?.readAt).toBe('string')
  })
})
