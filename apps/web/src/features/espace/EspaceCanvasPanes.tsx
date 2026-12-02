import { DriveWorkspaceContext, type DriveDocumentRequest } from '../docs/DriveWorkspaceContext'
import { permitsPlaintext, type RoomBoundary } from '../confidential/room-boundary'
import { defaultDocumentCommentsStore } from '../docs/documentCommentsStore'
import { purgeProtectedDocsOfflineDatabases } from '../docs/collabSession'
import { lazy, Suspense, useEffect } from 'react'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { Button } from '../../ui/Button/Button'
import { cssProperty } from '../../ui/cssom'
import { InlineAlert } from '../../ui/InlineAlert/InlineAlert'
import { Skeleton } from '../../ui/Skeleton/Skeleton'
import type { ChannelDoc } from '../docs/ChannelDocsEditor'
import type { ChannelSearchEntry } from '../workspace/ChannelSearch'
import type { Workspace, WorkspaceChannel } from '../workspace/workspace'
import type { AudioSettingsCall } from './AudioSettings'
import type { AudioCallLike, CallChannel, CanvasMode, EspaceStoreLike } from './liveViewModel'
import type { EspaceSnapshot, RoomSummary } from './matrix/store'

// Drawn only once chosen: the hub and its aggregation never weigh on opening a channel, and the
// chunk is fetched on the click that needs it.
const LazyExtensionsCatalogPanel = lazy(() =>
  import('../extensions/ExtensionsCatalogPanel').then((module) => ({
    default: module.ExtensionsCatalogPanel,
  }))
)
const LazyWorkspaceCollaborativeDocs = lazy(() => {
  void import('../docs/CollaborativeBlockEditor')
  return import('../docs/WorkspaceCollaborativeDocs')
})
const LazyCallsSurfaceView = lazy(() =>
  import('./CallsSurfaceView').then((module) => ({ default: module.CallsSurfaceView }))
)
const LazyCalendarSurfaceView = lazy(() =>
  import('../calendar/CalendarSurfaceView').then((module) => ({
    default: module.CalendarSurfaceView,
  }))
)

export interface EspaceCanvasPanesProps {
  org: string
  roomBoundary?: RoomBoundary | undefined
  isConfidential?: boolean | undefined
  requestedDocument?: DriveDocumentRequest | undefined
  onDocumentRequestHandled?: ((sequence: number) => void) | undefined
  onUpdateChannelDocument?:
    ((channelId: string, id: string, patch: { title: string; content: string }) => void) | undefined
  navigationRequestKey?: number | undefined
  signedOut: boolean
  onReconnect: (() => void) | undefined
  docsEverOpened: boolean
  activeChannel: WorkspaceChannel | null | undefined
  directRoomId: string | null
  docsCanvasSlot: ReactNode | undefined
  effectiveCanvasMode: CanvasMode
  searchEntries: ChannelSearchEntry[]
  activeStore: EspaceStoreLike
  snapshot: EspaceSnapshot
  documents: readonly ChannelDoc[]
  openStudioDocument: ((doc: ChannelDoc) => HTMLElement | null) | undefined
  onOpenDocument: ((doc: ChannelDoc) => void) | undefined
  onSelectTextChannel: (channelId: string) => void
  onSelectDirect: (roomId: string) => void
  workspace: Workspace
  activeCall: AudioCallLike | null
  callChannel: CallChannel | null
  deviceSettings: AudioSettingsCall | null
  onJoinAudioRoom: (
    channel: WorkspaceChannel,
    room: RoomSummary | undefined,
    categoryName: string | undefined
  ) => void
  onOpenCallStage: () => void
  /** The desktop split view draws the documents beside the chat (`EspaceSplitDocsPane`). */
  splitDocsActive?: boolean | undefined
}

/**
 * The channel's documents, as the inline canvas and the split view both draw them. One instance
 * at a time: two would open the same collaborative session twice.
 */
