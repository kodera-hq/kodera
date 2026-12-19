import type { OrganisationRole } from '../../app/Sidebar'
import type { WorkspaceRoleProjection } from './roleProjection'
import { channelCreationMessages } from './channelCreationMessages'
import {
  holdTelemetryForConfidentialContext,
  isTelemetryConfidentiallyHeld,
} from '../../analytics/telemetry/consent'
import { readLastChannel, saveLastChannel } from './lastChannel'
import { track } from '../../analytics/track'
import { CanvasNavigation } from './canvasNavigation'
import { flushSync } from 'react-dom'
import { readLocalWorkspaceView } from './localWorkspaceView'
import { COMMUNITY_CATEGORIES } from '../docs/communityStructure'
import { developerDocsCopy } from '../docs/developerDocsMessages'
import { DEVELOPER_DOCS_URL } from '../docs/communityPreview'
import { WORKSPACE_COMMAND_EVENT, type WorkspaceCommand } from './WorkspaceMenu'
import { workspaceMenuCopy } from '../../i18n/catalogues/workspaceMenuMessages'
import { registerThemeShare, useActiveThemeShare } from './themeSharing'
import { ThemeStudioModal } from '../appearance/ThemeStudioModal'
import {
  createChannelDocsWorkspace,
  type ChannelDocsWorkspace,
  type ChannelDoc,
} from '../docs/channelDocsModel'
import type { WorkspaceCategory, WorkspaceChannel } from './workspace'
import { appliedTheme, themeMode } from '../../theme/theme'
import { useThemePreference } from '../../theme/useThemePreference'
import { Dialog } from '../../ui/Dialog/Dialog'
import { useQueryClient } from '@tanstack/react-query'
import { FirstRunOnboardingModal } from '../onboarding/FirstRunOnboardingModal'
import { HostingOfferPanel } from './HostingOfferPanel'
import { onboardingCopy } from '../onboarding/onboardingMessages'
// `/{org}/workspace` and `/{org}/workspace/{channelId}` (docs/specs/11-workspace.md): the
// organisation's workspace — its own surface beside the console, reached from the rail's
// « Messages » — once it exists, and, before it does, the setup state Core reports.
//
// Once it exists, the organisation's tenant says whether its homeserver does (quick-workspace
// SPEC W2): while the tenant is prepared, the channels are drawn greyed under « Votre espace se
// prépare » and nothing starts a Matrix sign-in; a stopped tenant is the failed state. The
// homeserver and the session are the tenant's, found from its slug, never the organisation's.
//
// The screen is the `workspace` route's own component and its two children draw nothing, so it
// stays mounted from one channel to the next: a collapsed category stays collapsed and the read is
// not repeated.

import { useParams, useRouter } from '@tanstack/react-router'
import {
  lazy,
  Suspense,
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
  type ReactNode,
} from 'react'
import type { WorkspacePageRecord } from '../docs/WorkspaceCollaborativeDocs'
import type { OmniboxCollectionDescriptor } from '../command-palette/omniboxIndex'
import {
  createDemoWorkspaceStore,
  isDemoActive,
  addCreatedDemoWorkspace,
  writeDemoView,
} from '../../app/interactiveDemo'
import type { EspaceStoreLike } from '../espace/EspaceLiveView'
import { isNamedProfile, safeDisplayName, type CanvasMode } from '../espace/liveViewModel'
import { cleanText } from '../../ui/safeText'
import { useTranslation } from 'react-i18next'
import { orgRoute } from '../../app/org-route'
import { useNarrowViewport } from '../../app/useNarrowViewport'
import { getMatrixSession, subscribeMatrixSession, type MatrixSession } from '../../auth/matrix'
import type { MessageKey } from '../../i18n'
import { Button } from '../../ui/Button/Button'
import { Drawer } from '../../ui/Drawer/Drawer'
import { InlineAlert } from '../../ui/InlineAlert/InlineAlert'
import { Skeleton } from '../../ui/Skeleton/Skeleton'
import { KoderaStageMark } from '../../ui/StageFrame/KoderaStageMark'
import { DocsWorkspacePanel } from '../docs/DocsWorkspacePanel'
import { EspaceLiveView } from '../espace/EspaceLiveView'
import { homeserverSlugFor } from '../espace/homeserver'
import { ChannelSidebar } from './ChannelSidebar'
import {
  espaceOffered,
  espaceSessionFor,
  OpenEspaceButton,
  OpenEspaceProblem,
  useAutoOpenEspace,
  useOpenEspace,
  updateEspaceExchangeTarget,
} from './OpenEspace'
import { useWorkspaceQuery, useWorkspaceTenantQuery } from './queries'
import { useChannelNavigation } from './useChannelNavigation'
import {
  ConfirmingOwnerState,
  FailedState,
  NotCreatedState,
  PreparingState,
  ReadyToCreateState,
} from './SetupState'
import {
  channelLabel,
  currentChannel,
  everyChannel,
  tenantPhase,
  welcomeChannel,
  withEveryRoomPending,
  workspaceView,
} from './workspace'
import type { Workspace, WorkspaceView } from './workspace'

/** What the screen's live region says for each state: its title. */
const STATE_TITLE: Record<WorkspaceView['kind'], MessageKey> = {
  preparing: 'console.workspace.setup.title-preparing',
  'confirming-owner': 'console.workspace.setup.title-confirming-owner',
  failed: 'console.workspace.setup.title-failed',
  'ready-to-create': 'console.workspace.setup.title-ready',
  'not-created': 'console.workspace.setup.title-not-created',
  workspace: 'console.workspace._.title',
}

function LoadingState() {
  const { t } = useTranslation()
  const label = t('console.common.a11y-loading')
  return (
    <div className="flex min-h-0 flex-1">
      <div className="material-panel flex w-shell-sidebar-width shrink-0 flex-col gap-3 border-r border-c-border-soft p-3 narrow:hidden">
        <Skeleton shape="block" label={label} />
        <Skeleton shape="text" />
        <Skeleton shape="text" />
      </div>
      <div className="kodera-stage flex flex-1 flex-col items-center justify-center gap-4 px-6 py-12 text-center narrow:p-6">
        <KoderaStageMark animated />
        <p className="stage-status stage-status-on">{label}</p>
      </div>
    </div>
  )
}

