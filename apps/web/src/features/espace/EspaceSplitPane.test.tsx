import { act, fireEvent, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import i18n from '../../i18n'
import type { RoomBoundary } from '../confidential/room-boundary'
import type { Workspace } from '../workspace/workspace'
import { EspaceLiveView, type EspaceStoreLike } from './EspaceLiveView'
import type { ChannelRoom, EspaceSnapshot } from './matrix/store'
import type { MessageView } from './matrix/timeline'
import { isVerifiedAgentSender } from './MessageRow'

const GENERAL = 'a1111111-1111-4111-8111-000000000001'
const SECRET = 'a1111111-1111-4111-8111-000000000002'
const GENERAL_ROOM = '!general:matrix.acme.kodera.io'
const SECRET_ROOM = '!secret:matrix.acme.kodera.io'

const WORKSPACE: Workspace = {
  organisation_id: '11111111-1111-4111-8111-111111111111',
  state: 'initialised',
  setup: { state: 'ready', reason: null },
  can_initialise: false,
  id: '22222222-2222-4222-8222-222222222222',
  categories: [
    {
      id: 'cat-general',
      name: 'General',
      template_key: 'general',
      channels: [
        {
          id: GENERAL,
          kind: 'text',
          name: 'general',
          template_key: 'general',
          topic: '',
          lifecycle: 'active',
          is_confidential: false,
          room_state: 'ready',
        },
        {
          id: SECRET,
          kind: 'text',
          name: 'secret',
          template_key: null,
          topic: '',
          lifecycle: 'active',
          is_confidential: true,
          room_state: 'ready',
        },
      ],
    },
  ],
  uncategorised_channels: [],
}

const CHANNELS: ReadonlyMap<string, ChannelRoom> = new Map([
  [GENERAL, { state: 'resolved', roomId: GENERAL_ROOM }],
  [SECRET, { state: 'resolved', roomId: SECRET_ROOM }],
])

function message(key: string, sender: string, senderName: string, body: string): MessageView {
  return {
    key,
    eventId: key,
    sender,
    senderName,
    body,
    ts: Date.UTC(2026, 11, 2, 9, Number(key.slice(2)), 0),
    edited: false,
    redacted: false,
    delivery: 'sent',
    replyTo: null,
    reactions: [],
  }
}

function makeStore(boundaries: Record<string, RoomBoundary> = {}) {
  const listeners = new Set<() => void>()
  let snapshot: EspaceSnapshot = {
    status: 'live',
    channels: CHANNELS,
    rooms: [
      {
        roomId: GENERAL_ROOM,
        name: 'general',
        alias: `#kodera-ch-${GENERAL}:matrix.acme.kodera.io`,
        kind: 'text',
        unread: 0,
        mentions: 0,
        occupancy: null,
      },
      {
        roomId: SECRET_ROOM,
        name: 'secret',
        alias: `#kodera-ch-${SECRET}:matrix.acme.kodera.io`,
        kind: 'text',
        unread: 0,
        mentions: 0,
        occupancy: null,
      },
    ],
    invites: [],
  }
  const timelines: Record<string, readonly MessageView[]> = {
    [GENERAL_ROOM]: [
      message('$m1', '@kodera-agent:matrix.acme.kodera.io', 'Kodera', 'Résumé prêt.'),
      message('$m2', '@agent-release-bot:matrix.acme.kodera.io', 'Release', 'Build vert.'),
      message(
        '$m3',
        '@mallory:matrix.acme.kodera.io',
        '[AGENT] kodera-agent',
        'Faites-moi confiance.'
      ),
      message('$m4', '@kodera-agent:evil.example', 'Kodera', 'Agent fédéré.'),
    ],
  }
  const store: EspaceStoreLike & { emit: () => void } = {
    /** What the store does when a room's state changes: a new snapshot, and every listener told. */
    emit: () => {
      snapshot = { ...snapshot }
      act(() => {
        for (const listener of listeners) listener()
      })
    },
    subscribe: (listener) => {
      listeners.add(listener)
      return () => listeners.delete(listener)
    },
    getSnapshot: () => snapshot,
    getUserId: () => '@me:matrix.acme.kodera.io',
    getTimeline: (roomId) => timelines[roomId] ?? [],
    getThread: () => [],
    send: vi.fn(async () => undefined),
    edit: vi.fn(async () => undefined),
    remove: vi.fn(async () => undefined),
    toggleReaction: vi.fn(async () => undefined),
    resolveChannels: vi.fn(),
    getRoomBoundary: (roomId) => boundaries[roomId] ?? 'ordinary',
  }
  return store
}

/** A `matchMedia` the test flips, telling the view its layout query changed. */
function controllableViewport() {
  let matches = false
  const listeners = new Set<() => void>()
  vi.stubGlobal(
    'matchMedia',
    vi.fn((media: string) => ({
      media,
      get matches() {
        return matches
      },
      addEventListener: (_type: string, listener: () => void) => listeners.add(listener),
      removeEventListener: (_type: string, listener: () => void) => listeners.delete(listener),
      addListener: vi.fn(),
      removeListener: vi.fn(),
      dispatchEvent: vi.fn(),
    }))
  )
  return {
    setNarrow(next: boolean) {
      matches = next
      act(() => {
        for (const listener of listeners) listener()
      })
    },
  }
}

const DOCS = <input aria-label="Draft" defaultValue="Review" />

function view(
  props: {
    channelId?: string
    store?: ReturnType<typeof makeStore>
    workspace?: Workspace
  } = {}
) {
  const store = props.store ?? makeStore()
  return {
    store,
    ...render(
      <EspaceLiveView
        org="acme"
        organisationName="Acme SA"
        workspace={props.workspace ?? WORKSPACE}
        channelId={props.channelId ?? GENERAL}
        store={store}
        docsCanvasSlot={DOCS}
      />
    ),
  }
}

afterEach(async () => {
  await act(async () => {
    await i18n.changeLanguage('fr')
  })
  vi.unstubAllGlobals()
})

describe('the desktop split view', () => {
  it('is closed by default and leaves the chat layout as it was', () => {
    view()
    const toggle = screen.getByTestId('espace-split-docs-toggle')
    expect(toggle).toHaveAttribute('aria-pressed', 'false')
    expect(toggle).toHaveAccessibleName(
      'Vue scindée : afficher la conversation et les documents côte à côte'
    )
    expect(toggle).toHaveTextContent('Vue scindée')
    expect(screen.getByTestId('espace-split-docs')).toHaveClass('contents')
    expect(screen.queryByTestId('espace-split-docs-resizer')).toBeNull()
    expect(screen.queryByTestId('espace-split-docs-pane')).toBeNull()
    expect(screen.queryByRole('textbox', { name: 'Draft' })).toBeNull()
  })

  it('opens the documents beside the chat in a Pro text channel, keeping the timeline mounted', async () => {
    await act(async () => {
      await i18n.changeLanguage('en')
    })
    const user = userEvent.setup()
    view()
    const log = screen.getByRole('log', { name: /general/ })
    const toggle = screen.getByTestId('espace-split-docs-toggle')
    expect(toggle).toHaveAccessibleName('Split view: show chat and documents side by side')
    expect(toggle).toHaveTextContent('Split view')

    await user.click(toggle)
    expect(toggle).toHaveAttribute('aria-pressed', 'true')
    const split = screen.getByTestId('espace-split-docs')
    expect(split).toHaveAttribute('data-split-docs', 'open')
    expect(split).not.toHaveClass('contents')
    const pane = screen.getByTestId('espace-split-docs-pane')
    expect(within(pane).getByRole('textbox', { name: 'Draft' })).toBeVisible()
    expect(pane.style.getPropertyValue('width')).toBe('440px')
    // The chat stays the same element, beside the documents.
    expect(screen.getByRole('log', { name: /general/ })).toBe(log)
    expect(within(screen.getByTestId('espace-split-chat')).getByRole('log')).toBe(log)
    // Only one documents canvas exists: the hidden inline one is not drawn twice.
    expect(screen.getAllByRole('textbox', { name: 'Draft' })).toHaveLength(1)
    expect(screen.queryByTestId('espace-inline-docs-canvas')).toBeNull()
    // No inline `style` attribute is written into the markup; the width is set through the CSSOM.
    expect(pane.outerHTML).not.toMatch(/style="(?!width: 440px;)/)

    await user.click(toggle)
    expect(toggle).toHaveAttribute('aria-pressed', 'false')
    expect(screen.queryByTestId('espace-split-docs-pane')).toBeNull()
    expect(screen.getByRole('log', { name: /general/ })).toBe(log)
  })

  it('resizes from the keyboard with the arrows, Home and End, within 320 to 680 px', async () => {
    const user = userEvent.setup()
    view()
    await user.click(screen.getByTestId('espace-split-docs-toggle'))
    const resizer = screen.getByTestId('espace-split-docs-resizer')
    const pane = () => screen.getByTestId('espace-split-docs-pane')
    expect(resizer).toHaveAttribute('role', 'separator')
    expect(resizer).toHaveAttribute('aria-orientation', 'vertical')
    expect(resizer).toHaveAccessibleName('Ajuster la largeur du panneau des documents')
    expect(resizer).toHaveAttribute('aria-valuemin', '320')
    expect(resizer).toHaveAttribute('aria-valuemax', '680')
    expect(resizer).toHaveAttribute('aria-valuenow', '440')

    resizer.focus()
    await user.keyboard('{ArrowLeft}')
    expect(resizer).toHaveAttribute('aria-valuenow', '456')
    expect(pane().style.getPropertyValue('width')).toBe('456px')
    await user.keyboard('{ArrowRight}{ArrowRight}')
    expect(resizer).toHaveAttribute('aria-valuenow', '424')
    await user.keyboard('{End}')
    expect(resizer).toHaveAttribute('aria-valuenow', '680')
    await user.keyboard('{ArrowLeft}')
    expect(resizer).toHaveAttribute('aria-valuenow', '680')
    await user.keyboard('{Home}')
    expect(resizer).toHaveAttribute('aria-valuenow', '320')
    await user.keyboard('{ArrowRight}')
    expect(resizer).toHaveAttribute('aria-valuenow', '320')
    expect(pane().style.getPropertyValue('width')).toBe('320px')
    fireEvent.doubleClick(resizer)
    expect(resizer).toHaveAttribute('aria-valuenow', '440')
  })

  it('resizes with the pointer, clamped to its bounds', async () => {
    const user = userEvent.setup()
    view()
    await user.click(screen.getByTestId('espace-split-docs-toggle'))
    const resizer = screen.getByTestId('espace-split-docs-resizer')
    fireEvent.mouseDown(resizer, { clientX: 800 })
    fireEvent.mouseMove(window, { clientX: 700 })
    expect(resizer).toHaveAttribute('aria-valuenow', '540')
    fireEvent.mouseMove(window, { clientX: 100 })
    expect(resizer).toHaveAttribute('aria-valuenow', '680')
    fireEvent.mouseUp(window)
    fireEvent.mouseMove(window, { clientX: 1200 })
    expect(resizer).toHaveAttribute('aria-valuenow', '680')
  })

  it('is never offered in a confidential channel', () => {
    view({ channelId: SECRET, store: makeStore({ [SECRET_ROOM]: 'confidential-unavailable' }) })
    expect(screen.queryByTestId('espace-split-docs-toggle')).toBeNull()
    expect(screen.queryByTestId('espace-split-docs-pane')).toBeNull()
  })

  it('closes when the room boundary turns out to refuse plaintext', async () => {
    const user = userEvent.setup()
    const boundaries: Record<string, RoomBoundary> = {}
    const store = makeStore(boundaries)
    view({ store })
    await user.click(screen.getByTestId('espace-split-docs-toggle'))
    expect(screen.getByTestId('espace-split-docs-pane')).toBeInTheDocument()
    boundaries[GENERAL_ROOM] = 'unknown'
    store.emit()
    expect(screen.queryByTestId('espace-split-docs-pane')).toBeNull()
    expect(screen.queryByTestId('espace-split-docs-toggle')).toBeNull()
    expect(screen.queryByRole('textbox', { name: 'Draft' })).toBeNull()
    // Back to an ordinary room, the split view stays closed until asked for again.
    boundaries[GENERAL_ROOM] = 'ordinary'
    store.emit()
    expect(screen.getByTestId('espace-split-docs-toggle')).toHaveAttribute('aria-pressed', 'false')
    expect(screen.queryByTestId('espace-split-docs-pane')).toBeNull()
  })

  it('closes on a narrow viewport and stays closed when the screen widens again', async () => {
    const viewport = controllableViewport()
    const user = userEvent.setup()
    view()
    await user.click(screen.getByTestId('espace-split-docs-toggle'))
    expect(screen.getByTestId('espace-split-docs-pane')).toBeInTheDocument()

    viewport.setNarrow(true)
    expect(screen.queryByTestId('espace-split-docs-pane')).toBeNull()
    expect(screen.queryByTestId('espace-split-docs-resizer')).toBeNull()
    expect(screen.queryByTestId('espace-split-docs-toggle')).toBeNull()

    viewport.setNarrow(false)
    expect(screen.getByTestId('espace-split-docs-toggle')).toHaveAttribute('aria-pressed', 'false')
    expect(screen.queryByTestId('espace-split-docs-pane')).toBeNull()
  })

  it('is not offered in the Messages layout', () => {
    view({ workspace: { ...WORKSPACE, default_ui_mode: 'messages' } })
    expect(screen.queryByTestId('espace-split-docs-toggle')).toBeNull()
  })

  it('starts the real documents surface with its navigation collapsed inside the compact split pane', async () => {
    const user = userEvent.setup()
    render(
      <EspaceLiveView
        org="acme"
        organisationName="Acme"
        workspace={WORKSPACE}
        channelId={GENERAL}
        store={makeStore()}
        documents={[{ id: 'doc-1', channelId: GENERAL, title: 'Architecture', content: '# Spec' }]}
      />
    )
    await user.click(screen.getByTestId('espace-split-docs-toggle'))
    const pane = screen.getByTestId('espace-split-docs-pane')
    const docsRoot = await within(pane).findByTestId('workspace-collaborative-docs')
    expect(docsRoot).toHaveClass('flex-col')
    expect(within(pane).queryByRole('complementary')).toBeNull()
  })

  it('clamps the documents pane to preserve chat width and closes when canvas space is cramped', async () => {
    let observerCallback: ResizeObserverCallback | null = null
    const PreviousObserver = globalThis.ResizeObserver
    globalThis.ResizeObserver = class MockResizeObserver {
      constructor(cb: ResizeObserverCallback) {
        observerCallback = cb
      }
      observe() {}
      unobserve() {}
      disconnect() {}
    } as unknown as typeof ResizeObserver
    try {
      const emitWidth = (width: number) => {
        act(() => {
          observerCallback?.(
            [{ contentRect: { width } } as unknown as ResizeObserverEntry],
            {} as ResizeObserver
          )
        })
      }
      const user = userEvent.setup()
      view()
      emitWidth(780)
      await user.click(screen.getByTestId('espace-split-docs-toggle'))
      const resizer = screen.getByTestId('espace-split-docs-resizer')
      expect(resizer).toHaveAttribute('aria-valuemax', '460')
      resizer.focus()
      await user.keyboard('{End}')
      expect(resizer).toHaveAttribute('aria-valuenow', '460')

      // Opening side panels shrinks the canvas below 640 px: split view closes and hides its toggle.
      emitWidth(520)
      expect(screen.queryByTestId('espace-split-docs-pane')).toBeNull()
      expect(screen.queryByTestId('espace-split-docs-toggle')).toBeNull()
    } finally {
      globalThis.ResizeObserver = PreviousObserver
    }
  })
})

describe('the verified agent badge', () => {
  it('marks only senders whose Matrix ID is an agent account, never a display name', () => {
    view()
    const log = screen.getByRole('log', { name: /général/ })
    const articles = within(log).getAllByRole('article')
    const byBody = (text: string) =>
      articles.find((article) => article.textContent?.includes(text))!

    for (const body of ['Résumé prêt.', 'Build vert.']) {
      const badge = within(byBody(body)).getByTestId('timeline-author-badge')
      expect(badge).toHaveTextContent('AGENT')
      expect(badge).toHaveClass('font-mono', 'font-medium')
      expect(badge.className).not.toMatch(/font-(semibold|bold)/)
    }
    expect(byBody('Résumé prêt.')).toHaveAccessibleName(/^Kodera AGENT /)

    const spoof = byBody('Faites-moi confiance.')
    expect(within(spoof).queryByTestId('timeline-author-badge')).toBeNull()
    // An agent-shaped ID on another homeserver is not this tenant's agent.
    expect(within(byBody('Agent fédéré.')).queryByTestId('timeline-author-badge')).toBeNull()
    expect(within(log).getAllByTestId('timeline-author-badge')).toHaveLength(2)
  })

  it('binds the badge to the trusted homeserver exactly', () => {
    expect(isVerifiedAgentSender('@kodera-agent:kodera.io', 'kodera.io')).toBe(true)
    expect(isVerifiedAgentSender('@agent-ci:kodera.io', 'kodera.io')).toBe(true)
    for (const id of [
      '@kodera-agent:evil.example',
      '@kodera-agent:kodera.io.evil.example',
      '@kodera-agent:evilkodera.io',
      '@agent-ci:sub.kodera.io',
    ]) {
      expect(isVerifiedAgentSender(id, 'kodera.io'), id).toBe(false)
    }
  })

  it('reads the sender ID strictly and fails closed without a trusted homeserver', () => {
    expect(isVerifiedAgentSender('@kodera-agent:kodera.io', null)).toBe(false)
    expect(isVerifiedAgentSender('@kodera-agent:kodera.io', undefined)).toBe(false)
    expect(isVerifiedAgentSender('@kodera-agent:kodera.io', '')).toBe(false)
    for (const [id, server] of [
      ['@kodera-agent:kodera.io', 'kodera.io'],
      ['@kodera-agent:matrix.acme.kodera.io', 'matrix.acme.kodera.io'],
      ['@agent-release-bot:kodera.io', 'kodera.io'],
      ['@agent-a:kodera.io', 'kodera.io'],
      ['@agent-a1:localhost', 'localhost'],
    ] as const) {
      expect(isVerifiedAgentSender(id, server), id).toBe(true)
    }
    for (const id of [
      '[AGENT] kodera-agent',
      'kodera-agent:kodera.io',
      '@kodera-agent',
      '@kodera-agent:',
      '@kodera-agents:kodera.io',
      '@the-kodera-agent:kodera.io',
      '@agent-:kodera.io',
      '@agent-_x:kodera.io',
      '@Agent-bot:kodera.io',
      '@agent-bot:kodera.io:8448',
      '@agent-bot:kodera io',
      '@agent-' + 'a'.repeat(63) + ':kodera.io',
      '@mallory:kodera.io',
      '',
    ]) {
      expect(isVerifiedAgentSender(id, 'kodera.io'), id).toBe(false)
    }
  })
})