function InlineDocsCanvas({
  org,
  compactPane = false,
  roomBoundary,
  isConfidential = false,
  requestedDocument,
  onDocumentRequestHandled,
  onUpdateChannelDocument,
  navigationRequestKey,
  activeChannel,
  docsCanvasSlot,
  searchEntries,
  activeStore,
  snapshot,
  documents,
  onSelectTextChannel,
  onSelectDirect,
  workspace,
  canvasMode,
}: EspaceCanvasPanesProps & { canvasMode: 'docs' | 'files'; compactPane?: boolean | undefined }) {
  return (
    <DriveWorkspaceContext.Provider
      key={activeChannel?.id ?? 'workspace'}
      value={{
        orgSlug: org,
        compactPane,
        canvasMode,
        navigationRequestKey,
        onDocumentRequestHandled,
        onUpdateChannelDocument,
        workspaceId: `${workspace.organisation_id}:${workspace.id}`,
        store: activeStore,
        snapshot,
        channels: searchEntries.map((entry) => ({
          ...entry,
          ...workspace.categories
            .flatMap((category) => category.channels)
            .concat(workspace.uncategorised_channels ?? [])
            .find((channel) => channel.id === entry.id),
        })),
        documents:
          documents.length > 0 ? documents : (activeStore.getInitialDocuments?.().docs ?? []),
        activeChannelId: activeChannel?.id,
        roomBoundary,
        isConfidential,
        requestedDocument,
        onOpenChannel: onSelectTextChannel,
        onOpenDirect: onSelectDirect,
      }}
    >
      {docsCanvasSlot ?? (
        <Suspense fallback={<Skeleton shape="block" />}>
          <LazyWorkspaceCollaborativeDocs org={org} initialSurface="drive" />
        </Suspense>
      )}
    </DriveWorkspaceContext.Provider>
  )
}

/**
 * The documents half of the desktop split view, `width` px wide beside the chat. It refuses to
 * draw for a direct conversation or a room whose boundary refuses plaintext, whatever the caller
 * decided: a confidential channel's documents never open beside its chat.
 */
export function EspaceSplitDocsPane({
  width,
  label,
  ...props
}: EspaceCanvasPanesProps & { width: number; label: string }) {
  if (
    props.directRoomId !== null ||
    props.isConfidential === true ||
    (props.roomBoundary !== undefined && !permitsPlaintext(props.roomBoundary))
  ) {
    return null
  }
  return (
    <section
      aria-label={label}
      data-testid="espace-split-docs-pane"
      ref={cssProperty('width', `${width}px`)}
      className="canvas-enter flex min-h-0 min-w-0 shrink-0 flex-col overflow-y-auto"
    >
      <InlineDocsCanvas {...props} canvasMode="docs" compactPane={width < 620} />
    </section>
  )
}

