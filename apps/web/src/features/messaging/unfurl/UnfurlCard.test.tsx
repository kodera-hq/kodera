import { render, screen, within } from '@testing-library/react'
import { createRef } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import i18n from '../../../i18n'
import type { DraftChannel } from '../../espace/draftChannel'
import { EspaceThreadPane } from '../../espace/EspaceThreadPane'
import type { EspaceStoreLike } from '../../espace/liveViewModel'
import type { MessageView } from '../../espace/matrix/timeline'
import { MessageRow } from '../../espace/MessageRow'
import type { MemberProfile } from '../../profile/UserProfilePopover'
import { MessagingOrganisation } from '../organisationContext'
import { UnfurlCache, unfurlCache } from './unfurlCache'
import { UnfurlCard } from './UnfurlCard'

const ORG = 'org-1'

function cacheAnswering(answer: (url: string) => Record<string, unknown>) {
  const fetch = vi.fn(async (_organisationId: string, url: string) => answer(url))
  const cache = new UnfurlCache(fetch)
  const request = vi.spyOn(cache, 'request')
  return { cache, fetch, request }
}

function card(body: string, cache: UnfurlCache, plaintextPermitted?: boolean) {
  return render(
    <MessagingOrganisation.Provider value={ORG}>
      <UnfurlCard
        body={body}
        cache={cache}
        {...(plaintextPermitted === undefined ? {} : { plaintextPermitted })}
      />
    </MessagingOrganisation.Provider>
  )
}

afterEach(async () => {
  await i18n.changeLanguage('fr')
})

describe('a developer link preview', () => {
  it('draws a pull request as a structured card with its repository, reference, kind and state', async () => {
    await i18n.changeLanguage('en')
    const { cache } = cacheAnswering((url) => ({
      url,
      canonicalUrl: url,
      title: 'Coexistence bridge',
      description: 'State: Merged · Labels: ee',
      siteName: 'GitHub',
    }))
    const { container } = card('Revue : https://github.com/kodera-hq/kodera/pull/42', cache)

    const link = await screen.findByTestId('unfurl-developer-card')
    expect(link).toHaveAttribute('data-provider', 'github')
    expect(link).toHaveAttribute('href', 'https://github.com/kodera-hq/kodera/pull/42')
    expect(link).toHaveAttribute('target', '_blank')
    expect(link).toHaveAttribute('rel', 'noopener noreferrer')
    expect(link).toHaveAttribute('referrerpolicy', 'no-referrer')
    expect(link).toHaveAccessibleName('PR #42 in kodera-hq/kodera: Coexistence bridge (new tab)')
    const scoped = within(link)
    expect(scoped.getByText('GitHub')).toBeInTheDocument()
    expect(scoped.getByText('kodera-hq/kodera')).toBeInTheDocument()
    const reference = scoped.getByTestId('unfurl-developer-reference')
    expect(reference).toHaveTextContent('#42')
    // IBM Plex Mono stays at weight 500 or less.
    expect(reference).toHaveClass('font-mono', 'font-medium')
    expect(reference.className).not.toMatch(/font-(semibold|bold)/)
    expect(scoped.getByTestId('unfurl-developer-kind')).toHaveTextContent('PR')
    expect(scoped.getByTestId('unfurl-developer-state')).toHaveTextContent('Merged')
    expect(scoped.getByText('Coexistence bridge')).toBeInTheDocument()
    expect(scoped.getByText('State: Merged · Labels: ee')).toHaveClass('line-clamp-2')
    // The provider mark is drawn from the bundle: no image is asked of anyone.
    expect(scoped.getByTestId('unfurl-developer-glyph')).toHaveAttribute('aria-hidden', 'true')
    expect(container.querySelector('img')).toBeNull()
    expect(container.querySelector('[style]')).toBeNull()
  })

  it('draws GitLab merge requests, Linear issues and commits in French', async () => {
    await i18n.changeLanguage('fr')
    const answer = (url: string) => ({ url, title: 'Un titre', description: '' })
    const cases = [
      ['https://gitlab.com/group/project/-/merge_requests/45', 'gitlab', '!45', 'MR'],
      ['https://linear.app/kodera/issue/ENG-42/a-slug', 'linear', 'ENG-42', 'Ticket'],
      ['https://github.com/octo/repo/commit/a1b2c3d4e5f6', 'github', 'a1b2c3d', 'Commit'],
    ] as const
    for (const [href, provider, reference, kind] of cases) {
      const { cache } = cacheAnswering(answer)
      const { unmount } = card(href, cache)
      const link = await screen.findByTestId('unfurl-developer-card')
      expect(link).toHaveAttribute('data-provider', provider)
      expect(within(link).getByTestId('unfurl-developer-reference')).toHaveTextContent(reference)
      expect(within(link).getByTestId('unfurl-developer-kind')).toHaveTextContent(kind)
      // No state is stated, so none is drawn.
      expect(within(link).queryByTestId('unfurl-developer-state')).toBeNull()
      unmount()
    }
  })

  it('keeps an ordinary page as the plain text card', async () => {
    await i18n.changeLanguage('en')
    const { cache } = cacheAnswering((url) => ({
      url,
      title: 'Un article',
      description: 'Ce qu’il dit.',
      siteName: 'Exemple',
    }))
    card('Lire https://exemple.fr/article', cache)
    const link = await screen.findByRole('link', { name: 'Link preview: Un article (new tab)' })
    expect(link).toHaveAttribute('href', 'https://exemple.fr/article')
    expect(link).toHaveAttribute('referrerpolicy', 'no-referrer')
    expect(screen.queryByTestId('unfurl-developer-card')).toBeNull()
    expect(within(link).getByText('Exemple')).toBeInTheDocument()
  })

  it('draws a spoofed developer host as an ordinary card', async () => {
    const { cache } = cacheAnswering((url) => ({ url, title: 'Pas GitHub' }))
    card('https://github.com.evil.example/octo/repo/pull/1', cache)
    await screen.findByText('Pas GitHub')
    expect(screen.queryByTestId('unfurl-developer-card')).toBeNull()
  })
})

