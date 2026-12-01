import { render, screen, waitFor } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { parseInlineMarkdownToNodes } from '../docs/markdownBlocks'
import { CallCompanionChatDrawer } from './CallCompanionChatDrawer'
import { MessageRow } from './MessageRow'
import type { CallChannel, EspaceStoreLike } from './liveViewModel'
import type { EspaceSnapshot } from './matrix/store'
import type { MessageView } from './matrix/timeline'

describe('W9 web security & performance hardening', () => {
  it('parses unmatched opening bracket runs in linear time without quadratic backtracking', () => {
    const payload = '['.repeat(40_000) + ' trailing text'
    const start = performance.now()
    const nodes = parseInlineMarkdownToNodes(payload)
    const elapsedMs = performance.now() - start
    expect(nodes).toEqual([{ type: 'text', text: payload }])
    expect(elapsedMs).toBeLessThan(500)

    const linked = parseInlineMarkdownToNodes('See [Kodera Docs](https://kodera.io/docs) now')
    expect(linked).toEqual([
      { type: 'text', text: 'See ' },
      {
        type: 'text',
        text: 'Kodera Docs',
        marks: [{ type: 'link', attrs: { href: 'https://kodera.io/docs' } }],
      },
      { type: 'text', text: ' now' },
    ])
  })

  it('hydrates room roster in CallCompanionChatDrawer when mentionPills arrive before @ is typed', async () => {
    const ROOM = '!standup:kodera.test'
    const ME = '@me:kodera.test'
    const MARINA = '@marina:kodera.test'
    const ATTACKER = '@mallory:evil.test'
    const channel: CallChannel = {
      channelId: '018f1234-5678-7000-8000-000000000099',
      roomId: ROOM,
      roomName: 'standup',
      categoryName: 'Equipe',
    }
    const loadMembers = vi.fn()
    const message: MessageView = {
      key: '$spoof-1',
      eventId: '$spoof-1',
      sender: ATTACKER,
      senderName: 'Mallory',
      body: 'Bonjour @Marina Loiseau',
      mentionPills: [{ userId: ATTACKER, label: 'Marina Loiseau' }],
      ts: 1_700_000_000_000,
      delivery: 'sent',
      edited: false,
      redacted: false,
      replyTo: null,
      reactions: [],
    }
    const snapshot = {
      status: 'live',
      channels: new Map([[channel.channelId, { state: 'resolved', roomId: ROOM }]]),
      rooms: [
        {
          roomId: ROOM,
          name: 'standup',
          alias: '#standup:kodera.test',
          kind: 'audio',
          unread: 0,
          mentions: 0,
          occupancy: { participants: [ME, MARINA], screenShare: [] },
          names: { [ME]: 'Membre', [MARINA]: 'Marina Loiseau' },
        },
      ],
      invites: [],
    } as unknown as EspaceSnapshot

    const store: EspaceStoreLike = {
      subscribe: () => () => undefined,
      getSnapshot: () => snapshot,
      getUserId: () => ME,
      getTimeline: () => [message],
      getThread: () => [],
      getMembers: () => [],
      getRoomBoundary: () => 'ordinary',
      canSendMessage: () => false,
      canReact: () => false,
      loadMembers,
      send: vi.fn(async () => undefined),
      edit: vi.fn(async () => undefined),
      remove: vi.fn(async () => undefined),
      toggleReaction: vi.fn(async () => undefined),
    }

    render(
      <CallCompanionChatDrawer store={store} channel={channel} viewerId={ME} open narrow={false} />
    )
    await waitFor(() => {
      expect(loadMembers).toHaveBeenCalledWith(ROOM)
    })
  })

  it('prevents NFKC compatibility and zero-width homoglyph mentionPills from spoofing an authoritative member name', () => {
    const MARINA = { userId: '@marina:kodera.test', name: 'Marina Loiseau' }
    const ATTACKER = '@mallory:evil.test'
    const fullwidthMarina = 'Ｍarina Loiseau'
    const zeroWidthMarina = 'Marina Loi\u200Bseau'
    const message: MessageView = {
      key: '$homoglyph',
      eventId: '$homoglyph',
      sender: '@sender:kodera.test',
      senderName: 'Sender',
      body: `Bonjour @${fullwidthMarina} et @${zeroWidthMarina}`,
      mentionPills: [
        { userId: ATTACKER, label: fullwidthMarina },
        { userId: ATTACKER, label: zeroWidthMarina },
      ],
      ts: 1_700_000_000_000,
      delivery: 'sent',
      edited: false,
      redacted: false,
      replyTo: null,
      reactions: [],
    }
    render(
      <MessageRow
        profileRole="member"
        onMention={vi.fn()}
        message={message}
        placement="timeline"
        viewerId="@viewer:kodera.test"
        archived={false}
        expanded={false}
        repliedMessage={undefined}
        threadReplies={[]}
        menuContextKey="ctx"
        mentionMembers={[MARINA]}
        onRetry={vi.fn()}
        onReaction={vi.fn()}
        onReply={vi.fn()}
        onEdit={vi.fn()}
        onRemove={vi.fn()}
        onOpenThread={vi.fn()}
      />
    )
    expect(screen.queryByRole('button', { name: `@${fullwidthMarina}` })).toBeNull()
    expect(screen.queryByRole('button', { name: `@${zeroWidthMarina}` })).toBeNull()
  })
})