export function EspaceCanvasPanes(props: EspaceCanvasPanesProps) {
  const {
    org,
    roomBoundary,
    isConfidential = false,
    directRoomId,
    signedOut,
    onReconnect,
    docsEverOpened,
    activeChannel,
    effectiveCanvasMode,
    searchEntries,
    activeStore,
    snapshot,
    documents,
    workspace,
    activeCall,
    callChannel,
    deviceSettings,
    onJoinAudioRoom,
    onOpenCallStage,
    splitDocsActive = false,
  } = props
  const { t } = useTranslation()
  useEffect(() => {
    const channels = workspace.categories
      .flatMap((category) => category.channels)
      .concat(workspace.uncategorised_channels ?? [])
    const purgeProtectedDocuments = () => {
      const latestSnapshot = activeStore.getSnapshot?.() ?? snapshot
      const channelProtected = (channelId: string): boolean => {
        const channel = channels.find((item) => item.id === channelId)
        const resolved = latestSnapshot.channels.get(channelId)
        const room =
          resolved?.state === 'resolved'
            ? latestSnapshot.rooms.find((entry) => entry.roomId === resolved.roomId)
            : undefined
        const boundary =
          resolved?.state === 'resolved'
            ? activeStore.getRoomBoundary?.(resolved.roomId)
            : undefined
        return Boolean(
          (channel && 'isConfidential' in channel && channel.isConfidential === true) ||
          channel?.is_confidential ||
          (channelId === activeChannel?.id &&
            (isConfidential || (roomBoundary !== undefined && !permitsPlaintext(roomBoundary)))) ||
          (boundary !== undefined && !permitsPlaintext(boundary)) ||
          (resolved?.state === 'resolved' &&
            (activeStore.getUnlockedEncryptedRoomSearchAuthority?.(resolved.roomId) ?? null) !==
              null) ||
          (room?.confidentiality !== undefined && !permitsPlaintext(room.confidentiality)) ||
          (room && 'encrypted' in room && room.encrypted === true)
        )
      }
      const protectedDocuments = (
        documents.length > 0 ? documents : (activeStore.getInitialDocuments?.().docs ?? [])
      ).filter((doc) => channelProtected(doc.channelId))
      defaultDocumentCommentsStore.purgeWhere(
        (bucket) =>
          bucket.orgSlug !== org ||
          (Boolean(bucket.channelId) && channelProtected(bucket.channelId!)) ||
          protectedDocuments.some(
            (doc) => bucket.documentId === doc.id || bucket.documentId === `channel:${doc.id}`
          )
      )
      for (const doc of protectedDocuments) {
        for (const scopeKey of new Set(['local-workspace', workspace.organisation_id])) {
          if (scopeKey) purgeProtectedDocsOfflineDatabases(scopeKey, `channel:${doc.id}`)
        }
      }
    }
    const unsubscribe = activeStore.subscribe?.(purgeProtectedDocuments)
    purgeProtectedDocuments()
    return unsubscribe
  }, [
    activeChannel?.id,
    activeStore,
    documents,
    isConfidential,
    roomBoundary,
    snapshot,
    workspace,
    org,
  ])

  return (
    <>
      {signedOut ? (
        <div className="flex flex-wrap items-center justify-between gap-3">
          <InlineAlert kind="warning">{t('console.workspace.message.session-expired')}</InlineAlert>
          {onReconnect === undefined ? null : (
            <Button variant="secondary" size="sm" onClick={onReconnect}>
              {t('console.workspace.message.action-reconnect')}
            </Button>
          )}
        </div>
      ) : null}

      {!splitDocsActive &&
      !(
        (directRoomId !== null ||
          isConfidential ||
          (roomBoundary !== undefined && !permitsPlaintext(roomBoundary))) &&
        effectiveCanvasMode !== 'docs' &&
        effectiveCanvasMode !== 'files'
      ) &&
      (docsEverOpened || effectiveCanvasMode === 'docs' || effectiveCanvasMode === 'files') ? (
        <div
          hidden={effectiveCanvasMode !== 'docs' && effectiveCanvasMode !== 'files'}
          data-testid="espace-inline-docs-canvas"
          className="canvas-enter flex min-h-0 flex-1 flex-col"
        >
          <InlineDocsCanvas
            {...props}
            canvasMode={effectiveCanvasMode === 'files' ? 'files' : 'docs'}
          />
        </div>
      ) : null}
      {effectiveCanvasMode === 'integrations' ? (
        <Suspense fallback={<Skeleton shape="block" />}>
          <LazyExtensionsCatalogPanel channels={searchEntries} />
        </Suspense>
      ) : null}
      {effectiveCanvasMode === 'calendar' ? (
        <div
          data-testid="espace-calendar-canvas"
          className="canvas-enter flex min-h-0 flex-1 flex-col"
        >
          <Suspense fallback={<Skeleton shape="block" />}>
            <LazyCalendarSurfaceView organisationId={workspace.organisation_id} />
          </Suspense>
        </div>
      ) : null}
      {effectiveCanvasMode === 'calls' ? (
        <div className="canvas-enter flex min-h-0 flex-1 flex-col">
          <Suspense
            fallback={
              <div className="flex min-h-0 flex-1 flex-col gap-3 bg-c-surface p-4">
                <Skeleton shape="text" />
                <Skeleton shape="block" />
              </div>
            }
          >
            <LazyCallsSurfaceView
              workspace={workspace}
              store={activeStore}
              call={activeCall}
              callChannel={callChannel}
              deviceSettings={deviceSettings}
              onJoinRoom={onJoinAudioRoom}
              onOpenStage={onOpenCallStage}
            />
          </Suspense>
        </div>
      ) : null}
    </>
  )
}
