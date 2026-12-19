import { createRef, useState } from 'react'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import '../../i18n'
import { defaultDocumentCommentsStore } from '../docs/documentCommentsStore'
import type { EspaceStoreLike } from '../espace/liveViewModel'
import type { RoomSummary } from '../espace/matrix/store'
import type { MessageView } from '../espace/matrix/timeline'
import { NotificationFeed } from './notificationFeed'
import { RemindersStore } from './remindersStore'
import { UnifiedInboxModal } from './UnifiedInboxModal'
import { buildUnifiedInboxItems, isUnifiedInboxShortcut } from './unifiedInboxModel'
import { getUnifiedInboxCopy } from './unifiedInboxMessages'

afterEach(() => {
  defaultDocumentCommentsStore.reset()
  window.localStorage.clear()
})

function makeMessage(
  partial: Partial<MessageView> & { eventId: string; body: string }
): MessageView {
  return {
    key: partial.eventId,
    eventId: partial.eventId,
    sender: partial.sender ?? '@alice:kodera.test',
    senderName: partial.senderName ?? 'Alice',
    body: partial.body,
    ts: partial.ts ?? 1_700_000_000_000,
    delivery: 'sent',
    redacted: false,
    edited: false,
    ...(partial.mentionsMe ? { mentionsMe: true } : {}),
    replyTo: null,
    reactions: [],
    attachments: [],
  }
}