describe('a link preview in a room whose boundary refuses plaintext', () => {
  it('never reads the address nor asks Core, even for a developer link', async () => {
    const { cache, fetch, request } = cacheAnswering((url) => ({ url, title: 'Fuite' }))
    const { container } = card(
      'https://github.com/kodera-hq/kodera/pull/42 https://exemple.fr/secret',
      cache,
      false
    )
    await Promise.resolve()
    expect(request).not.toHaveBeenCalled()
    expect(fetch).not.toHaveBeenCalled()
    expect(container).toBeEmptyDOMElement()
  })

  it('draws nothing from a card already cached before the room turned confidential', async () => {
    const { cache, request } = cacheAnswering((url) => ({ url, title: 'Déjà là' }))
    const body = 'https://exemple.fr/deja'
    const { rerender, container } = card(body, cache)
    await screen.findByText('Déjà là')
    expect(request).toHaveBeenCalledTimes(1)
    rerender(
      <MessagingOrganisation.Provider value={ORG}>
        <UnfurlCard body={body} cache={cache} plaintextPermitted={false} />
      </MessagingOrganisation.Provider>
    )
    expect(container).toBeEmptyDOMElement()
    expect(request).toHaveBeenCalledTimes(1)
  })
})

describe('the message rows of a room whose boundary refuses plaintext', () => {
  const linkMessage: MessageView = {
    key: '$link',
    eventId: '$link',
    sender: '@bob:kodera.test',
    senderName: 'Bob',
    body: 'Voir https://github.com/kodera-hq/kodera/pull/42',
    ts: 1_700_000_000_000,
    delivery: 'sent',
    edited: false,
    redacted: false,
    replyTo: null,
    reactions: [],
  }
  const actions = {
    onRetry: vi.fn(),
    onReaction: vi.fn(),
    onReply: vi.fn(),
    onEdit: vi.fn(),
    onRemove: vi.fn(),
    onOpenThread: vi.fn(),
  }

  it('never asks Core for a timeline message preview', async () => {
    const request = vi.spyOn(unfurlCache, 'request').mockImplementation(() => undefined)
    try {
      const { rerender } = render(
        <MessagingOrganisation.Provider value={ORG}>
          <MessageRow
            profileRole="member"
            onMention={undefined}
            message={linkMessage}
            placement="timeline"
            viewerId="@viewer:kodera.test"
            archived={false}
            expanded={false}
            repliedMessage={undefined}
            threadReplies={[]}
            menuContextKey="ctx"
            plaintextPermitted={false}
            {...actions}
          />
        </MessagingOrganisation.Provider>
      )
      await Promise.resolve()
      expect(request).not.toHaveBeenCalled()
      // The same row in an ordinary room does ask: the gate, not the fixture, held it back.
      rerender(
        <MessagingOrganisation.Provider value={ORG}>
          <MessageRow
            profileRole="member"
            onMention={undefined}
            message={linkMessage}
            placement="timeline"
            viewerId="@viewer:kodera.test"
            archived={false}
            expanded={false}
            repliedMessage={undefined}
            threadReplies={[]}
            menuContextKey="ctx"
            plaintextPermitted
            {...actions}
          />
        </MessagingOrganisation.Provider>
      )
      expect(request).toHaveBeenCalledWith(ORG, 'https://github.com/kodera-hq/kodera/pull/42')
    } finally {
      request.mockRestore()
    }
  })

  it('never asks Core for a preview in the thread pane, parent or reply', async () => {
    const request = vi.spyOn(unfurlCache, 'request').mockImplementation(() => undefined)
    const reply: MessageView = {
      ...linkMessage,
      key: '$reply',
      eventId: '$reply',
      body: 'https://linear.app/kodera/issue/ENG-42',
    }
    const store = {
      getRoomBoundary: () => 'confidential-unavailable',
    } as unknown as EspaceStoreLike
    try {
      render(
        <MessagingOrganisation.Provider value={ORG}>
          <EspaceThreadPane
            activeStore={store}
            activeRoomId="!secret:kodera.test"
            directRoomId={null}
            activeChannelName="secret"
            threadRootMessage={linkMessage}
            activeThreadReplies={[reply]}
            openThreadRootId="$link"
            draft={{} as DraftChannel}
            draftGeneration={0}
            viewerId="@viewer:kodera.test"
            isArchivedChannel={false}
            canWrite={false}
            canReact={false}
            simulation={false}
            demoPresenceLabel=""
            navigationUnsettled={false}
            threadInputId="thread-input"
            demoGuidanceId="guidance"
            mentionCandidates={[]}
            mentionMembers={undefined}
            resolveMember={(userId) => ({ userId, name: 'Bob' }) as MemberProfile}
            onMention={undefined}
            onLoadMembers={vi.fn()}
            onClose={vi.fn()}
            returnFocusTo={createRef<HTMLElement>()}
            rowActions={actions}
          />
        </MessagingOrganisation.Provider>
      )
      expect(screen.getAllByRole('article')).toHaveLength(2)
      await Promise.resolve()
      expect(request).not.toHaveBeenCalled()
      expect(screen.queryByRole('link', { name: /new tab|nouvel onglet/ })).toBeNull()
    } finally {
      request.mockRestore()
    }
  })
})