function ErrorState({ onRetry }: { onRetry: () => void }) {
  const { t } = useTranslation()
  return (
    <section className="kodera-stage flex flex-1 flex-col items-center justify-center gap-4 px-6 py-12 text-center narrow:px-0">
      <KoderaStageMark />
      <h1 className="text-lg font-semibold text-c-ink">{t('console.workspace._.title')}</h1>
      <InlineAlert kind="error" className="max-w-[420px] text-left">
        {t('console.common.error-unavailable')}
      </InlineAlert>
      <Button variant="secondary" onClick={onRetry}>
        {t('console.common.action-retry')}
      </Button>
    </section>
  )
}

interface ReadyWorkspaceProps {
  org: string
  organisationName: string
  workspace: Workspace
  channelId: string | undefined
  /** The tenant's slug, from which its homeserver is found; none without a tenant. */
  serverSlug: string | undefined
  matrixSessionExchangeUrl?: string | null | undefined
  tenantId?: string | undefined
  /** The tenant's homeserver is still being prepared: nothing can be opened yet. */
  preparing: boolean
  actions: ReactNode
}

/**
 * The workspace's own layout: the channel column on the left, the conversation beside it. The
 * conversation comes first in the document, so its `h1` precedes the column's `h2`; the column is
 * moved to the left visually (`order-first`). Room is kept for what arrives later: a contextual
 * side panel (thread, members) to the right of the conversation, and the audio dock at the foot
 * of the channel column.
 */
function ReadyWorkspace({
  org,
  organisationName,
  workspace,
  channelId,
  serverSlug,
  matrixSessionExchangeUrl,
  tenantId,
  preparing,
  actions,
}: ReadyWorkspaceProps) {
  const { t } = useTranslation()
  // Without a Matrix session, the layout only, and the way into the live workspace where this
  // deployment names a matrix domain and the tenant's homeserver exists.
  // `''` is no tenant slug and resolves nothing; `open` is reached only when `offered` holds.
  const espace = useOpenEspace(serverSlug ?? '', matrixSessionExchangeUrl, tenantId)
  const offered = espaceOffered() && serverSlug !== undefined && !preparing
  // A first sign-in from the workspace's own address lands in #welcome, once its room exists.
  const welcome = channelId === undefined ? welcomeChannel(workspace) : undefined
  const returnTo =
    welcome === undefined
      ? undefined
      : `/${encodeURIComponent(org)}/workspace/${encodeURIComponent(welcome.id)}`
  // The automatic start counts as opening from the first draw: no invitation to open the messages
  // is drawn on a page that is about to leave for them.
  const opening = useAutoOpenEspace(espace, offered, returnTo) || espace.opening
  const narrow = useNarrowViewport()
  const [drawerOpen, setDrawerOpen] = useState(false)
  const heading = useRef<HTMLHeadingElement>(null)
  // Where the drawer sends focus as it closes: its trigger (Radix's own behaviour, while this is
  // empty), or the channel's heading when a channel was chosen. The heading is the element
  // `RouteFocus` focuses after the navigation, so the two agree instead of competing.
  const returnFocusTo = useRef<HTMLElement | null>(null)
  const channel = currentChannel(workspace, channelId)
  const currentId = channel?.id

  function openDrawer(open: boolean) {
    if (open) returnFocusTo.current = null
    setDrawerOpen(open)
  }

  function chooseInDrawer() {
    returnFocusTo.current = heading.current
    setDrawerOpen(false)
  }

  const sidebar = (variant: 'column' | 'drawer') => (
    <ChannelSidebar
      org={org}
      organisationName={organisationName}
      workspace={preparing ? withEveryRoomPending(workspace) : workspace}
      currentId={currentId}
      variant={variant}
      actionSlot={actions}
      {...(variant === 'drawer' ? { onNavigate: chooseInDrawer } : {})}
    />
  )

  const drawer = narrow ? (
    <Drawer
      open={drawerOpen}
      onOpenChange={openDrawer}
      side="bottom"
      title={t('console.workspace.sidebar.title')}
      closeLabel={t('console.common.action-close')}
      returnFocusTo={returnFocusTo}
      trigger={
        <Button variant="secondary" size="sm" className="shrink-0">
          {t('console.workspace.sidebar.title')}
        </Button>
      }
    >
      <div className="max-h-full overflow-y-auto pt-2 pb-4">{sidebar('drawer')}</div>
    </Drawer>
  ) : null

  return (
    <div className="flex min-h-0 flex-1 narrow:flex-col">
      <section className="flex min-h-0 min-w-0 flex-1 flex-col gap-4 overflow-y-auto bg-c-surface px-6 py-5 narrow:bg-transparent narrow:p-0">
        <header className="flex items-center gap-3 border-b border-c-border-soft pb-4">
          <div className="flex min-w-0 flex-1 flex-col gap-1">
            {channel === null || channel === undefined ? (
              <h1
                ref={heading}
                tabIndex={-1}
                data-route-heading=""
                className="text-lg font-semibold text-c-ink"
              >
                {t(
                  channel === null
                    ? 'console.workspace.channel.title-not-found'
                    : 'console.workspace._.title'
                )}
              </h1>
            ) : (
              <h1
                ref={heading}
                tabIndex={-1}
                data-route-heading=""
                className="flex min-w-0 items-center gap-2 text-lg font-semibold text-c-ink"
              >
                <span aria-hidden="true" className="font-mono font-medium text-c-ink-3">
                  #
                </span>
                <span className="min-w-0 truncate">{channelLabel(channel, t)}</span>
              </h1>
            )}
            {channel !== null && channel !== undefined && channel.topic !== '' ? (
              <p className="text-sm text-c-ink-3">{channel.topic}</p>
            ) : null}
          </div>
          {drawer}
        </header>
        {preparing ? (
          // The screen's live region already says the state's title; this is its detail.
          <InlineAlert kind="info" inLiveRegion>
            {t('console.workspace.setup.banner-preparing')}
          </InlineAlert>
        ) : null}
        {offered ? <OpenEspaceProblem entry={espace} /> : null}
        {preparing || (channel === null && !offered) ? null : (
          <div className="kodera-stage flex flex-1 flex-col items-center justify-center gap-5 py-12">
            <KoderaStageMark animated={opening} />
            <p
              className={
                opening
                  ? 'stage-status stage-status-on max-w-shell-dock-width text-center'
                  : 'max-w-shell-dock-width text-center text-sm text-c-ink-3'
              }
            >
              {t(
                !offered
                  ? 'console.workspace.channel.body-empty'
                  : opening
                    ? 'console.workspace.channel.body-opening'
                    : 'console.workspace.channel.body-open'
              )}
            </p>
            {offered ? <OpenEspaceButton entry={espace} size="md" opening={opening} /> : null}
          </div>
        )}
      </section>
      {narrow ? null : sidebar('column')}
    </div>
  )
}

