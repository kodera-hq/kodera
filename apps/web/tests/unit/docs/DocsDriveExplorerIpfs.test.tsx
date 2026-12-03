import { createHash } from 'node:crypto'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import '@/i18n'
import type { RoomBoundary } from '@/features/confidential/room-boundary'
import {
  DocsDriveExplorer,
  FOLDER_MARKDOWN_MARKER,
  driveDocumentExport,
  markdownExportContent,
  type DocsDriveExplorerProps,
  type DriveDocumentItem,
} from '@/features/docs/DocsDriveExplorer'
import {
  DriveWorkspaceContext,
  type DriveWorkspaceContextValue,
} from '@/features/docs/DriveWorkspaceContext'
import { getIpfsDriveCopy } from '@/features/docs/ipfsDriveMessages'
import { buildDocumentTree } from '@/features/docs/pageTree'
import {
  WorkspaceCollaborativeDocs,
  downloadDocumentAsMarkdown,
  type WorkspacePageRecord,
} from '@/features/docs/WorkspaceCollaborativeDocs'
import type { EspaceStoreLike } from '@/features/espace/liveViewModel'
import type { EspaceSnapshot } from '@/features/espace/matrix/store'

afterEach(() => {
  vi.restoreAllMocks()
})

const copy = getIpfsDriveCopy('fr')

const DOCS: readonly DriveDocumentItem[] = [
  {
    id: 'folder-pub',
    parentId: null,
    title: 'Ressources publiques',
    markdown: `${FOLDER_MARKDOWN_MARKER}\n`,
    role: 'editor',
    updatedAt: '2026-12-01T10:00:00.000Z',
  },
  {
    id: 'doc-guide',
    parentId: null,
    title: 'Guide communautaire',
    markdown: 'Bienvenue dans la communauté.\n\n## Règles\n\nSoyez bienveillants.',
    role: 'viewer',
    updatedAt: '2026-12-02T10:00:00.000Z',
    ipfsEligible: true,
  },
  // Pages from other rooms, listed beside it while a public room is active.
  {
    id: 'doc-direct',
    parentId: null,
    title: 'Message direct',
    markdown: 'Entre nous.',
    role: 'editor',
    updatedAt: '2026-12-02T11:00:00.000Z',
    ipfsEligible: false,
  },
  {
    id: 'doc-restricted',
    parentId: null,
    title: 'Salon restreint',
    markdown: 'Réservé à quelques membres.',
    role: 'editor',
    updatedAt: '2026-12-02T12:00:00.000Z',
  },
]

/** The expected CID, computed independently of the module: Node's SHA-256 and RFC 4648. */
function expectedRawCid(text: string): string {
  const bytes = Buffer.concat([
    Buffer.from([0x01, 0x55, 0x12, 0x20]),
    createHash('sha256').update(text, 'utf8').digest(),
  ])
  const alphabet = 'abcdefghijklmnopqrstuvwxyz234567'
  let bits = ''
  for (const byte of bytes) bits += byte.toString(2).padStart(8, '0')
  let out = 'b'
  for (let i = 0; i < bits.length; i += 5)
    out += alphabet[parseInt(bits.slice(i, i + 5).padEnd(5, '0'), 2)]
  return out
}

const GUIDE_EXPORT =
  '# Guide communautaire\n\nBienvenue dans la communauté.\n\n## Règles\n\nSoyez bienveillants.'
const GUIDE_CID = expectedRawCid(GUIDE_EXPORT)

function explorerProps(
  experimentalIpfs: DocsDriveExplorerProps['experimentalIpfs'],
  documents: readonly DriveDocumentItem[] = DOCS
): DocsDriveExplorerProps {
  return {
    documents,
    treeNodes: buildDocumentTree(documents),
    explicitFolderIds: new Set(['folder-pub']),
    activeFolderId: null,
    onNavigateFolder: vi.fn(),
    onOpenDocument: vi.fn(),
    onCreateFolder: vi.fn(),
    onCreateDocumentInFolder: vi.fn(),
    canEdit: true,
    experimentalIpfs,
  }
}

const PUBLIC = { roomBoundary: 'ordinary', publicUnrestricted: true } as const

