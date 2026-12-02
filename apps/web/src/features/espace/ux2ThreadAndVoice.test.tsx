import { createRef } from 'react'
import { render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import '../../i18n'
import type { Workspace } from '../workspace/workspace'
import type { DraftChannel } from './draftChannel'
import { EMPTY_DRAFT } from './EspaceDraftProvider'
import { EspaceThreadPane } from './EspaceThreadPane'
import type { EspaceStoreLike } from './liveViewModel'
import type { MessageView } from './matrix/timeline'
import { SimpleMessagingSidebar } from './SimpleMessagingSidebar'
import { deriveThreadTitle } from './threadTitle'

describe('UX-2 titled threads & pre-join voice occupancy', () => {
  it('derives concise thread titles when plaintext is permitted and falls back on confidential rooms', () => {
    expect(deriveThreadTitle('# Release 0.68 Checklist\n1. Verify migrations', 'Fil', true)).toBe(
      'Release 0.68 Checklist'
    )
    expect(deriveThreadTitle('**Incident Postmortem**\nDetails', 'Fil', true)).toBe(
      'Incident Postmortem'
    )
    expect(deriveThreadTitle('# Confidential Subject', 'Fil de discussion', false)).toBe(
      'Fil de discussion'
    )

    const draft: DraftChannel = {
      subscribe: () => () => undefined,
      read: () => EMPTY_DRAFT,
      update: () => undefined,
      command: () => true,
    }
    const rootMsg: MessageView = {
      key: '$root',
      eventId: '$root',
      sender: '@alice:kodera.test',
      senderName: 'Alice',
      body: '# Design System Token Audit\nChecking spacing scale.',
      ts: 1000,
      delivery: 'sent',
      redacted: false,
      edited: false,
      replyTo: null,
      reactions: [],
      attachments: [],
    }

    const store = {
      getRoomBoundary: () => 'ordinary',
      isOnline: () => false,
    } as unknown as EspaceStoreLike

    render(
      <EspaceThreadPane
        activeStore={store}
        activeRoomId="!room:kodera.test"
        directRoomId={null}
        activeChannelName="design"
        threadRootMessage={rootMsg}
        activeThreadReplies={[]}
        openThreadRootId={null}
        draft={draft}
        draftGeneration={0}
        viewerId="@me:kodera.test"
        isArchivedChannel={false}
        canWrite={false}
        canReact={false}
        simulation={false}
        demoPresenceLabel=""
        navigationUnsettled={false}
        threadInputId="thread-input"
        demoGuidanceId="guidance"
        mentionCandidates={[]}
        mentionMembers={[]}
        resolveMember={(id) => ({
          userId: id,
          name: 'Alice',
          role: 'member',
          presence: 'offline',
        })}
        onMention={undefined}
        onLoadMembers={() => undefined}
        onClose={() => undefined}
        returnFocusTo={createRef()}
        rowActions={{} as never}
      />
    )

    const aside = screen.getByRole('complementary', { name: /Fil de discussion|Thread/i })
    expect(aside).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: /Fil de discussion|Thread/i })).toBeInTheDocument()
    expect(screen.getByTestId('thread-derived-title')).toHaveTextContent(
      'Design System Token Audit'
    )
  })

  it.each([false, true])('gates pre-join voice occupancy when confidential=%s', (confidential) => {
    const workspace: Workspace = {
      id: 'ws-1',
      organisation_id: 'org-1',
      display_name: 'Kodera Crew',
      logo_url: null,
      arrivals_channel_id: null,
      allow_member_invites: true,
      uncategorised_channels: [],
      categories: [
        {
          id: 'cat-1',
          name: 'Voice',
          position: 0,
          channels: [
            {
              id: 'voice-lounge',
              kind: 'audio',
              name: 'Daily Standup',
              template_key: null,
              topic: '',
              lifecycle: 'active',
              is_confidential: confidential,
              room_state: 'ready',
            },
          ],
        },
      ],
    } as unknown as Workspace

    const snapshot = {
      status: 'live' as const,
      invites: [],
      channels: new Map([
        ['voice-lounge', { state: 'resolved' as const, roomId: '!voice:kodera.test' }],
      ]),
      rooms: [
        {
          roomId: '!voice:kodera.test',
          name: 'Daily Standup',
          alias: null,
          kind: 'audio' as const,
          unread: 0,
          mentions: 0,
          names: {
            '@miguel:kodera.test': 'Miguel',
            '@lours:kodera.test': 'Lours',
          },
          occupancy: {
            participants: ['@miguel:kodera.test', '@lours:kodera.test'],
            screenShare: [],
          },
        },
      ],
    }

    const store: EspaceStoreLike = {
      subscribe: () => () => undefined,
      getSnapshot: () => snapshot,
      getTimeline: () => [],
      getDirects: () => [],
      getRoomBoundary: () => (confidential ? 'confidential-unavailable' : 'ordinary'),
    } as unknown as EspaceStoreLike

    const { container } = render(
      <SimpleMessagingSidebar
        store={store}
        workspace={workspace}
        org="kodera"
        organisationName="Kodera"
        narrow={false}
        simulation={false}
        headingId="sidebar-heading"
        width={280}
        uiMode="messages"
        onChangeUiMode={vi.fn()}
        activeChannelId={undefined}
        activeDirectRoomId={null}
        favoriteChannels={new Set()}
        proximityChannelIds={undefined}
        documents={[]}
        searchEntries={[]}
        mentionCandidates={[]}
        insertRef={createRef()}
        organisationActionSlot={undefined}
        sidebarActionSlot={undefined}
        sidebarFooterSlot={undefined}
        onChooseFromSearch={() => null}
        onOpenDocument={undefined}
        onSelectTextChannel={vi.fn()}
        onSelectDirect={vi.fn()}
        onStartQuickCall={vi.fn()}
      />
    )

    if (confidential) {
      expect(screen.queryByTestId('simple-feed-voice-occupancy-channel:voice-lounge')).toBeNull()
      expect(screen.queryByText(/Miguel|Lours/i)).toBeNull()
      expect(container.querySelector('.ring-c-ok')).toBeNull()
    } else {
      expect(
        screen.getByTestId('simple-feed-voice-occupancy-channel:voice-lounge')
      ).toBeInTheDocument()
      expect(screen.getByText(/Miguel, Lours/i)).toBeInTheDocument()
      expect(container.querySelector('.ring-c-ok')).toBeInTheDocument()
    }
  })
})
