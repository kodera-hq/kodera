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
})