describe('Drive Explorer · experimental public IPFS identifiers (issue #228)', () => {
  it('badges the feature Experimental and computes the exact CIDv1 of the page export in a public folder', async () => {
    const user = userEvent.setup()
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } })
    const { container } = render(<DocsDriveExplorer {...explorerProps(PUBLIC)} />)

    expect(screen.getByTestId('drive-ipfs-badge')).toHaveTextContent('Expérimental · IPFS')
    expect(screen.queryByTestId('drive-ipfs-refused')).toBeNull()
    // Opt-in: nothing is offered until the member turns it on.
    expect(screen.queryByTestId('drive-ipfs-cid-doc-guide')).toBeNull()
    const toggle = screen.getByTestId('drive-ipfs-toggle')
    expect(toggle).toHaveAttribute('aria-pressed', 'false')
    expect(toggle).toBeEnabled()

    await user.click(toggle)
    expect(toggle).toHaveAttribute('aria-pressed', 'true')
    expect(screen.getByTestId('drive-ipfs-disclosure')).toHaveTextContent(copy.ipfsDisclosure)
    // Pages only: a folder has no Markdown export of its own.
    expect(screen.queryByTestId('drive-ipfs-cid-folder-pub')).toBeNull()

    await user.click(
      screen.getByRole('button', { name: copy.ipfsComputeFor('Guide communautaire') })
    )
    const inspector = await screen.findByTestId('drive-ipfs-inspector')
    expect(within(inspector).getByTestId('drive-ipfs-cid')).toHaveTextContent(GUIDE_CID)
    expect(GUIDE_CID).toMatch(/^bafkrei[a-z2-7]{52}$/)
    expect(within(inspector).getByTestId('drive-ipfs-uri')).toHaveTextContent(`ipfs://${GUIDE_CID}`)

    await user.click(within(inspector).getByTestId('drive-ipfs-copy-cid'))
    expect(writeText).toHaveBeenLastCalledWith(GUIDE_CID)
    await user.click(within(inspector).getByTestId('drive-ipfs-copy-uri'))
    expect(writeText).toHaveBeenLastCalledWith(`ipfs://${GUIDE_CID}`)
    expect(await screen.findByTestId('drive-ipfs-feedback')).toHaveTextContent(copy.ipfsCopied)

    // The list view offers the same action.
    await user.click(screen.getByTestId('drive-view-list'))
    expect(screen.getByTestId('drive-list-ipfs-cid-doc-guide')).toBeInTheDocument()

    expect(container.querySelectorAll('[style]')).toHaveLength(0)
  })

  it('computes over the very bytes the Markdown download writes', async () => {
    const blobs: Blob[] = []
    vi.spyOn(URL, 'createObjectURL').mockImplementation((blob) => {
      blobs.push(blob as Blob)
      return 'blob:kodera-test'
    })
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => undefined)
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined)
    downloadDocumentAsMarkdown('Guide communautaire', DOCS[1]!.markdown)
    expect(blobs).toHaveLength(1)
    const downloaded = await blobs[0]!.text()
    expect(downloaded).toBe(GUIDE_EXPORT)
    expect(markdownExportContent('Guide communautaire', DOCS[1]!.markdown)).toBe(downloaded)
    expect(expectedRawCid(downloaded)).toBe(GUIDE_CID)
  })

  const REFUSED: readonly (readonly [string, RoomBoundary | undefined, boolean])[] = [
    ['a confidential room', 'confidential-unavailable', true],
    ['an invalid boundary', 'invalid', true],
    ['an unknown boundary', 'unknown', true],
    ['no known boundary', undefined, true],
    ['an ordinary room not proven public', 'ordinary', false],
    ['a community room not proven public', 'community', false],
  ]
  it.each(REFUSED)('fails closed in %s', async (_label, roomBoundary, publicUnrestricted) => {
    const user = userEvent.setup()
    render(<DocsDriveExplorer {...explorerProps({ roomBoundary, publicUnrestricted })} />)
    expect(screen.getByTestId('drive-ipfs-badge')).toHaveTextContent('Expérimental · IPFS')
    const toggle = screen.getByTestId('drive-ipfs-toggle')
    expect(toggle).toBeDisabled()
    expect(toggle).toHaveAttribute('aria-pressed', 'false')
    expect(screen.getByRole('note')).toHaveTextContent(copy.ipfsRefused)
    await user.click(toggle)
    expect(screen.queryByTestId('drive-ipfs-disclosure')).toBeNull()
    expect(screen.queryByTestId('drive-ipfs-cid-doc-guide')).toBeNull()
    expect(screen.queryByTestId('drive-ipfs-inspector')).toBeNull()
  })

  it('withdraws an open result and the opt-in the moment the room stops being public', async () => {
    const user = userEvent.setup()
    const { rerender } = render(<DocsDriveExplorer {...explorerProps(PUBLIC)} />)
    await user.click(screen.getByTestId('drive-ipfs-toggle'))
    await user.click(screen.getByTestId('drive-ipfs-cid-doc-guide'))
    expect(await screen.findByTestId('drive-ipfs-inspector')).toBeInTheDocument()

    rerender(
      <DocsDriveExplorer
        {...explorerProps({
          roomBoundary: 'confidential-unavailable',
          publicUnrestricted: true,
        })}
      />
    )
    expect(screen.queryByTestId('drive-ipfs-inspector')).toBeNull()
    expect(screen.queryByTestId('drive-ipfs-cid-doc-guide')).toBeNull()
    expect(screen.getByTestId('drive-ipfs-refused')).toBeInTheDocument()

    // Back in a public room the member must opt in again; nothing reappears on its own.
    rerender(<DocsDriveExplorer {...explorerProps(PUBLIC)} />)
    expect(screen.getByTestId('drive-ipfs-toggle')).toHaveAttribute('aria-pressed', 'false')
    expect(screen.queryByTestId('drive-ipfs-inspector')).toBeNull()
  })

  it('hides a result once the page no longer has the bytes it was computed over', async () => {
    const user = userEvent.setup()
    const { rerender } = render(<DocsDriveExplorer {...explorerProps(PUBLIC)} />)
    await user.click(screen.getByTestId('drive-ipfs-toggle'))
    await user.click(screen.getByTestId('drive-ipfs-cid-doc-guide'))
    expect(await screen.findByTestId('drive-ipfs-cid')).toHaveTextContent(GUIDE_CID)
    const edited = DOCS.map((doc) =>
      doc.id === 'doc-guide' ? { ...doc, markdown: `${doc.markdown}\n\nAjout.` } : doc
    )
    rerender(<DocsDriveExplorer {...explorerProps(PUBLIC, edited)} />)
    expect(screen.queryByTestId('drive-ipfs-inspector')).toBeNull()
  })

  it('judges each row by its own source room: a direct or restricted page gets no CID in a public room', async () => {
    const user = userEvent.setup()
    render(<DocsDriveExplorer {...explorerProps(PUBLIC)} />)
    await user.click(screen.getByTestId('drive-ipfs-toggle'))
    expect(screen.getByTestId('drive-ipfs-cid-doc-guide')).toBeInTheDocument()
    expect(screen.queryByTestId('drive-ipfs-cid-doc-direct')).toBeNull()
    expect(screen.queryByTestId('drive-ipfs-cid-doc-restricted')).toBeNull()
    expect(screen.queryByRole('button', { name: copy.ipfsComputeFor('Message direct') })).toBeNull()
    await user.click(screen.getByTestId('drive-view-list'))
    expect(screen.getByTestId('drive-list-ipfs-cid-doc-guide')).toBeInTheDocument()
    expect(screen.queryByTestId('drive-list-ipfs-cid-doc-direct')).toBeNull()
    expect(screen.queryByTestId('drive-list-ipfs-cid-doc-restricted')).toBeNull()
    expect(screen.queryByTestId('drive-ipfs-inspector')).toBeNull()
  })

  it('withdraws a result, and refuses to copy it, once its own document stops being eligible', async () => {
    const user = userEvent.setup()
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } })
    const { rerender } = render(<DocsDriveExplorer {...explorerProps(PUBLIC)} />)
    await user.click(screen.getByTestId('drive-ipfs-toggle'))
    await user.click(screen.getByTestId('drive-ipfs-cid-doc-guide'))
    expect(await screen.findByTestId('drive-ipfs-cid')).toHaveTextContent(GUIDE_CID)
    // Same active room, same bytes; only the page's own source stops being public.
    const demoted = DOCS.map((doc) =>
      doc.id === 'doc-guide' ? { ...doc, ipfsEligible: false } : doc
    )
    rerender(<DocsDriveExplorer {...explorerProps(PUBLIC, demoted)} />)
    expect(screen.queryByTestId('drive-ipfs-inspector')).toBeNull()
    expect(screen.queryByTestId('drive-ipfs-copy-cid')).toBeNull()
    expect(screen.queryByTestId('drive-ipfs-cid-doc-guide')).toBeNull()
    expect(writeText).not.toHaveBeenCalled()
  })

  it('computes over the raw title, byte for byte what the .md download writes', async () => {
    const user = userEvent.setup()
    const blobs: Blob[] = []
    vi.spyOn(URL, 'createObjectURL').mockImplementation((blob) => {
      blobs.push(blob as Blob)
      return 'blob:kodera-test'
    })
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => undefined)
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined)
    const body = 'Corps sans titre.'
    const spec: DriveDocumentItem = {
      id: 'doc-spec',
      parentId: null,
      // The Drive draws a cleaned name; the page itself is titled with two spaces.
      title: 'Spec A',
      rawTitle: 'Spec  A',
      markdown: body,
      role: 'editor',
      updatedAt: '2026-12-02T10:00:00.000Z',
      ipfsEligible: true,
    }
    render(<DocsDriveExplorer {...explorerProps(PUBLIC, [spec])} />)
    await user.click(screen.getByTestId('drive-ipfs-toggle'))
    await user.click(screen.getByTestId('drive-ipfs-cid-doc-spec'))
    const driveCid = (await screen.findByTestId('drive-ipfs-cid')).textContent

    downloadDocumentAsMarkdown('Spec  A', body)
    const downloaded = await blobs[0]!.text()
    expect(downloaded).toBe('# Spec  A\n\nCorps sans titre.')
    expect(driveDocumentExport(spec)).toBe(downloaded)
    expect(driveCid).toBe(expectedRawCid(downloaded))
    // The cleaned display title would have produced other bytes, and another CID.
    expect(driveCid).not.toBe(expectedRawCid('# Spec A\n\nCorps sans titre.'))
  })

  it('renders no IPFS control at all when the host does not opt in', () => {
    render(<DocsDriveExplorer {...explorerProps(undefined)} />)
    expect(screen.queryByTestId('drive-ipfs-strip')).toBeNull()
  })
})

