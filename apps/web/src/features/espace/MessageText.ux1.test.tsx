import { render, screen, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import i18n from '../../i18n'
import { MessagingOrganisation } from '../messaging/organisationContext'
import { firstLink, UnfurlCache } from '../messaging/unfurl/unfurlCache'
import { UnfurlCard } from '../messaging/unfurl/UnfurlCard'
import { ChannelStarters } from './ChannelStarters'
import { internalLink, isKoderaOriginHref } from './internalLinks'
import type { MessageView } from './matrix/timeline'
import { MessageRow } from './MessageRow'
import { handleSegments, internalLinksIn, MessageText } from './MessageText'

beforeEach(async () => {
  await i18n.changeLanguage('fr')
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('the @handles in a message', () => {
  it('cut out handles after a space or punctuation, nothing lost or added', () => {
    const text = 'Salut @alice, (cc @qa-bravo) et @zôÖma. Fin'
    const segments = handleSegments(text)
    expect(segments).toEqual([
      { text: 'Salut ' },
      { text: '@alice', handle: 'alice' },
      { text: ', (cc ' },
      { text: '@qa-bravo', handle: 'qa-bravo' },
      { text: ') et ' },
      { text: '@zôÖma', handle: 'zôÖma' },
      { text: '. Fin' },
    ])
    expect(segments.map((segment) => segment.text).join('')).toBe(text)
  })

  it('never read an address, a lone « @ » or a cut word as a handle', () => {
    for (const text of [
      'a@b.com',
      'écrire à user@example.com',
      'prenom.nom@acme.fr',
      '@alice@example.com',
      'chemin/@alice',
      '@ seul',
      '@-tiret',
      '@bob_ et @carol-',
    ]) {
      expect(handleSegments(text)).toEqual([{ text }])
    }
  })

  it('stays quick on a long run of « @ »', () => {
    const text = '@'.repeat(65_536)
    const started = performance.now()
    expect(handleSegments(text)).toEqual([{ text }])
    expect(performance.now() - started).toBeLessThan(200)
  })

  it('draws unknown handles as quiet pills, members as their own pill, and leaves addresses alone', () => {
    const { container } = render(
      <p>
        <MessageText
          body="Merci @alice et @Miguel, voir user@example.com et https://exemple.fr/@carol"
          members={[{ userId: '@miguel:kodera.test', name: 'Miguel' }]}
        />
      </p>
    )
    const handles = Array.from(container.querySelectorAll('[data-handle]'))
    expect(handles.map((el) => el.textContent)).toEqual(['@alice'])
    expect(handles[0]!.className).toMatch(/\bbg-c-sunken\b/u)
    expect(handles[0]!.tagName).toBe('SPAN')
    expect(
      Array.from(container.querySelectorAll('[data-mention]')).map((el) => el.textContent)
    ).toEqual(['@Miguel'])
    expect(container.querySelector('[data-mention] [data-handle]')).toBeNull()
    expect(screen.getByRole('link', { name: 'https://exemple.fr/@carol' })).toBeInTheDocument()
    // Nothing lost or added: the text reads as it was written, the new-tab note aside.
    expect(container.textContent).toContain(
      'Merci @alice et @Miguel, voir user@example.com et https://exemple.fr/@carol'
    )
  })

  it('never draws a handle inside inline code', () => {
    const { container } = render(<MessageText body="`@alice` puis @bob" />)
    expect(container.querySelector('code')?.textContent).toBe('@alice')
    expect(
      Array.from(container.querySelectorAll('[data-handle]')).map((el) => el.textContent)
    ).toEqual(['@bob'])
  })
})

describe('Kodera links in a message', () => {
  it('read the surface and name from the address alone, for registered Kodera routes only', () => {
    const own = window.location.origin
    expect(internalLink(`${own}/acme-sa/workspace?document=Roadmap-Q3`)).toEqual({
      href: `${own}/acme-sa/workspace?document=Roadmap-Q3`,
      surface: 'page',
      name: 'Roadmap Q3',
    })
    expect(internalLink('https://app.kodera.io/acme-sa/workspace/general')).toMatchObject({
      surface: 'channel',
      name: 'general',
    })
    expect(internalLink('https://community.kodera.io/booking/appel-demo')).toMatchObject({
      surface: 'booking',
      name: 'appel demo',
    })
    expect(
      internalLink('https://app.kodera.io/acme-sa/workspace/general?document=Roadmap-Q3')
    ).toMatchObject({
      surface: 'page',
      name: 'Roadmap Q3',
    })
    expect(internalLink(`${own}/booking/atelier-produit`)).toMatchObject({
      surface: 'booking',
      name: 'atelier produit',
    })
    expect(internalLink('/acme-sa/workspace/general')).toMatchObject({
      surface: 'channel',
      name: 'general',
    })
    expect(internalLink('/acme-sa/workspace?document=Notes-Sprint')).toMatchObject({
      surface: 'page',
      name: 'Notes Sprint',
    })
    expect(
      internalLink('https://app.kodera.io/acme-sa/workspace/general?document=\u202Esecret\u202C')
    ).toMatchObject({
      surface: 'page',
      name: 'secret',
    })
    for (const href of [
      'https://evil.test/acme-sa/workspace/x',
      'https://app.kodera.io.evil.test/acme-sa/workspace/x',
      'https://user:secret@app.kodera.io/acme-sa/workspace/x',
      'https://app.kodera.io/acme-sa/settings/x',
      'https://app.kodera.io/acme-sa/docs/x',
      'https://app.kodera.io/acme-sa/constructor/x',
      'https://app.kodera.io/constructor/workspace',
      'https://app.kodera.io/bad_slug/workspace/general',
      'https://app.kodera.io/acme/workspace/general',
      'https://app.kodera.io/acme-sa/workspace/__proto__',
      'https://app.kodera.io/acme-sa/workspace/general?document=__proto__',
      'https://app.kodera.io/acme-sa/workspace/general?document=',
      'https://app.kodera.io/booking/toString',
      'https://app.kodera.io/booking/appel%20d%C3%A9mo',
      'https://app.kodera.io/booking/ab',
      'https://app.kodera.io/acme-sa/workspace/general/extra',
      'https://app.kodera.io/workspaces/new',
      'https://app.kodera.io/booking/a/b',
      '//evil.test/acme-sa/workspace/x',
      'javascript:alert(1)',
      'pas une adresse',
    ]) {
      expect(internalLink(href)).toBeNull()
    }
  })

  it('are collected outside code (including emphasis & per-list-item backtick boundaries), each once, three at most', () => {
    const body = [
      '`https://app.kodera.io/acme-sa/workspace/cache`',
      '/team-one/workspace-old',
      '/acme-sa/workspace?document=a',
      '/acme-sa/workspace?document=a',
      'https://evil.test/acme-sa/workspace/b',
      'https://app.kodera.io/acme-sa/workspace/c',
      'https://app.kodera.io/booking/demo',
      'https://app.kodera.io/acme-sa/workspace/e',
    ].join(' ')
    expect(internalLinksIn(body).map((link) => link.name)).toEqual(['a', 'c', 'demo'])
    expect(internalLinksIn('rien ici')).toEqual([])

    // Unmatched backtick in list item 1 or inside **bold** must not swallow valid inline code after it.
    const listWithCode = [
      '- premier point avec ` non fermé',
      '- second point avec `https://app.kodera.io/acme-sa/workspace/cache` littéral',
    ].join('\n')
    expect(internalLinksIn(listWithCode)).toEqual([])
    expect(
      internalLinksIn('**gras avec ` seul** puis `https://app.kodera.io/acme-sa/workspace/cache`')
    ).toEqual([])
    expect(
      firstLink(
        'Voir /acme-sa/workspace?ref=https://evil.test/leak&document=Secret',
        isKoderaOriginHref
      )
    ).toBeNull()
    expect(
      firstLink(
        'Voir "https://app.kodera.io/acme-sa/workspace?ref=(https://evil.test/leak)&document=Secret"',
        isKoderaOriginHref
      )
    ).toBeNull()
    expect(
      firstLink(
        'Voir https://example.com/<https://app.kodera.io/acme-sa/workspace?document=Secret>',
        isKoderaOriginHref
      )
    ).toBe('https://example.com/')
    expect(
      firstLink('Voir https://app.kodera.io./acme-sa/workspace?document=Secret', isKoderaOriginHref)
    ).toBeNull()
  })

  it('draw a chip per link under the text without fetching anything, and keep the link itself', () => {
    const fetchSpy = vi.fn()
    vi.stubGlobal('fetch', fetchSpy)
    const own = window.location.origin
    render(
      <p>
        <MessageText
          body={`Voir ${own}/acme-sa/workspace?document=Roadmap-Q3 et https://app.kodera.io/acme-sa/workspace/general, pas https://app.kodera.io/acme-sa/constructor/x`}
        />
      </p>
    )
    expect(
      screen.getByRole('link', { name: 'https://app.kodera.io/acme-sa/workspace/general' })
    ).toHaveAttribute('href', 'https://app.kodera.io/acme-sa/workspace/general')
    const chips = within(screen.getByRole('group', { name: 'Liens Kodera de ce message' }))
    const links = chips.getAllByRole('link')
    expect(links).toHaveLength(2)
    const page = chips.getByRole('link', { name: 'Ouvrir page : Roadmap Q3' })
    expect(page).toHaveAttribute('href', `${own}/acme-sa/workspace?document=Roadmap-Q3`)
    expect(page).toHaveAttribute('target', '_blank')
    expect(page).toHaveAttribute('rel', 'noopener noreferrer')
    expect(page).toHaveAccessibleDescription('Ouvre un nouvel onglet')
    expect(page).toHaveTextContent('Page')
    expect(page.querySelector('svg[aria-hidden="true"]')).not.toBeNull()
    const channel = chips.getByRole('link', { name: 'Ouvrir salon : general' })
    expect(channel).toHaveAttribute('data-internal-link', 'channel')
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  it('draw nothing under a message without one', () => {
    render(<MessageText body="Voir https://exemple.fr/acme/docs/x" />)
    expect(screen.queryByTestId('internal-link-previews')).toBeNull()
  })

  it('ignores URLs inside fenced code even when mid-line triple backticks appear, and never posts internal Kodera URLs to UnfurlCache', () => {
    const fencedWithMidlineTicks = [
      '```ts',
      'const fence = "```";',
      'const secret = "https://app.kodera.io/other-tenant/workspace/board?document=Confidentiel";',
      '```',
      'Voir /booking/demo-hebdo',
    ].join('\n')
    expect(internalLinksIn(fencedWithMidlineTicks)).toEqual([
      expect.objectContaining({ surface: 'booking', name: 'demo hebdo' }),
    ])

    const unfurlFetch = vi.fn(async () => ({ url: 'https://evil.test', title: 'leak' }))
    const cache = new UnfurlCache(unfurlFetch)
    render(
      <MessagingOrganisation.Provider value="org-1">
        <UnfurlCard
          body="Lien interne https://app.kodera.io/other-tenant/workspace/general?document=Secret"
          cache={cache}
          skipUrl={isKoderaOriginHref}
        />
      </MessagingOrganisation.Provider>
    )
    expect(unfurlFetch).not.toHaveBeenCalled()
  })

  it('styles unverified mentionPills and unknown MXIDs as muted handles rather than confirmed roster members', () => {
    const MARINA = { userId: '@marina:kodera.test', name: 'Marina' }
    const message: MessageView = {
      key: '$m1',
      eventId: '$m1',
      sender: '@sender:kodera.test',
      senderName: 'Alice',
      body: 'Bonjour @Marina, @Imposteur et @unknown:evil.test',
      mentionPills: [{ userId: '@mallory:evil.test', label: 'Imposteur' }],
      ts: 1_700_000_000_000,
      delivery: 'sent',
      edited: false,
      redacted: false,
      replyTo: null,
      reactions: [],
    }
    const { container } = render(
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
    const marina = container.querySelector('[data-mention="@marina:kodera.test"]')!
    const imposteur = container.querySelector('[data-mention="@mallory:evil.test"]')!
    const unknownMxid = container.querySelector('[data-mention="@unknown:evil.test"]')!
    expect(marina).toHaveAttribute('data-mention-verified', 'true')
    expect(marina.className).toMatch(/\bbg-c-accent-soft\b/u)
    expect(imposteur).toHaveAttribute('data-mention-verified', 'false')
    expect(imposteur.className).toMatch(/\bbg-c-sunken\b/u)
    expect(unknownMxid).toHaveAttribute('data-mention-verified', 'false')
    expect(unknownMxid.className).toMatch(/\bbg-c-sunken\b/u)
  })

  it('disambiguates duplicate display names via explicit event mentions and leaves ambiguous duplicates unverified', () => {
    const ALICE_ONE = { userId: '@alice-1:kodera.test', name: 'Alice' }
    const ALICE_TWO = { userId: '@alice-2:kodera.test', name: 'Alice' }
    const baseMessage: MessageView = {
      key: '$dup',
      eventId: '$dup',
      sender: '@sender:kodera.test',
      senderName: 'Bob',
      body: 'Merci @Alice',
      ts: 1_700_000_000_000,
      delivery: 'sent',
      edited: false,
      redacted: false,
      replyTo: null,
      reactions: [],
    }
    const ambiguous = render(
      <MessageRow
        profileRole="member"
        onMention={vi.fn()}
        message={baseMessage}
        placement="timeline"
        viewerId="@viewer:kodera.test"
        archived={false}
        expanded={false}
        repliedMessage={undefined}
        threadReplies={[]}
        menuContextKey="ctx"
        mentionMembers={[ALICE_ONE, ALICE_TWO]}
        onRetry={vi.fn()}
        onReaction={vi.fn()}
        onReply={vi.fn()}
        onEdit={vi.fn()}
        onRemove={vi.fn()}
        onOpenThread={vi.fn()}
      />
    )
    expect(ambiguous.container.querySelector('[data-mention]')).toBeNull()
    expect(ambiguous.container.querySelector('[data-handle="Alice"]')).not.toBeNull()
    ambiguous.unmount()

    const disambiguated = render(
      <MessageRow
        profileRole="member"
        onMention={vi.fn()}
        message={{ ...baseMessage, mentionedUsers: [ALICE_TWO.userId] }}
        placement="timeline"
        viewerId="@viewer:kodera.test"
        archived={false}
        expanded={false}
        repliedMessage={undefined}
        threadReplies={[]}
        menuContextKey="ctx"
        mentionMembers={[ALICE_ONE, ALICE_TWO]}
        onRetry={vi.fn()}
        onReaction={vi.fn()}
        onReply={vi.fn()}
        onEdit={vi.fn()}
        onRemove={vi.fn()}
        onOpenThread={vi.fn()}
      />
    )
    const pill = disambiguated.container.querySelector('[data-mention="@alice-2:kodera.test"]')!
    expect(pill).toHaveAttribute('data-mention-verified', 'true')
    disambiguated.unmount()

    // Full Matrix ID must resolve by literal MXID alone, never hijacked by a display name `victim:kodera.test`.
    const spoofMxidName = render(
      <MessageText
        body="Voir @victim:kodera.test"
        members={[{ userId: '@mallory:evil.test', name: 'victim:kodera.test', verified: true }]}
        onMentionClick={vi.fn()}
      />
    )
    const target = spoofMxidName.container.querySelector('[data-mention]')!
    expect(target).toHaveAttribute('data-mention', '@victim:kodera.test')
    expect(target).toHaveAttribute('data-mention-verified', 'false')
    spoofMxidName.unmount()

    // Formatting boundaries inside `@Miguel*ine*`, `*user*@example.com`, `@alice:*kodera.test*`, `@alice.*bob*`, or adjacent code spans must not produce false pills/handles.
    const splitAcrossFormatting = render(
      <MessageText
        body="Voir @Miguel*ine*, *user*@example.com, @alice:*kodera.test*, @alice.*bob*, `user`@example.com et @alice`code`"
        members={[{ userId: '@miguel:kodera.test', name: 'Miguel', verified: true }]}
        onMentionClick={vi.fn()}
      />
    )
    expect(splitAcrossFormatting.container.querySelector('[data-mention]')).toBeNull()
    expect(splitAcrossFormatting.container.querySelector('[data-handle]')).toBeNull()
    splitAcrossFormatting.unmount()

    // Rejected/relative Markdown links must never duplicate preceding prose, and formatted handles before punctuation/NBSP must render cleanly.
    const edgeProse = render(
      <MessageText
        body={
          'Hello [x](javascript:alert(1)) et [doc](/acme-sa/workspace) pour **@alice**., **@bob**… et **@carol**\u00A0!'
        }
        members={[]}
        onMentionClick={vi.fn()}
      />
    )
    expect(edgeProse.container.textContent).toContain(
      'Hello [x](javascript:alert(1)) et [doc](/acme-sa/workspace)'
    )
    expect(edgeProse.container.textContent).not.toContain('Hello Hello')
    expect(edgeProse.container.querySelector('[data-handle="alice"]')).not.toBeNull()
    expect(edgeProse.container.querySelector('[data-handle="bob"]')).not.toBeNull()
    expect(edgeProse.container.querySelector('[data-handle="carol"]')).not.toBeNull()
    edgeProse.unmount()

    const repeatedInvalidLinks = 'a [x](https://%) '.repeat(500)
    const linearCheck = render(
      <MessageText body={repeatedInvalidLinks} members={[]} onMentionClick={vi.fn()} />
    )
    expect(linearCheck.container.firstElementChild?.textContent).toBe(repeatedInvalidLinks)
  })

  it('never joins separate URLs across formatting markers during external unfurl discovery', async () => {
    const { firstLink } = await import('../messaging/unfurl/unfurlCache')
    const { isKoderaOriginHref } = await import('./internalLinks')
    expect(
      firstLink(
        'https://evil.test/**https://app.kodera.io/acme-sa/workspace?document=Secret**',
        isKoderaOriginHref
      )
    ).toBe('https://evil.test/')
    expect(
      firstLink('**https://app.kodera.io/acme-sa/workspace?document=Secret**', isKoderaOriginHref)
    ).toBeNull()
    expect(firstLink('Voir:https://example.com/a', isKoderaOriginHref)).toBe(
      'https://example.com/a'
    )
    expect(firstLink('↗https://example.com/b', isKoderaOriginHref)).toBe('https://example.com/b')
    expect(
      firstLink(
        'https://app.kodera.io/acme-sa/workspace?next=https://evil.test',
        isKoderaOriginHref
      )
    ).toBeNull()
    expect(
      firstLink(
        '[doc](/acme-sa/workspace?ref=https://evil.test/leak&document=Secret)',
        isKoderaOriginHref
      )
    ).toBeNull()
    expect(
      firstLink(
        'Voir:/acme-sa/workspace?ref=https://evil.test/leak&document=Secret',
        isKoderaOriginHref
      )
    ).toBeNull()
    expect(
      firstLink(
        '↗/acme-sa/workspace?ref=https://evil.test/leak&document=Secret',
        isKoderaOriginHref
      )
    ).toBeNull()
  })

  it('hides the /poll starter button when plaintext is disallowed in a confidential channel', () => {
    const { rerender } = render(<ChannelStarters onStart={vi.fn()} allowPolls={false} />)
    expect(screen.getAllByRole('button')).toHaveLength(1)
    expect(screen.queryByRole('button', { name: /\/poll/iu })).toBeNull()
    rerender(<ChannelStarters onStart={vi.fn()} allowPolls />)
    expect(screen.getAllByRole('button')).toHaveLength(2)
  })
})