describe('UnifiedInboxModal & Cmd+I shortcut', () => {
  it('triggers on Mod+I outside editable inputs and Mod+Shift+I everywhere', () => {
    const div = document.createElement('div')
    const textarea = document.createElement('textarea')
    const rich = document.createElement('div')
    rich.setAttribute('contenteditable', 'true')
    const richSpan = document.createElement('span')
    rich.appendChild(richSpan)

    expect(
      isUnifiedInboxShortcut(
        { key: 'i', metaKey: true, ctrlKey: false, altKey: false, shiftKey: false, target: div },
        true
      )
    ).toBe(true)

    // Inside textarea or contenteditable, Mod+I stays Italic unless Shift is held.
    expect(
      isUnifiedInboxShortcut(
        {
          key: 'i',
          metaKey: true,
          ctrlKey: false,
          altKey: false,
          shiftKey: false,
          target: textarea,
        },
        true
      )
    ).toBe(false)
    expect(
      isUnifiedInboxShortcut(
        {
          key: 'i',
          metaKey: true,
          ctrlKey: false,
          altKey: false,
          shiftKey: false,
          target: richSpan,
        },
        true
      )
    ).toBe(false)
    expect(
      isUnifiedInboxShortcut(
        {
          key: 'I',
          metaKey: true,
          ctrlKey: false,
          altKey: false,
          shiftKey: true,
          target: richSpan,
        },
        true
      )
    ).toBe(true)
  })

  it('aggregates mentions, followed thread replies, reminders, and Docs comments while masking confidential previews', async () => {
    const user = userEvent.setup()
    const openRoom = vi.fn()
    const openDoc = vi.fn()
    const reminders = new RemindersStore()
    defaultDocumentCommentsStore.setComments('doc-1', 'Architecture ADR', [
      {
        id: 'c-1',
        authorId: '@miguel:kodera.test',
        authorName: 'Miguel',
        createdAtLabel: '10:00',
        body: 'Verify signature bounds.',
        quote: 'HMAC-SHA256',
        resolved: false,
      },
    ])

    const rooms: RoomSummary[] = [
      {
        roomId: '!eng:kodera.test',
        name: 'engineering',
        alias: null,
        kind: 'text',
        unread: 3,
        mentions: 1,
        occupancy: null,
      },
      {
        roomId: '!sec:kodera.test',
        name: 'vault-ops',
        alias: null,
        kind: 'text',
        unread: 1,
        mentions: 1,
        occupancy: null,
      },
    ]

    const timelines: Record<string, MessageView[]> = {
      '!eng:kodera.test': [
        makeMessage({
          eventId: '$root-1',
          sender: '@me:kodera.test',
          senderName: 'Me',
          body: '# API v2 Rollout\nReady for staging check.',
          ts: 1000,
        }),
        makeMessage({
          eventId: '$mention-1',
          sender: '@david:kodera.test',
          senderName: 'David',
          body: 'Hey @me please review the release checklist',
          mentionsMe: true,
          ts: 3000,
        }),
      ],
      '!sec:kodera.test': [
        makeMessage({
          eventId: '$secret-1',
          sender: '@lours:kodera.test',
          senderName: 'Lours',
          body: 'TOP SECRET KEY ROTATION',
          mentionsMe: true,
          ts: 4000,
        }),
      ],
    }

    const threads: Record<string, MessageView[]> = {
      '!eng:kodera.test:$root-1': [
        makeMessage({
          eventId: '$reply-1',
          sender: '@claire:kodera.test',
          senderName: 'Claire',
          body: 'Can confirm database migrations passed.',
          ts: 2000,
        }),
      ],
    }

    const snapshot = {
      status: 'live' as const,
      rooms,
      invites: [],
      channels: new Map(),
    }

    const store: EspaceStoreLike = {
      subscribe: () => () => undefined,
      getSnapshot: () => snapshot,
      getTimeline: (roomId: string) => timelines[roomId] ?? [],
      getThread: (roomId: string, rootEventId: string) => threads[`${roomId}:${rootEventId}`] ?? [],
      getRoomBoundary: (roomId: string) =>
        roomId === '!sec:kodera.test' ? 'confidential-unavailable' : 'ordinary',
    } as unknown as EspaceStoreLike

    const feed = new NotificationFeed(
      () => Promise.resolve({ data: [] }),
      () => Promise.resolve()
    )

    render(
      <UnifiedInboxModal
        open
        onOpenChange={() => undefined}
        source={feed}
        remindersStore={reminders}
        store={store}
        viewerId="@me:kodera.test"
        onOpenRoom={openRoom}
        onOpenDocumentId={openDoc}
      />
    )

    const modal = screen.getByTestId('unified-inbox-modal')
    expect(within(modal).getByText(/Hey @me please review/i)).toBeInTheDocument()
    expect(within(modal).queryByText(/TOP SECRET KEY ROTATION/i)).toBeNull()
    expect(within(modal).getByText(/aperçu masqué|preview hidden/i)).toBeInTheDocument()

    // Filter to Threads and click the followed thread reply
    await user.click(within(modal).getByTestId('unified-inbox-tab-threads'))
    expect(within(modal).getByText(/API v2 Rollout · #engineering/i)).toBeInTheDocument()
    await user.click(within(modal).getByRole('button', { name: /API v2 Rollout/i }))
    expect(openRoom).toHaveBeenCalledWith('!eng:kodera.test', '$root-1')

    // Filter to Docs and jump to the anchored comment's document
    await user.click(within(modal).getByTestId('unified-inbox-tab-docs'))
    await user.click(within(modal).getByRole('button', { name: /Architecture ADR/i }))
    expect(openDoc).toHaveBeenCalledWith('doc-1')

    // Create and complete a reminder
    await user.click(within(modal).getByTestId('unified-inbox-tab-reminders'))
    await user.type(
      within(modal).getByTestId('unified-inbox-reminder-input'),
      'Check staging telemetry'
    )
    await user.click(within(modal).getByRole('button', { name: /Ajouter|Add/i }))
    expect(within(modal).getByText('Check staging telemetry')).toBeInTheDocument()
    await user.click(within(modal).getByRole('button', { name: /Terminer|Complete/i }))
    expect(within(modal).queryByText('Check staging telemetry')).toBeNull()
  })
})

it.each([
  { boundary: 'confidential-unlocked', flags: { isConfidential: true }, encrypted: false },
  { boundary: 'ordinary', flags: { isConfidential: true }, encrypted: false },
  { boundary: 'ordinary', flags: {}, encrypted: true },
  { boundary: 'confidential-unlocked', flags: {}, encrypted: false },
  { boundary: 'ordinary', flags: {}, encrypted: false },
])(
  'never previews confidential mentions or followed threads: %j',
  ({ boundary, flags, encrypted }) => {
    const root = makeMessage({
      eventId: '$root',
      sender: 'me',
      body: 'SECRET THREAD TITLE',
      mentionsMe: true,
    })
    const getTimeline = vi.fn(() => [root])
    const getThread = vi.fn(() => [
      makeMessage({ eventId: '$reply', sender: 'peer', body: 'SECRET THREAD BODY' }),
    ])
    const snapshot = {
      status: 'live',
      channels: new Map(),
      invites: [],
      rooms: [
        {
          roomId: '!secret',
          name: 'Protected',
          kind: 'text',
          alias: null,
          unread: 1,
          mentions: 1,
          occupancy: null,
          encrypted,
        },
      ],
    }
    const store = {
      subscribe: () => () => undefined,
      getSnapshot: () => snapshot,
      getTimeline,
      getThread,
      getRoomBoundary: () => boundary,
      getUnlockedEncryptedRoomSearchAuthority: () => ({ unlocked: true, epoch: 1 }),
    } as unknown as EspaceStoreLike
    render(
      <UnifiedInboxModal
        open
        onOpenChange={() => undefined}
        store={store}
        viewerId="me"
        channelsByRoomId={new Map([['!secret', flags]])}
      />
    )
    expect(screen.queryByText(/SECRET THREAD/)).toBeNull()
    expect(screen.getByText(/aperçu masqué|preview hidden/i)).toBeInTheDocument()
    expect(getTimeline).not.toHaveBeenCalled()
    expect(getThread).not.toHaveBeenCalled()
  }
)

it('filters comment scope and protection, uses stable timestamps, and marks only peers unread', () => {
  const comment = {
    id: 'c',
    authorId: 'me',
    authorName: 'Me',
    body: 'Review',
    createdAtLabel: '',
    resolved: false,
  }
  const entry = { orgSlug: 'org-a', documentId: 'doc-a', documentTitle: 'A', comment }
  const snapshot = {
    channels: new Map([['secret-channel', { state: 'resolved', roomId: '!secret' }]]),
    rooms: [],
  }
  const store = {
    getSnapshot: () => snapshot,
    getRoomBoundary: () => 'confidential-unavailable',
  } as unknown as EspaceStoreLike
  const items = buildUnifiedInboxItems({
    orgSlug: 'org-a',
    viewerId: 'me',
    store,
    channelsById: new Map([['flagged-channel', { isConfidential: true }]]),
    documents: [{ id: 'protected-doc', channelId: 'secret-channel' }],
    notifications: [],
    reminders: [],
    copy: getUnifiedInboxCopy('en'),
    notificationLabelOf: (kind) => kind,
    invites: [{ roomId: '!invite', name: 'Invitation', inviter: 'Peer', direct: false }],
    docComments: [
      entry,
      {
        ...entry,
        documentId: 'peer-doc',
        comment: { ...comment, authorId: 'peer', createdAtMs: 42 },
      },
      { ...entry, orgSlug: 'org-b', documentId: 'foreign-doc' },
      { ...entry, documentId: 'channel:protected-doc' },
      { ...entry, documentId: 'flagged-doc', channelId: 'flagged-channel' },
      { ...entry, documentId: 'secret-doc', channelId: 'secret-channel' },
    ],
  })
  expect(items.filter((item) => item.category === 'docs').map((item) => item.documentId)).toEqual([
    'peer-doc',
    'doc-a',
  ])
  expect(items.find((item) => item.documentId === 'peer-doc')).toMatchObject({
    unread: true,
    timestampMs: 42,
  })
  expect(items.find((item) => item.documentId === 'doc-a')).toMatchObject({
    unread: false,
    timestampMs: 0,
  })
  expect(items.find((item) => item.id === 'invite:!invite')).toMatchObject({
    category: 'mentions',
    timestampMs: 0,
  })
})

it('supports roving tab navigation and restores the exact opener on Escape and Close', async () => {
  const user = userEvent.setup()
  const opener = createRef<HTMLButtonElement>()
  function Harness() {
    const [open, setOpen] = useState(false)
    return (
      <>
        <button ref={opener} onClick={() => setOpen(true)}>
          Inbox opener
        </button>
        <UnifiedInboxModal open={open} onOpenChange={setOpen} returnFocusTo={opener} />
      </>
    )
  }
  render(<Harness />)
  await user.click(screen.getByRole('button', { name: 'Inbox opener' }))
  const all = screen.getByTestId('unified-inbox-tab-all')
  all.focus()
  await user.keyboard('{ArrowRight}')
  const mentions = screen.getByTestId('unified-inbox-tab-mentions')
  expect(mentions).toHaveFocus()
  expect(mentions).toHaveAttribute('aria-selected', 'true')
  expect(all).toHaveAttribute('tabindex', '-1')
  expect(screen.getByRole('tabpanel')).toHaveAttribute('aria-labelledby', mentions.id)
  expect(mentions).toHaveAttribute('aria-controls', screen.getByRole('tabpanel').id)
  await user.keyboard('{End}')
  expect(screen.getByTestId('unified-inbox-tab-docs')).toHaveFocus()
  await user.keyboard('{ArrowRight}')
  expect(all).toHaveFocus()
  await user.keyboard('{ArrowLeft}')
  expect(screen.getByTestId('unified-inbox-tab-docs')).toHaveFocus()
  await user.keyboard('{Home}{Escape}')
  expect(opener.current).toHaveFocus()
  await user.click(opener.current!)
  await user.click(screen.getByRole('button', { name: /Fermer|Close/ }))
  expect(opener.current).toHaveFocus()
})

it.each(['', 'true', 'plaintext-only'])(
  'preserves italic inside contenteditable="%s" and offers platform fallbacks',
  (attribute) => {
    const editable = document.createElement('div')
    editable.setAttribute('contenteditable', attribute)
    const child = document.createElement('span')
    editable.appendChild(child)
    const event = {
      key: 'i',
      ctrlKey: true,
      metaKey: false,
      shiftKey: false,
      altKey: false,
      target: child,
    }
    expect(isUnifiedInboxShortcut(event, false)).toBe(false)
    expect(isUnifiedInboxShortcut({ ...event, shiftKey: true }, false)).toBe(true)
    expect(isUnifiedInboxShortcut({ ...event, altKey: true }, false)).toBe(true)
    expect(isUnifiedInboxShortcut({ ...event, altKey: true, isComposing: true }, false)).toBe(false)
    editable.setAttribute('contenteditable', 'false')
    expect(isUnifiedInboxShortcut(event, false)).toBe(true)
    Object.defineProperty(child, 'isContentEditable', { value: true })
    expect(isUnifiedInboxShortcut(event, false)).toBe(false)
  }
)

it('categorizes all five Core notification kinds with distinct categories and badges', () => {
  const copy = getUnifiedInboxCopy('en')
  const items = buildUnifiedInboxItems({
    reminders: [],
    docComments: [],
    notifications: [
      {
        id: '0190a1b2-0000-7000-8000-000000000010',
        kind: 'reminder',
        resourceId: '0190a1b2-0000-7000-8000-000000000011',
        createdAt: '2026-12-19T09:00:00Z',
        readAt: null,
      },
      {
        id: '0190a1b2-0000-7000-8000-000000000012',
        kind: 'invitation',
        resourceId: '0190a1b2-0000-7000-8000-000000000013',
        createdAt: '2026-12-19T09:05:00Z',
        readAt: null,
      },
      {
        id: '0190a1b2-0000-7000-8000-000000000014',
        kind: 'mention',
        resourceId: '0190a1b2-0000-7000-8000-000000000015',
        createdAt: '2026-12-19T09:10:00Z',
        readAt: null,
      },
      {
        id: '0190a1b2-0000-7000-8000-000000000016',
        kind: 'moderation',
        resourceId: '0190a1b2-0000-7000-8000-000000000017',
        createdAt: '2026-12-19T09:15:00Z',
        readAt: null,
      },
      {
        id: '0190a1b2-0000-7000-8000-000000000018',
        kind: 'document',
        resourceId: '0190a1b2-0000-7000-8000-000000000019',
        createdAt: '2026-12-19T09:20:00Z',
        readAt: null,
      },
    ],
    notificationLabelOf: (kind) =>
      ({
        mention: 'Someone mentioned you',
        invitation: 'You received an invitation',
        moderation: 'A moderation decision concerns you',
        document: 'A document was shared with you',
        reminder: 'A reminder is due',
      })[kind],
    copy,
  })
  expect(
    items.find((entry) => entry.id === 'notification:0190a1b2-0000-7000-8000-000000000010')
  ).toMatchObject({
    category: 'reminders',
    badge: copy.badges.reminder,
    title: 'A reminder is due',
    unread: true,
  })
  expect(
    items.find((entry) => entry.id === 'notification:0190a1b2-0000-7000-8000-000000000012')
  ).toMatchObject({
    category: 'mentions',
    badge: copy.badges.invitation,
    title: 'You received an invitation',
    unread: true,
  })
  expect(
    items.find((entry) => entry.id === 'notification:0190a1b2-0000-7000-8000-000000000014')
  ).toMatchObject({
    category: 'mentions',
    badge: copy.badges.mention,
    title: 'Someone mentioned you',
    unread: true,
  })
  expect(
    items.find((entry) => entry.id === 'notification:0190a1b2-0000-7000-8000-000000000016')
  ).toMatchObject({
    category: 'mentions',
    badge: copy.badges.moderation,
    title: 'A moderation decision concerns you',
    unread: true,
  })
  expect(
    items.find((entry) => entry.id === 'notification:0190a1b2-0000-7000-8000-000000000018')
  ).toMatchObject({
    category: 'docs',
    badge: copy.badges.docs,
    title: 'A document was shared with you',
    unread: true,
  })
})

it('deduplicates Core reminder notifications against active reminders with the same resourceId', () => {
  const copy = getUnifiedInboxCopy('en')
  const items = buildUnifiedInboxItems({
    reminders: [
      {
        id: '0190a1b2-0000-7000-8000-0000000000aa',
        title: 'Follow up with legal',
        dueAt: '2026-12-19T09:00:00Z',
        createdAt: '2026-12-19T08:00:00Z',
        completedAt: null,
        channelLabel: 'general',
      },
      {
        id: '0190a1b2-0000-7000-8000-0000000000bb',
        title: 'Already completed reminder',
        dueAt: '2026-12-19T07:00:00Z',
        createdAt: '2026-12-19T06:00:00Z',
        completedAt: '2026-12-19T07:05:00Z',
        channelLabel: 'general',
      },
    ],
    docComments: [],
    notifications: [
      {
        id: '0190a1b2-0000-7000-8000-0000000000c1',
        kind: 'reminder',
        resourceId: '0190a1b2-0000-7000-8000-0000000000aa',
        createdAt: '2026-12-19T09:00:00Z',
        readAt: null,
      },
      {
        id: '0190a1b2-0000-7000-8000-0000000000c2',
        kind: 'reminder',
        resourceId: '0190a1b2-0000-7000-8000-0000000000bb',
        createdAt: '2026-12-19T09:05:00Z',
        readAt: null,
      },
    ],
    notificationLabelOf: () => 'A reminder is due',
    copy,
  })
  const reminderItems = items.filter((entry) => entry.category === 'reminders')
  expect(reminderItems.map((entry) => entry.id)).toEqual([
    'notification:0190a1b2-0000-7000-8000-0000000000c2',
    'reminder:0190a1b2-0000-7000-8000-0000000000aa',
  ])
})

it('marks a Core reminder notification read and focuses the reminders tab without closing', async () => {
  const user = userEvent.setup()
  const onOpenChange = vi.fn()
  const onOpenNotification = vi.fn()
  const markRead = vi.fn(() => Promise.resolve())
  const reminderNotification = {
    id: '0190a1b2-0000-7000-8000-0000000000d1',
    kind: 'reminder',
    resourceId: '0190a1b2-0000-7000-8000-0000000000d2',
    createdAt: '2026-12-19T09:30:00Z',
    readAt: null,
  }
  const source = new NotificationFeed(
    () => Promise.resolve({ data: [reminderNotification] }),
    markRead
  )
  await source.refresh()
  render(
    <UnifiedInboxModal
      open
      onOpenChange={onOpenChange}
      source={source}
      onOpenNotification={onOpenNotification}
    />
  )
  const item = await screen.findByRole('button', { name: /Un rappel est arrivé à échéance/u })
  await user.click(item)
  expect(markRead).toHaveBeenCalledWith([reminderNotification.id])
  expect(onOpenChange).not.toHaveBeenCalledWith(false)
  expect(onOpenNotification).not.toHaveBeenCalled()
  expect(screen.getByTestId('unified-inbox-tab-reminders')).toHaveAttribute('aria-selected', 'true')
})