describe('Workspace Drive · IPFS guard wiring', () => {
  const page: WorkspacePageRecord = {
    id: 'intro',
    title: 'Introduction',
    parentId: null,
    markdown: '# Introduction\n\nTexte public.',
    role: 'editor',
    updatedAt: '',
  }
  type DriveChannel = DriveWorkspaceContextValue['channels'][number]
  const PUBLIC_CHANNEL: DriveChannel = {
    id: 'general',
    label: 'général',
    kind: 'text',
    audience: 'all',
    denied: [],
  }
  const CHANNEL_DOCS = [
    {
      id: 'pub-doc',
      channelId: 'general',
      title: 'Charte  publique',
      content: 'Lisible par tous.',
    },
    { id: 'dm-doc', channelId: '!dm', title: 'Note directe', content: 'Entre nous.' },
    {
      id: 'secret-doc',
      channelId: 'secret',
      title: 'Plan restreint',
      content: 'Quelques membres.',
    },
    { id: 'bare-doc', channelId: 'bare', title: 'Sans métadonnées', content: 'Accès inconnu.' },
    { id: 'denied-doc', channelId: 'denied', title: 'Avec exclusions', content: 'Presque tous.' },
    { id: 'workspace-page:root', channelId: '', title: 'Racine', content: 'Page de l’espace.' },
  ] as const

  function contextFor(
    overrides: Partial<DriveWorkspaceContextValue> = {},
    channel: DriveChannel = PUBLIC_CHANNEL
  ): DriveWorkspaceContextValue {
    return {
      workspaceId: 'workspace',
      store: {
        getTimeline: () => [],
        getRoomBoundary: () => 'ordinary',
        getDirects: () => [{ roomId: '!dm', name: 'Direct', userIds: [], unread: 0 }],
      } as unknown as EspaceStoreLike,
      snapshot: {
        channels: new Map([
          ['general', { state: 'resolved', roomId: '!general' }],
          ['secret', { state: 'resolved', roomId: '!secret' }],
          ['bare', { state: 'resolved', roomId: '!bare' }],
          ['denied', { state: 'resolved', roomId: '!denied' }],
        ]),
        rooms: [],
      } as unknown as EspaceSnapshot,
      channels: [
        channel,
        {
          id: 'secret',
          label: 'restreint',
          kind: 'text',
          audience: 'listed',
          visibility: 'restricted',
        },
        // Core's member-facing list as it often arrives: no audience, no visibility.
        { id: 'bare', label: 'nu', kind: 'text' },
        { id: 'denied', label: 'exclusions', kind: 'text', audience: 'all', denied: ['user_1'] },
      ],
      documents: [],
      activeChannelId: 'general',
      roomBoundary: 'ordinary',
      isConfidential: false,
      requestedDocument: undefined,
      onOpenChannel: vi.fn(),
      onOpenDirect: vi.fn(),
      ...overrides,
    }
  }

  const renderDrive = (value: DriveWorkspaceContextValue | null) =>
    render(
      value ? (
        <DriveWorkspaceContext.Provider value={value}>
          <WorkspaceCollaborativeDocs localDocuments={[page]} />
        </DriveWorkspaceContext.Provider>
      ) : (
        <WorkspaceCollaborativeDocs localDocuments={[page]} />
      )
    )

  it('offers the opt-in in an affirmatively public channel and computes its page CID', async () => {
    const user = userEvent.setup()
    renderDrive(contextFor({ documents: [CHANNEL_DOCS[0]] }))
    const toggle = await screen.findByTestId('drive-ipfs-toggle')
    expect(toggle).toBeEnabled()
    await user.click(toggle)
    // A workspace-root page has no room attesting it is public: no CID, even here.
    expect(screen.queryByTestId('drive-ipfs-cid-intro')).toBeNull()
    await user.click(screen.getByTestId('drive-open-folder-virtual:channel-attachments'))
    await user.click(screen.getByTestId('drive-ipfs-cid-channel:pub-doc'))
    await waitFor(() =>
      expect(screen.getByTestId('drive-ipfs-cid')).toHaveTextContent(
        expectedRawCid('# Charte  publique\n\nLisible par tous.')
      )
    )
  })

  it('refuses CIDs for direct, restricted, unknown, excluding and workspace-root pages while a public room is active', async () => {
    const user = userEvent.setup()
    renderDrive(contextFor({ documents: [...CHANNEL_DOCS] }))
    await user.click(await screen.findByTestId('drive-ipfs-toggle'))
    await user.click(screen.getByTestId('drive-open-folder-virtual:channel-attachments'))
    for (const id of ['dm-doc', 'secret-doc', 'bare-doc', 'denied-doc', 'workspace-page:root']) {
      // Each page is listed, so its missing control is the refusal and not an absent row.
      expect(screen.getByTestId(`drive-doc-card-channel:${id}`)).toBeInTheDocument()
      expect(screen.queryByTestId(`drive-ipfs-cid-channel:${id}`)).toBeNull()
    }
    expect(screen.getByTestId('drive-ipfs-cid-channel:pub-doc')).toBeInTheDocument()
    await user.click(screen.getByTestId('drive-view-list'))
    expect(screen.queryByTestId('drive-list-ipfs-cid-channel:dm-doc')).toBeNull()
    expect(screen.queryByTestId('drive-list-ipfs-cid-channel:secret-doc')).toBeNull()
    expect(screen.getByTestId('drive-list-ipfs-cid-channel:pub-doc')).toBeInTheDocument()
  })

  it('gives the Drive CID and the .md download identical bytes for a title with two spaces and no H1', async () => {
    const user = userEvent.setup()
    const blobs: Blob[] = []
    vi.spyOn(URL, 'createObjectURL').mockImplementation((blob) => {
      blobs.push(blob as Blob)
      return 'blob:kodera-test'
    })
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => undefined)
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined)
    const spec = {
      id: 'spec',
      channelId: 'general',
      title: 'Spec  A',
      content: 'Corps sans titre.',
    }
    renderDrive(contextFor({ documents: [spec] }))
    await user.click(await screen.findByTestId('drive-ipfs-toggle'))
    await user.click(screen.getByTestId('drive-open-folder-virtual:channel-attachments'))
    await user.click(screen.getByTestId('drive-ipfs-cid-channel:spec'))
    const driveCid = (await screen.findByTestId('drive-ipfs-cid')).textContent

    await user.click(screen.getByTestId('drive-doc-card-channel:spec'))
    await user.click(await screen.findByTestId('docs-export-markdown'))
    expect(blobs).toHaveLength(1)
    const downloaded = await blobs[0]!.text()
    expect(downloaded).toBe('# Spec  A\n\nCorps sans titre.')
    expect(driveCid).toBe(expectedRawCid(downloaded))
  })

  it.each([
    ['without a Drive context', null],
    [
      'in a confidential channel',
      contextFor({ isConfidential: true, roomBoundary: 'confidential-unavailable' }),
    ],
    ['in a direct message (no active channel)', contextFor({ activeChannelId: undefined })],
    ['in a direct message room', contextFor({ activeChannelId: '!dm' })],
    [
      'in a public-looking channel whose room is a direct message',
      contextFor({
        snapshot: {
          channels: new Map([['general', { state: 'resolved', roomId: '!dm' }]]),
          rooms: [],
        } as unknown as EspaceSnapshot,
      }),
    ],
    ['at an unknown boundary', contextFor({ roomBoundary: 'unknown' })],
    ['when no boundary is known', contextFor({ roomBoundary: undefined })],
    [
      'when the active channel is not among the Drive channels',
      contextFor({ activeChannelId: 'elsewhere' }),
    ],
    // Core's member-facing serializer often sends neither field: that proves nothing.
    [
      'in a channel with no audience or visibility metadata',
      contextFor({}, { id: 'general', label: 'général', kind: 'text' }),
    ],
    [
      'in a channel whose only fact is an open visibility',
      contextFor({}, { id: 'general', label: 'général', kind: 'text', visibility: 'organisation' }),
    ],
    ['in a restricted channel', contextFor({}, { ...PUBLIC_CHANNEL, visibility: 'restricted' })],
    ['in a listed-audience channel', contextFor({}, { ...PUBLIC_CHANNEL, audience: 'listed' })],
    [
      'in an all-audience channel that does not say whom it denies',
      contextFor({}, { id: 'general', label: 'général', kind: 'text', audience: 'all' }),
    ],
    [
      'in an all-audience channel whose denied list is null',
      contextFor(
        {},
        {
          ...PUBLIC_CHANNEL,
          denied: null as unknown as readonly string[],
        }
      ),
    ],
    [
      'in an all-audience channel that still denies a member',
      contextFor({}, { ...PUBLIC_CHANNEL, denied: ['user_1'] }),
    ],
    [
      'in a channel carrying a confidential algorithm',
      contextFor({}, { ...PUBLIC_CHANNEL, confidential: 'io.kodera.mls.v1' }),
    ],
    [
      'in a channel flagged confidential',
      contextFor({}, { ...PUBLIC_CHANNEL, is_confidential: true }),
    ],
    [
      'in a channel flagged isConfidential',
      contextFor({}, { ...PUBLIC_CHANNEL, isConfidential: true }),
    ],
  ] as const)('refuses %s', async (_label, value) => {
    renderDrive(value)
    const toggle = await screen.findByTestId('drive-ipfs-toggle')
    expect(toggle).toBeDisabled()
    expect(screen.getByTestId('drive-ipfs-refused')).toHaveTextContent(copy.ipfsRefused)
  })

  it('refuses when a confidential collaboration policy is required, even at an ordinary boundary', async () => {
    render(
      <DriveWorkspaceContext.Provider value={contextFor()}>
        <WorkspaceCollaborativeDocs
          localDocuments={[page]}
          confidential={{ required: true, epoch: 1, cipher: null }}
        />
      </DriveWorkspaceContext.Provider>
    )
    expect(await screen.findByTestId('drive-ipfs-toggle')).toBeDisabled()
    expect(screen.getByTestId('drive-ipfs-refused')).toHaveTextContent(copy.ipfsRefused)
  })
})