const LazyWorkspaceCollaborativeDocs = lazy(() => import('../docs/WorkspaceCollaborativeDocs'))
const LazyExtensionsCatalogPanel = lazy(() =>
  import('../extensions/ExtensionsCatalogPanel').then((module) => ({
    default: module.ExtensionsCatalogPanel,
  }))
)
const LazyChannelCreateDialog = lazy(() =>
  import('./ChannelCreateDialog').then((module) => ({ default: module.ChannelCreateDialog }))
)

const LazyChannelManageDialog = lazy(() =>
  import('./ChannelManageDialog').then((module) => ({ default: module.ChannelManageDialog }))
)
const LazyLiveWorkspaceRoles = lazy(() => import('./LiveWorkspaceRoles'))

const demoWorkspaceViews = new WeakMap<
  EspaceStoreLike,
  {
    channels: Record<string, WorkspaceChannel[]>
    docs: ChannelDocsWorkspace
    pages: readonly WorkspacePageRecord[]
  }
>()

interface LiveWorkspaceProps {
  organisationId: string
  org: string
  organisationName: string
  workspace: Workspace
  channelId: string | undefined
  session?: MatrixSession
  store?: EspaceStoreLike
  actions: ReactNode
  /** The tenant's slug: « Se reconnecter » signs in to its homeserver again. */
  serverSlug: string
  matrixSessionExchangeUrl?: string | null | undefined
  tenantId?: string | undefined
  /** The name the console's own account carries; the live view names the member with it when
   * neither this browser nor the homeserver holds one. */
  accountName?: string | undefined
  ownerId?: string | undefined
  membershipId?: string | undefined
  membershipRole?: OrganisationRole | undefined
  membershipActive?: boolean | undefined
}

/**
 * The live workspace, wired to the address and to the sign-in: a channel chosen in it becomes the
 * address (the channel route draws nothing, so the screen stays mounted), and « Se reconnecter »
 * runs the same sign-in as « Ouvrir les messages ».
 */
