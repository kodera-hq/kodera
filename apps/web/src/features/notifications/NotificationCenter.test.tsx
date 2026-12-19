import { useRef, useState } from 'react'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'
import '../../i18n'
import type { EspaceStoreLike } from '../espace/liveViewModel'
import type { RoomSummary } from '../espace/matrix/store'
import { NotificationCenter } from './NotificationCenter'
import { NotificationFeed } from './notificationFeed'
import { UnifiedInboxModal } from './UnifiedInboxModal'

const ITEM = {
  id: '0190a1b2-0000-7000-8000-000000000001',
  kind: 'mention',
  resourceId: '0190a1b2-0000-7000-8000-0000000000aa',
  createdAt: '2026-11-19T10:00:00Z',
  readAt: null,
}

function room(roomId: string, name: string, mentions: number): RoomSummary {
  return { roomId, name, alias: null, kind: 'text', unread: mentions, mentions, occupancy: null }
}

function storeWith(rooms: RoomSummary[]): EspaceStoreLike {
  const snapshot = { status: 'live', rooms, invites: [], channels: new Map() }
  return { subscribe: () => () => {}, getSnapshot: () => snapshot } as unknown as EspaceStoreLike
}

describe('the notification inbox', () => {
  it('lists the rooms with unread mentions, and jumps to one, closing itself', async () => {
    const user = userEvent.setup()
    const openRoom = vi.fn()
    const source = new NotificationFeed(
      () => Promise.resolve({ data: [] }),
      () => Promise.resolve()
    )
    render(
      <NotificationCenter
        source={source}
        store={storeWith([
          room('!a:kodera.test', 'général', 2),
          room('!b:kodera.test', 'calme', 0),
        ])}
        onOpenRoom={openRoom}
      />
    )
    await user.click(screen.getByRole('button', { name: /Notifications, 1/u }))
    const list = await screen.findByRole('list', { name: 'Salons où vous êtes mentionné' })
    expect(list).toHaveTextContent('général')
    expect(list).not.toHaveTextContent('calme')
    await user.click(screen.getByRole('button', { name: /général/u }))
    expect(openRoom).toHaveBeenCalledWith('!a:kodera.test')
    await waitFor(() => expect(screen.queryByRole('list', { name: /mentionné/u })).toBeNull())
  })

  it('opens a notification by Enter, marking it read', async () => {
    const user = userEvent.setup()
    const markRead = vi.fn(() => Promise.resolve())
    const openItem = vi.fn()
    const source = new NotificationFeed(() => Promise.resolve({ data: [ITEM] }), markRead)
    render(<NotificationCenter source={source} onOpenNotification={openItem} />)
    await waitFor(() => expect(source.getSnapshot().unread).toBe(1))
    await user.click(screen.getByRole('button', { name: /Notifications, 1/u }))
    const item = await screen.findByRole('button', { name: /Quelqu’un vous a mentionné/u })
    item.focus()
    await user.keyboard('{Enter}')
    expect(openItem).toHaveBeenCalledWith(expect.objectContaining({ id: ITEM.id }))
    expect(markRead).toHaveBeenCalledWith([ITEM.id])
    expect(source.getSnapshot().unread).toBe(0)
  })

  it('leaves the items as text where nothing opens them', async () => {
    const user = userEvent.setup()
    const source = new NotificationFeed(
      () => Promise.resolve({ data: [ITEM] }),
      () => Promise.resolve()
    )
    render(<NotificationCenter source={source} store={storeWith([room('!a:k', 'général', 3)])} />)
    await waitFor(() => expect(source.getSnapshot().unread).toBe(1))
    await user.click(screen.getByRole('button', { name: /Notifications, 1/u }))
    await screen.findByText('Quelqu’un vous a mentionné')
    expect(screen.queryByRole('button', { name: /mentionné/u })).toBeNull()
    expect(screen.queryByText(/général/u)).toBeNull()
  })

  it('renders due reminder notifications from Core with localized copy', async () => {
    const user = userEvent.setup()
    const reminderItem = {
      ...ITEM,
      id: '0190a1b2-0000-7000-8000-000000000002',
      kind: 'reminder',
    }
    const source = new NotificationFeed(
      () => Promise.resolve({ data: [reminderItem] }),
      () => Promise.resolve()
    )
    render(<NotificationCenter source={source} />)
    await waitFor(() => expect(source.getSnapshot().unread).toBe(1))
    await user.click(screen.getByRole('button', { name: /Notifications, 1/u }))
    await screen.findByText('Un rappel est arrivé à échéance')
  })

  it('restores keyboard focus to the bell trigger after opening a reminder modal and pressing Escape', async () => {
    const user = userEvent.setup()
    const reminderItem = {
      ...ITEM,
      id: '0190a1b2-0000-7000-8000-000000000003',
      kind: 'reminder',
    }
    const source = new NotificationFeed(
      () => Promise.resolve({ data: [reminderItem] }),
      () => Promise.resolve()
    )
    function Harness() {
      const [inboxOpen, setInboxOpen] = useState(false)
      const openerRef = useRef<HTMLElement | null>(null)
      return (
        <>
          <NotificationCenter
            source={source}
            onOpenNotification={(item) => {
              if (item.kind === 'reminder') {
                openerRef.current =
                  document.activeElement instanceof HTMLElement ? document.activeElement : null
                setInboxOpen(true)
              }
            }}
          />
          {inboxOpen ? (
            <UnifiedInboxModal
              open
              initialTab="reminders"
              onOpenChange={setInboxOpen}
              returnFocusTo={openerRef}
              source={source}
            />
          ) : null}
        </>
      )
    }
    render(<Harness />)
    await waitFor(() => expect(source.getSnapshot().unread).toBe(1))
    const bell = screen.getByRole('button', { name: /Notifications, 1/u })
    bell.focus()
    await user.keyboard('{Enter}')
    const item = await screen.findByRole('button', { name: /Un rappel est arrivé à échéance/u })
    item.focus()
    await user.keyboard('{Enter}')
    const remindersTab = await screen.findByTestId('unified-inbox-tab-reminders')
    expect(remindersTab).toHaveAttribute('aria-selected', 'true')
    await user.keyboard('{Escape}')
    await waitFor(() => expect(bell).toHaveFocus())
  })

  it('shows a load-more button, surfaces load-more errors with retry, and appends older items', async () => {
    const user = userEvent.setup()
    const list = vi
      .fn()
      .mockResolvedValueOnce({
        data: [
          {
            id: '0195a000-0000-7000-8000-000000000021',
            kind: 'mention',
            resourceId: '0195a000-0000-7000-8000-000000000022',
            createdAt: '2026-11-12T09:00:00Z',
            readAt: null,
          },
        ],
        has_more: true,
        next_cursor: 'page-2',
      })
      .mockRejectedValueOnce(new Error('transient'))
      .mockResolvedValueOnce({
        data: [
          {
            id: '0195a000-0000-7000-8000-000000000023',
            kind: 'document',
            resourceId: '0195a000-0000-7000-8000-000000000024',
            createdAt: '2026-11-11T09:00:00Z',
            readAt: null,
          },
        ],
        has_more: false,
        next_cursor: null,
      })
    const source = new NotificationFeed(list)
    render(<NotificationCenter source={source} />)
    await waitFor(() => expect(source.getSnapshot().unread).toBe(1))
    await user.click(screen.getByRole('button', { name: /Notifications, 1/u }))
    const loadMoreBtn = await screen.findByTestId('notifications-load-more')
    await user.click(loadMoreBtn)
    expect(
      await screen.findByText(/Impossible de charger les notifications plus anciennes/i)
    ).toBeVisible()
    await user.click(screen.getByTestId('notifications-load-more'))
    await waitFor(() => expect(source.getSnapshot().items).toHaveLength(2))
    expect(screen.queryByTestId('notifications-load-more')).toBeNull()
    expect(screen.queryByText(/Impossible de charger les notifications plus anciennes/i)).toBeNull()
  })
})