function LiveWorkspace({
  organisationId,
  org,
  organisationName,
  workspace,
  channelId,
  session,
  store,
  actions,
  serverSlug,
  matrixSessionExchangeUrl,
  tenantId,
  accountName,
  ownerId,
  membershipId,
  membershipActive,
  membershipRole,
}: LiveWorkspaceProps) {
  const { t, i18n } = useTranslation()
  const communityCopy = developerDocsCopy(i18n.resolvedLanguage)
  const [localChannels, setLocalChannels] = useState<Record<string, WorkspaceChannel[]>>(() =>
    store
      ? (demoWorkspaceViews.get(store)?.channels ??
        readLocalWorkspaceView(`${org}:${workspace.id}`).channels)
      : {}
  )
  const [createCategory, setCreateCategory] = useState<WorkspaceCategory | null | undefined>(
    undefined
  )
  const [createdChannelId, setCreatedChannelId] = useState<string>()
  const [manageChannelId, setManageChannelId] = useState<string | null>(null)
  const [workspaceRoles, setWorkspaceRoles] = useState<WorkspaceRoleProjection>()
  const queryClient = useQueryClient()
  const administrator = membershipRole === 'org_owner' || membershipRole === 'org_admin'
  const creation = useRef<{
    signature: string
    key: string
    channelId?: string
    createdDraft?: { category_id: string | null; name: string; topic: string }
    needsRestriction?: boolean
  } | null>(null)
  const [docsWorkspace, setDocsWorkspace] = useState(() =>
    store
      ? (demoWorkspaceViews.get(store)?.docs ??
        readLocalWorkspaceView(`${org}:${workspace.id}`, store.getInitialDocuments?.()).docs)
      : createChannelDocsWorkspace()
  )
  const [workspacePages, setWorkspacePages] = useState<readonly WorkspacePageRecord[]>(() =>
    store
      ? (demoWorkspaceViews.get(store)?.pages ??
        readLocalWorkspaceView(`${org}:${workspace.id}`).pages)
      : []
  )
  useEffect(() => {
    if (store) {
      const value = { channels: localChannels, docs: docsWorkspace, pages: workspacePages }
      demoWorkspaceViews.set(store, value)
      if (isDemoActive(org)) writeDemoView(`${org}:${workspace.id}`, value)
    }
  }, [store, org, workspace.id, localChannels, docsWorkspace, workspacePages])
  const liveWorkspace = useMemo(
    () => ({
      ...workspace,
      categories: workspace.categories.map((category) => ({
        ...category,
        channels: [...category.channels, ...(localChannels[category.id] ?? [])],
      })),
    }),
    [workspace, localChannels]
  )
  const categoryDescriptions =
    isDemoActive(org) && org === 'community'
      ? Object.fromEntries(
          workspace.categories.map((category) => {
            const definition = COMMUNITY_CATEGORIES.find((item) => item.name === category.name)
            return [category.id, definition ? communityCopy[definition.audience] : '']
          })
        )
      : undefined
  const userId = session?.userId ?? store?.getUserId() ?? ''
  const unnamed = t('console.workspace.members.unnamed')
  const heldRoomName = store
    ?.getSnapshot()
    .rooms.flatMap((room) => (room.names?.[userId] === undefined ? [] : [room.names[userId]]))[0]
  const preferredName = [store?.getOwnProfile?.()?.displayName, heldRoomName, accountName].find(
    (candidate) => isNamedProfile(cleanText(candidate, 80), userId)
  )
  const currentUserName =
    userId === '' && preferredName === undefined
      ? 'Member'
      : safeDisplayName(preferredName ?? accountName, userId, unnamed)
  const [canvas, setCanvasState] = useState<CanvasMode>(() =>
    new URLSearchParams(window.location.search).has('document') ? 'docs' : 'chat'
  )
  const [canvasRequestKey, setCanvasRequestKey] = useState(0)
  const [canvasNavigation] = useState(
    () =>
      new CanvasNavigation((mode) => flushSync(() => setCanvasState(mode)), {
        start:
          typeof document.startViewTransition === 'function'
            ? (update) => document.startViewTransition(update)
            : undefined,
        initialMode: canvas,
        reducedMotion: () => window.matchMedia('(prefers-reduced-motion: reduce)').matches,
      })
  )
  const setCanvas = useCallback(
    (mode: CanvasMode, telemetryAllowed = true) => {
      if (mode === 'files' || mode === 'docs') setCanvasRequestKey((key) => key + 1)
      canvasNavigation.change(mode, telemetryAllowed)
    },
    [canvasNavigation]
  )
  useEffect(() => () => canvasNavigation.dispose(), [canvasNavigation])
  const [activeWorkspacePageId, setActiveWorkspacePageId] = useState<string | undefined>(
    () => new URLSearchParams(window.location.search).get('document') ?? undefined
  )
  const [docsSurface, setDocsSurface] = useState<{
    readonly key: number
    readonly surface: 'drive' | 'blocks' | 'core-collections'
  }>({ key: 0, surface: 'drive' })
  const omniboxCollections = useMemo<readonly OmniboxCollectionDescriptor[]>(
    () => [
      ...workspacePages.map((page) => ({
        id: `workspace-page:${page.id}`,
        title: page.title,
        content: page.markdown,
        propertiesText: `${page.role} ${page.updatedAt}`,
        cacheKey: page,
      })),
      ...docsWorkspace.docs.map((doc) => ({
        id: doc.id,
        title: doc.title,
        content: doc.content,
        ...(doc.role ? { propertiesText: doc.role } : {}),
        cacheKey: doc,
      })),
    ],
    [workspacePages, docsWorkspace.docs]
  )
  const channel = channelId
    ? liveWorkspace.categories
        .flatMap((category) => category.channels)
        .concat(liveWorkspace.uncategorised_channels)
        .find((entry) => entry.id === channelId)
    : currentChannel(liveWorkspace, channelId)
  const selectedChannelId = channel?.id
  const selectedChannelKind = channel?.kind
  useEffect(() => {
    if (selectedChannelId && !channel?.is_confidential && !isTelemetryConfidentiallyHeld())
      track('channel_opened', { kind: selectedChannelKind === 'audio' ? 'voice' : 'chat' })
  }, [selectedChannelId, selectedChannelKind, channel?.is_confidential])
  const navigation = useChannelNavigation(org)
  const espace = useOpenEspace(serverSlug, matrixSessionExchangeUrl, tenantId)
  const router = useRouter()
  const onArchivedChannel = useCallback(
    async (archivedId: string) => {
      if (archivedId !== (channelId ?? channel?.id)) return
      const remaining = {
        ...liveWorkspace,
        categories: liveWorkspace.categories.map((category) => ({
          ...category,
          channels: category.channels.filter((entry) => entry.id !== archivedId),
        })),
        uncategorised_channels: liveWorkspace.uncategorised_channels.filter(
          (entry) => entry.id !== archivedId
        ),
      }
      const next =
        welcomeChannel(remaining) ??
        everyChannel(remaining).find(
          (entry) => entry.lifecycle === 'active' && entry.kind === 'text'
        )
      if (next) await navigation.onNavigateChannel(next.id)
      else await router.navigate({ to: '/$org/workspace', params: { org } })
    },
    [channelId, channel?.id, liveWorkspace, navigation, router, org]
  )
  useEffect(() => {
    const archived = (event: Event) => {
      if (event instanceof CustomEvent && typeof event.detail?.channelId === 'string')
        void onArchivedChannel(event.detail.channelId)
    }
    window.addEventListener('kodera:workspace-channel-archived', archived)
    return () => window.removeEventListener('kodera:workspace-channel-archived', archived)
  }, [onArchivedChannel])
  useEffect(() => {
    const command = (event: Event) => {
      if (event instanceof CustomEvent && event.detail === 'developer') {
        window.open(DEVELOPER_DOCS_URL, '_blank', 'noopener,noreferrer')
      }
    }
    window.addEventListener(WORKSPACE_COMMAND_EVENT, command)
    return () => window.removeEventListener(WORKSPACE_COMMAND_EVENT, command)
  }, [setCanvas])
  useEffect(() => {
    if (!channel || channel.kind !== 'text' || !store) return
    const room = store.getSnapshot().channels.get(channel.id)
    if (room?.state !== 'resolved') return
    return registerThemeShare(async (name, code) => {
      await store.send(room.roomId, `${name}\n${code}`)
    })
  }, [channel, store])

  return (
    <>
      {!store ? (
        <Suspense fallback={null}>
          <LazyLiveWorkspaceRoles organisationId={organisationId} onChange={setWorkspaceRoles} />
        </Suspense>
      ) : null}
      {espace.problem === undefined ? null : (
        <div className="px-6 pt-4 narrow:px-0">
          <OpenEspaceProblem entry={espace} />
        </div>
      )}
      <EspaceLiveView
        categoryDescriptions={categoryDescriptions}
        org={org}
        organisationName={organisationName}
        workspace={liveWorkspace}
        channelId={channelId}
        membershipRole={membershipRole}
        workspaceRoles={workspaceRoles}
        {...(!store ? { onManageChannel: setManageChannelId } : {})}
        {...(session ? { session } : {})}
        {...(store ? { store } : {})}
        {...(accountName === undefined ? {} : { accountName })}
        {...(ownerId === undefined ? {} : { ownerId })}
        {...(membershipId === undefined ? {} : { membershipId })}
        {...(membershipActive === undefined ? {} : { membershipActive })}
        focusedDocs={canvas === 'docs' || canvas === 'files'}
        documents={[
          ...docsWorkspace.docs,
          ...workspacePages.map((page): ChannelDoc => ({
            id: `workspace-page:${page.id}`,
            channelId: '',
            title: page.title,
            content: page.markdown,
            parentId: page.parentId,
            role: page.role,
          })),
        ]}
        collections={omniboxCollections}
        onOpenCollection={(itemId: string) => {
          if (itemId === 'surface:collections') {
            setDocsSurface((prev) => ({ key: prev.key + 1, surface: 'core-collections' }))

            canvasNavigation.change('docs')
            return
          }
          if (itemId.startsWith('workspace-page:')) {
            setActiveWorkspacePageId(itemId.slice('workspace-page:'.length))
            setDocsSurface((prev) => ({ key: prev.key + 1, surface: 'blocks' }))

            canvasNavigation.change('docs')
            return
          }
          const matchedDoc = docsWorkspace.docs.find((doc) => doc.id === itemId)
          if (!matchedDoc) return
          setActiveWorkspacePageId(`channel:${matchedDoc.id}`)
          setDocsSurface((prev) => ({ key: prev.key + 1, surface: 'blocks' }))
          setDocsWorkspace((prev) => ({
            ...prev,
            selectedByChannel: { ...prev.selectedByChannel, [matchedDoc.channelId]: matchedDoc.id },
          }))

          canvasNavigation.change(
            'docs',
            !everyChannel(liveWorkspace).some(
              (entry) => entry.id === matchedDoc.channelId && entry.is_confidential
            )
          )
          if (matchedDoc.channelId && matchedDoc.channelId !== channel?.id) {
            void navigation.onNavigateChannel(matchedDoc.channelId)
          }
        }}
        onOpenDocument={(doc: ChannelDoc) => {
          if (doc.id.startsWith('workspace-page:')) {
            setActiveWorkspacePageId(doc.id.slice('workspace-page:'.length))
            setDocsSurface((prev) => ({ key: prev.key + 1, surface: 'blocks' }))

            canvasNavigation.change('docs')
            return
          }
          setActiveWorkspacePageId(`channel:${doc.id}`)
          setDocsSurface((prev) => ({ key: prev.key + 1, surface: 'blocks' }))
          setDocsWorkspace((prev) => ({
            ...prev,
            selectedByChannel: { ...prev.selectedByChannel, [doc.channelId]: doc.id },
          }))

          canvasNavigation.change(
            'docs',
            !everyChannel(liveWorkspace).some(
              (entry) => entry.id === doc.channelId && entry.is_confidential
            )
          )
          if (doc.channelId !== channel?.id) void navigation.onNavigateChannel(doc.channelId)
        }}
        canvasRequestKey={canvasRequestKey}
        onUpdateChannelDocument={(channelId, id, patch) => {
          setDocsWorkspace((prev) => ({
            ...prev,
            docs: prev.docs.map((doc) =>
              doc.id === id && doc.channelId === channelId ? { ...doc, ...patch } : doc
            ),
          }))
        }}
        activeCanvasMode={canvas}
        onChangeCanvasMode={setCanvas}
        organisationActionSlot={actions}
        {...(store?.addChannel || (!store && administrator)
          ? { onCreateInCategory: setCreateCategory }
          : {})}
        sidebarActionSlot={
          !store &&
          ((administrator && workspace.categories.length === 0) ||
            workspace.allow_member_channel_creation === true) ? (
            <Button
              variant="secondary"
              size="sm"
              onClick={() => {
                creation.current = null
                setCreatedChannelId(undefined)
                setCreateCategory(null)
              }}
            >
              {channelCreationMessages[i18n.resolvedLanguage === 'en' ? 'en' : 'fr'].create}
            </Button>
          ) : undefined
        }
        docsCanvasSlot={
          channel ? (
            <DocsWorkspacePanel
              key={channel.id}
              workspacePagesSlot={
                <Suspense
                  fallback={
                    <p className="p-4 text-sm text-c-ink-2">
                      {t('console.docs.collab.editor-loading')}
                    </p>
                  }
                >
                  <LazyWorkspaceCollaborativeDocs
                    org={org}
                    surfaceRequestKey={docsSurface.key}
                    initialSurface={docsSurface.surface}
                    {...(store
                      ? {
                          localDocuments: workspacePages,
                          onLocalDocumentsChange: setWorkspacePages,
                        }
                      : { organisationId })}
                    currentUser={{
                      id: userId || 'member',
                      name: currentUserName,
                    }}
                    activeDocumentId={activeWorkspacePageId}
                    onActiveDocumentChange={setActiveWorkspacePageId}
                    onDocumentsLoaded={setWorkspacePages}
                  />
                </Suspense>
              }
              tenantSlug={serverSlug}
              channelId={channel.id}
              channelName={channel.name}
            />
          ) : null
        }
        {...navigation}
        onNavigateChannel={(nextChannelId) => {
          // A channel click is also a canvas choice, even when the route is unchanged.
          canvasNavigation.change(
            'chat',
            !everyChannel(liveWorkspace).some(
              (entry) => entry.id === nextChannelId && entry.is_confidential
            )
          )
          return navigation.onNavigateChannel(nextChannelId)
        }}
        {...(store ? {} : { onReconnect: () => void espace.open() })}
      />
      {manageChannelId !== null ? (
        <Suspense fallback={null}>
          <LazyChannelManageDialog
            organisationId={organisationId}
            channelId={manageChannelId}
            onClose={() => setManageChannelId(null)}
            onArchived={onArchivedChannel}
          />
        </Suspense>
      ) : null}
      {createCategory !== undefined ? (
        <Suspense fallback={null}>
          <LazyChannelCreateDialog
            open
            category={createCategory}
            live={!store}
            canAdminister={administrator}
            existingNames={everyChannel(liveWorkspace)
              .filter((item) => item.id !== createdChannelId)
              .map((item) => item.name)}
            onClose={() => {
              const abandoned =
                creation.current?.needsRestriction && creation.current.channelId
                  ? creation.current.channelId
                  : undefined
              setCreateCategory(undefined)
              creation.current = null
              setCreatedChannelId(undefined)
              if (abandoned && !store) {
                void import('./structureApi')
                  .then((api) => api.archiveWorkspaceChannel(organisationId, abandoned))
                  .finally(() =>
                    Promise.all([
                      queryClient.invalidateQueries({ queryKey: ['workspace', organisationId] }),
                      queryClient.invalidateQueries({
                        queryKey: ['workspace-iam', organisationId],
                      }),
                    ])
                  )
              }
            }}
            onCreate={async (name, kind, options) => {
              if (!store) {
                const api = await import('./structureApi')
                const draft = {
                  category_id: administrator ? (createCategory?.id ?? null) : null,
                  name,
                  kind,
                  topic: options.topic,
                  confidential: administrator && options.confidential === true,
                }
                const signature = JSON.stringify({ ...draft, access: options.access })
                if (!creation.current?.channelId && creation.current?.signature !== signature)
                  creation.current = { signature, key: crypto.randomUUID() }
                const intention = creation.current!
                if (!intention.channelId) {
                  try {
                    const created = await api.createWorkspaceChannel(
                      organisationId,
                      draft,
                      intention.key
                    )
                    intention.channelId = created.id
                    intention.createdDraft = {
                      category_id: draft.category_id,
                      name: draft.name,
                      topic: draft.topic,
                    }
                    intention.needsRestriction = administrator && options.access === 'invite'
                    setCreatedChannelId(created.id)
                  } catch (error) {
                    if (api.isFinalStructureFailure(error)) creation.current = null
                    throw error
                  }
                } else if (
                  intention.createdDraft &&
                  (intention.createdDraft.name !== draft.name ||
                    intention.createdDraft.topic !== draft.topic ||
                    intention.createdDraft.category_id !== draft.category_id)
                ) {
                  const admin = await api.getWorkspaceAdministration(organisationId)
                  const current = [
                    ...admin.categories.flatMap((category) => category.channels),
                    ...admin.uncategorised_channels,
                  ].find((entry) => entry.id === intention.channelId)
                  if (current) {
                    await api.patchWorkspaceChannel(
                      organisationId,
                      intention.channelId,
                      {
                        name: draft.name,
                        topic: draft.topic,
                        category_id: draft.category_id,
                      },
                      current.etag
                    )
                    intention.createdDraft = {
                      category_id: draft.category_id,
                      name: draft.name,
                      topic: draft.topic,
                    }
                  }
                }
                intention.needsRestriction = administrator && options.access === 'invite'
                if (administrator && options.access === 'invite') {
                  const access = await api.getChannelAccess(organisationId, intention.channelId)
                  await api.patchChannelAccess(
                    organisationId,
                    intention.channelId,
                    {
                      mode: 'explicit',
                      policy: {
                        ...access,
                        visibility: 'restricted',
                        allow_members: membershipId
                          ? [...new Set([...access.allow_members, membershipId])]
                          : access.allow_members,
                      },
                    },
                    access.etag
                  )
                  intention.needsRestriction = false
                }
                await Promise.all([
                  queryClient.invalidateQueries({ queryKey: ['workspace', organisationId] }),
                  queryClient.invalidateQueries({ queryKey: ['workspace-iam', organisationId] }),
                ])
                setCreateCategory(undefined)
                creation.current = null
                setCreatedChannelId(undefined)
                setCanvas('chat')
                await navigation.onNavigateChannel(intention.channelId)
                return
              }
              if (!createCategory) return
              const created: WorkspaceChannel & { access: 'members' | 'invite' } = {
                id: `local-${crypto.randomUUID()}`,
                name,
                kind,
                topic: options.topic,
                access: options.access,
                template_key: null,
                lifecycle: 'active',
                is_confidential: kind === 'text' && options.confidential === true,
                room_state: 'ready',
              }
              store?.addChannel?.(created)
              setLocalChannels((previous) => ({
                ...previous,
                [createCategory.id]: [...(previous[createCategory.id] ?? []), created],
              }))
              setCreateCategory(undefined)
              setCanvas('chat')
              void navigation.onNavigateChannel(created.id)
            }}
          />
        </Suspense>
      ) : null}
    </>
  )
}

/** Demo store instances retain their local work while switching workspaces. */
function DemoWorkspace(props: Omit<LiveWorkspaceProps, 'session' | 'store'>) {
  const [store] = useState(() => createDemoWorkspaceStore(props.org, props.workspace))
  if (!store) return null
  return <LiveWorkspace {...props} store={store} />
}

/** The tenant's Matrix session, with the slug it belongs to; none while its homeserver is being
 * prepared, and none without a tenant. */
function liveEntry(serverSlug: string | undefined, preparing: boolean) {
  if (serverSlug === undefined || preparing) return undefined
  const session = espaceSessionFor(serverSlug)
  return session === undefined ? undefined : { serverSlug, session }
}

export function WorkspaceScreen() {
  useSyncExternalStore(subscribeMatrixSession, getMatrixSession, getMatrixSession)
  const shareTheme = useActiveThemeShare()
  const [onboardingOpen, setOnboardingOpen] = useState(false)
  const [connectorsOpen, setConnectorsOpen] = useState(false)
  const [hostingOpen, setHostingOpen] = useState(false)
  const [studioOpen, setStudioOpen] = useState(false)
  const router = useRouter()
  const { preference, choose } = useThemePreference()
  const queryClient = useQueryClient()
  const { t, i18n } = useTranslation()
  const { me, membership } = orgRoute.useLoaderData()
  const { org } = orgRoute.useParams()
  const params = useParams({ strict: false }) as { channelId?: string }
  const copy = onboardingCopy(i18n.resolvedLanguage)
  const menuCopy = workspaceMenuCopy(i18n.resolvedLanguage)
  useEffect(() => {
    const refresh = (event: Event) => {
      if (event instanceof CustomEvent && event.detail?.slug === org) {
        void queryClient.invalidateQueries({ queryKey: ['workspace', membership.organisation.id] })
        void queryClient.invalidateQueries({
          queryKey: ['workspace-tenant', membership.organisation.id],
        })
      }
    }
    window.addEventListener('kodera:workspace-claimed', refresh)
    return () => window.removeEventListener('kodera:workspace-claimed', refresh)
  }, [org, membership.organisation.id, queryClient])
  const organisationId = membership.organisation.id
  const organisationName = membership.organisation.name
  const query = useWorkspaceQuery(organisationId)
  const tenantQuery = useWorkspaceTenantQuery(organisationId)
  // Until the tenant policy is known, saved consent must not start collection.
  useLayoutEffect(() => {
    if (tenantQuery.data === undefined || query.data === undefined)
      return holdTelemetryForConfidentialContext()
  }, [tenantQuery.data, query.data])
  const savedChannel = readLastChannel(org, me.id)
  const availableChannels = useMemo(
    () =>
      query.data?.workspace
        ? [
            ...query.data.workspace.categories.flatMap((category) => category.channels),
            ...query.data.workspace.uncategorised_channels,
          ]
        : [],
    [query.data]
  )
  const restoredChannelId =
    params.channelId ??
    availableChannels.find(
      (channel) => channel.id === savedChannel && channel.lifecycle !== 'archived'
    )?.id
  useEffect(() => {
    if (restoredChannelId && availableChannels.some((channel) => channel.id === restoredChannelId))
      saveLastChannel(org, me.id, restoredChannelId)
  }, [org, me.id, restoredChannelId, availableChannels])
  const addressedChannel =
    query.data?.workspace === undefined
      ? undefined
      : restoredChannelId !== undefined
        ? everyChannel(query.data.workspace).find((channel) => channel.id === restoredChannelId)
        : currentChannel(query.data.workspace, undefined)
  const confidentialChannel = addressedChannel?.is_confidential === true
  useLayoutEffect(() => {
    if (confidentialChannel) return holdTelemetryForConfidentialContext()
  }, [confidentialChannel])
  const tenant = tenantQuery.data
  const phase = tenant === undefined || tenant === null ? undefined : tenantPhase(tenant.status)
  const read = query.data === undefined ? undefined : workspaceView(query.data.workspace)
  // Only the owner is the one being confirmed; to anyone else it is setup still under way. A
  // stopped tenant is a stopped setup: an operator acts first.
  const view: WorkspaceView | undefined =
    read?.kind === 'confirming-owner' && membership.role !== 'org_owner'
      ? { kind: 'preparing' }
      : read?.kind === 'workspace' && phase === 'failed'
        ? { kind: 'failed' }
        : read
  // The workspace is drawn once the tenant is known, so nothing is offered, or started, before it
  // is known whether its homeserver exists.
  const awaitingTenant = view?.kind === 'workspace' && tenant === undefined
  const preparing = view?.kind === 'workspace' && phase === 'preparing'
  // The same resolution governs the canvas and commands that require a live conversation.
  const serverSlug =
    phase === 'closed'
      ? undefined
      : homeserverSlugFor({
          tenantSlug: tenant?.slug,
          sharedRealm: membership.shared_realm,
          organisationRealm: membership.organisation.realm,
        })
  useLayoutEffect(() => {
    if (serverSlug === undefined) return
    updateEspaceExchangeTarget(serverSlug, tenant?.matrix_session_exchange_url, tenant?.id)
    return () => updateEspaceExchangeTarget(serverSlug, undefined)
  }, [serverSlug, tenant?.matrix_session_exchange_url, tenant?.id])
  const live = liveEntry(serverSlug, preparing)
  const hasLiveWorkspace =
    view?.kind === 'workspace' &&
    !awaitingTenant &&
    ((isDemoActive(org) && serverSlug !== undefined && !preparing) || live !== undefined)

  useEffect(() => {
    const command = (event: Event) => {
      if (!(event instanceof CustomEvent)) return
      const action = event.detail as WorkspaceCommand
      if (action === 'configure') setOnboardingOpen(true)
      if (action === 'extensions') setConnectorsOpen(true)
      if (action === 'hosting') setHostingOpen(true)
      if (action === 'studio') setStudioOpen(true)
      if (action === 'developer' && !hasLiveWorkspace)
        window.open(DEVELOPER_DOCS_URL, '_blank', 'noopener,noreferrer')
    }
    window.addEventListener(WORKSPACE_COMMAND_EVENT, command)
    return () => window.removeEventListener(WORKSPACE_COMMAND_EVENT, command)
  }, [hasLiveWorkspace])

  // The account's own name, as the shell's menu draws it: a person's name, never Core's person id.
  // An address stands in for one where the account carries no name, its local part only.
  const accountName = me.display_name?.trim() || me.email.split('@')[0] || undefined

  const configureAction =
    membership.role === 'org_owner' ? (
      <Button variant="secondary" size="sm" onClick={() => setOnboardingOpen(true)}>
        {copy.configure}
      </Button>
    ) : null
  const actions = null

  let content
  if (query.data === undefined || view === undefined) {
    content = query.isError ? <ErrorState onRetry={() => void query.refetch()} /> : <LoadingState />
  } else if (awaitingTenant) {
    content = tenantQuery.isError ? (
      <ErrorState onRetry={() => void tenantQuery.refetch()} />
    ) : (
      <LoadingState />
    )
  } else {
    switch (view.kind) {
      case 'preparing':
        content = <PreparingState organisationName={organisationName} />
        break
      case 'confirming-owner':
        content = <ConfirmingOwnerState organisationName={organisationName} />
        break
      case 'not-created':
        content = <NotCreatedState organisationName={organisationName} />
        break
      case 'failed':
        content = (
          <FailedState
            org={org}
            organisationName={organisationName}
            // The workspace read's id only when that read is the one that said it stopped.
            requestId={read?.kind === 'failed' ? query.data.requestId : undefined}
          />
        )
        break
      case 'ready-to-create':
        content = (
          <div className="flex min-h-0 flex-1 flex-col">
            <div className="flex justify-end px-6 pt-4">{configureAction}</div>
            <ReadyToCreateState
              organisationId={organisationId}
              organisationName={organisationName}
            />
          </div>
        )
        break
      case 'workspace': {
        // Only this tenant's session: the Console keeps one, from the last organisation opened,
        // and another's would show that organisation's rooms here. None while the homeserver is
        // being prepared.
        // A closed tenant's homeserver is no more one to sign in to than a missing one's.
        content =
          isDemoActive(org) && serverSlug !== undefined && !preparing ? (
            <DemoWorkspace
              key={`${org}:${serverSlug}`}
              organisationId={organisationId}
              org={org}
              organisationName={organisationName}
              workspace={view.workspace}
              channelId={restoredChannelId}
              serverSlug={serverSlug}
              actions={actions}
              accountName={accountName}
              membershipRole={membership.role}
            />
          ) : live !== undefined ? (
            <LiveWorkspace
              // One organisation's workspace: its drafts, its chosen channel and its sign-in state
              // are never carried into another's.
              key={`${org}:${live.serverSlug}`}
              organisationId={organisationId}
              org={org}
              organisationName={organisationName}
              workspace={view.workspace}
              channelId={restoredChannelId}
              session={live.session}
              matrixSessionExchangeUrl={tenant?.matrix_session_exchange_url}
              tenantId={tenant?.id}
              serverSlug={live.serverSlug}
              actions={actions}
              accountName={accountName}
              membershipRole={membership.role}
              ownerId={me.id}
              membershipId={membership.membership_id}
              membershipActive={membership.state === 'active'}
            />
          ) : (
            <ReadyWorkspace
              org={org}
              organisationName={organisationName}
              workspace={view.workspace}
              channelId={restoredChannelId}
              matrixSessionExchangeUrl={tenant?.matrix_session_exchange_url}
              tenantId={tenant?.id}
              serverSlug={serverSlug}
              preparing={preparing}
              actions={actions}
            />
          )
        break
      }
    }
  }

  return (
    <>
      {/* One region for the life of the page (§10): it carries the current state's title, so a
          state that changes while the page is open — setup finishing, the workspace created —
          is read out once. Mounted before any state is known, so its first change is heard. */}
      <p role="status" aria-live="polite" className="sr-only">
        {view === undefined || awaitingTenant
          ? ''
          : t(STATE_TITLE[preparing ? 'preparing' : view.kind])}
      </p>
      {content}
      <>
        <Dialog
          open={connectorsOpen}
          onOpenChange={setConnectorsOpen}
          title={copy.connectors}
          closeLabel={t('console.common.action-close')}
          size="lg"
        >
          <div className="max-h-[calc(100vh*2/3)] overflow-y-auto">
            <Suspense fallback={<Skeleton shape="block" />}>
              <LazyExtensionsCatalogPanel
                defaultSelectedId="io.kodera.ext.frameio-review-bridge"
                organisationId={organisationId}
              />
            </Suspense>
          </div>
        </Dialog>
        <Dialog
          open={hostingOpen}
          onOpenChange={setHostingOpen}
          title={menuCopy.hosting}
          closeLabel={t('console.common.action-close')}
          size="lg"
        >
          <HostingOfferPanel
            initiallyExpanded
            organisation={organisationName}
            organisationId={organisationId}
            mode={tenant?.hostingMode ?? tenant?.hosting_mode}
          />
        </Dialog>
        <ThemeStudioModal
          open={studioOpen}
          currentThemeMode={appliedTheme(preference)}
          onSelectCoreTheme={choose}
          onShareToChannel={shareTheme}
          onClose={() => setStudioOpen(false)}
        />
        <FirstRunOnboardingModal
          key={organisationId}
          claimMode={isDemoActive(org) ? 'preview' : 'cloud'}
          open={onboardingOpen}
          initialThemeMode={themeMode(appliedTheme(preference))}
          isDarkTheme={themeMode(appliedTheme(preference)) !== 'light'}
          onSelectTheme={(dark) => choose(dark ? 'dark' : 'light')}
          onClaimed={(workspace) => {
            if (addCreatedDemoWorkspace(workspace)) {
              void queryClient.invalidateQueries()
              void router.invalidate().then(() =>
                router.navigate({
                  to: '/$org/workspace',
                  params: { org: workspace.payload.slug },
                })
              )
              setOnboardingOpen(false)
            }
            choose(
              workspace.payload.themeId === 'real-black'
                ? 'black'
                : workspace.payload.themeId === 'ardoise'
                  ? 'dark'
                  : 'light'
            )
          }}
          onComplete={() => setOnboardingOpen(false)}
          onDismiss={() => setOnboardingOpen(false)}
        />
      </>
    </>
  )
}
