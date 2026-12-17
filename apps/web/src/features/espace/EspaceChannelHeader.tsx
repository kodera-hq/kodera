import { Fragment, lazy, Suspense, useEffect } from 'react'
import type { RefObject } from 'react'
import { useTranslation } from 'react-i18next'
import { Button } from '../../ui/Button/Button'
import { KoderaIcon } from '../../ui/icons/KoderaIcons'
import { PersonIcon } from '../../ui/icons/Person'
import { cleanText } from '../../ui/safeText'
import {
  isRoomSearchPermitted,
  type ConfidentialChannelFlags,
} from '../command-palette/omniboxIndex'
import { permitsPlaintext, type RoomBoundary } from '../confidential/room-boundary'
import type { ChannelSearchEntry } from '../workspace/ChannelSearch'
import { StudioNavigation } from '../workspace/StudioNavigation'
import type { WorkspaceChannel } from '../workspace/workspace'
import { AntennaIcon } from './AntennaIcon'
import { ChannelInviteDialog } from './ChannelInviteDialog'
import { confidentialMessages } from './confidentialMessages'
import {
  isNamedProfile,
  isProximityChannel,
  safeDisplayName,
  type CanvasMode,
  type EspaceStoreLike,
} from './liveViewModel'
import type { DirectSummary } from './matrix/directs'
import { HEADER_FACES, type RoomSummary } from './matrix/store'
import { MemberAvatar } from './MemberAvatar'
import { MessageSearch } from './MessageSearch'
import { PinnedMessages } from './PinnedMessages'
import { splitDocsCopy } from './splitDocsMessages'
import { uiModeCopy } from './uiModePreference'
import { useMessagingOrganisation } from '../messaging/organisationContext'

const LazyRemindersPanel = lazy(() =>
  import('./RemindersPanel').then((module) => ({
    default: module.RemindersPanel,
  }))
)

export interface EspaceChannelHeaderProps {
  org: string
  activeStore: EspaceStoreLike
  activeChannel: WorkspaceChannel | null | undefined
  activeChannelName: string
  activeRoom: RoomSummary | undefined
  activeRoomId: string | null
  directRoomId: string | null
  activeDirect: DirectSummary | undefined
  proximityChannelIds: ReadonlySet<string> | undefined
  roomBoundary: RoomBoundary | undefined
  effectiveCanvasMode: CanvasMode
  focusedDocs: boolean
  navigationUnsettled: boolean
  signedOut: boolean
  simulation: boolean
  demoPresenceLabel: string
  unnamedMember: string
  narrow: boolean
  membersOpen: boolean
  membersPanelId: string
  headingRef: RefObject<HTMLHeadingElement | null>
  inviteTrigger: RefObject<HTMLButtonElement | null>
  inviteReturnFocus?: RefObject<HTMLElement | null> | undefined
  canInvite?: boolean | undefined
  membersTrigger: RefObject<HTMLButtonElement | null>
  audioRooms: readonly ChannelSearchEntry[]
  simpleMode?: boolean | undefined
  onStartQuickCall?: (() => void) | undefined
  /** Whether the desktop split view (chat beside the channel's documents) is open. */
  splitDocsOpen?: boolean | undefined
  /** Offered only where the split view is allowed; absent, no toggle is drawn. */
  onToggleSplitDocs?: (() => void) | undefined
  onShowMessage: (eventId: string) => boolean
  onToggleMembers: () => void
  onOpenCalls: () => void
  onChooseAudioRoom: (entry: ChannelSearchEntry) => HTMLElement | null
}

export function EspaceChannelHeader({
  org,
  activeStore,
  activeChannel,
  activeChannelName,
  activeRoom,
  activeRoomId,
  directRoomId,
  activeDirect,
  proximityChannelIds,
  roomBoundary,
  effectiveCanvasMode,
  focusedDocs,
  navigationUnsettled,
  signedOut,
  simulation,
  demoPresenceLabel,
  unnamedMember,
  narrow,
  membersOpen,
  membersPanelId,
  headingRef,
  inviteTrigger,
  inviteReturnFocus,
  canInvite = true,
  membersTrigger,
  audioRooms,
  simpleMode = false,
  onStartQuickCall,
  splitDocsOpen = false,
  onToggleSplitDocs,
  onShowMessage,
  onToggleMembers,
  onOpenCalls,
  onChooseAudioRoom,
}: EspaceChannelHeaderProps) {
  const { t, i18n } = useTranslation()
  const organisationId = useMessagingOrganisation()
  const protectionCopy = confidentialMessages[i18n.resolvedLanguage === 'en' ? 'en' : 'fr']
  const modeCopy = uiModeCopy(i18n.resolvedLanguage)
  const splitCopy = splitDocsCopy(i18n.resolvedLanguage)

  const memberCount =
    activeRoom?.joined === undefined
      ? null
      : t('console.workspace.channel.members-count', { count: activeRoom.joined })
  const directPeer = activeDirect?.userIds
  const directPresence =
    directPeer?.length === 1
      ? activeStore.isOnline?.(directPeer[0]!)
        ? t('console.workspace.presence.online')
        : t('console.workspace.directs.header-offline')
      : undefined
  const headerLine =
    directRoomId !== null
      ? directPresence === undefined
        ? []
        : [{ key: 'presence', text: directPresence }]
      : simpleMode
        ? memberCount === null
          ? []
          : [{ key: 'members', text: memberCount }]
        : [
            ...(activeChannel !== null && activeChannel !== undefined && activeChannel.topic !== ''
              ? [{ key: 'topic', text: activeChannel.topic }]
              : []),
            ...(memberCount === null ? [] : [{ key: 'members', text: memberCount }]),
          ]
  const faces = activeRoom?.faces ?? []
  const facesMissing =
    !simpleMode &&
    activeRoom?.joined !== undefined &&
    faces.length < Math.min(HEADER_FACES, activeRoom.joined - 1)
  useEffect(() => {
    if (activeRoomId !== null && facesMissing) activeStore.loadMembers?.(activeRoomId)
  }, [activeStore, activeRoomId, facesMissing])

  const channelFlags = activeChannel as
    (WorkspaceChannel & ConfidentialChannelFlags) | null | undefined
  const searchPermitted =
    activeRoomId !== null &&
    (simpleMode || activeStore.getRoomBoundary !== undefined
      ? isRoomSearchPermitted(activeStore, activeRoomId, channelFlags)
      : (roomBoundary === undefined || permitsPlaintext(roomBoundary)) &&
        channelFlags?.isConfidential !== true &&
        channelFlags?.is_confidential !== true)

  return (
    <header
      hidden={
        effectiveCanvasMode === 'docs' ||
        effectiveCanvasMode === 'files' ||
        effectiveCanvasMode === 'integrations' ||
        effectiveCanvasMode === 'calendar'
      }
      className="flex items-center gap-3 border-b border-c-border-soft pb-4 narrow:shrink-0 narrow:flex-wrap narrow:gap-x-2 narrow:gap-y-1 narrow:pb-1"
    >
      <div className="flex min-w-0 flex-1 flex-col gap-1 narrow:basis-full narrow:gap-0">
        {activeChannel === null || activeChannel === undefined ? (
          <h1
            ref={headingRef}
            tabIndex={-1}
            data-route-heading=""
            className="text-lg font-semibold text-c-ink"
          >
            {t(
              activeChannel === null
                ? 'console.workspace.channel.title-not-found'
                : 'console.workspace._.title'
            )}
          </h1>
        ) : (
          <h1
            ref={headingRef}
            tabIndex={-1}
            data-route-heading=""
            className="flex min-w-0 items-center gap-2 text-lg font-semibold text-c-ink"
          >
            {directRoomId !== null ? (
              <>
                <span aria-hidden="true" className="inline-flex shrink-0">
                  <MemberAvatar
                    mxc={activeDirect?.avatarMxc}
                    name={activeChannelName}
                    identity={activeDirect?.userIds[0] ?? directRoomId}
                    size={simpleMode ? 'lg' : 'xs'}
                  />
                </span>
                <span aria-hidden="true" className="font-medium text-c-ink-3">
                  @
                </span>
              </>
            ) : isProximityChannel(activeChannel, proximityChannelIds) ? (
              <span aria-hidden="true" className="text-c-ink-3">
                <AntennaIcon />
              </span>
            ) : (
              <span
                aria-hidden="true"
                className={
                  simpleMode
                    ? 'flex h-10 w-10 shrink-0 items-center justify-center rounded-full bg-c-muted font-mono text-c-ink-2'
                    : 'font-mono font-medium text-c-ink-3'
                }
              >
                #
              </span>
            )}
            <span className="min-w-0 truncate">{activeChannelName}</span>
          </h1>
        )}
        {roomBoundary === undefined ? null : (
          <p role="status" className="text-xs text-c-ink-3 narrow:leading-snug">
            {protectionCopy[roomBoundary]}
          </p>
        )}
        {headerLine.length > 0 ? (
          <div className="flex min-w-0 items-center gap-2">
            <p className="min-w-0 text-sm text-c-ink-3 narrow:flex narrow:gap-1 narrow:text-xs narrow:leading-snug">
              {headerLine.map((part, index) => (
                <Fragment key={part.key}>
                  {index > 0 ? (
                    <>
                      {' '}
                      <span aria-hidden="true">·</span>{' '}
                    </>
                  ) : null}
                  {part.key === 'topic' ? (
                    <span className="min-w-0 narrow:truncate" title={part.text}>
                      {part.text}
                    </span>
                  ) : (
                    <span className="narrow:shrink-0">{part.text}</span>
                  )}
                </Fragment>
              ))}
            </p>
            {!simpleMode && memberCount !== null && faces.length > 0 ? (
              <span className="flex shrink-0 items-center gap-2 narrow:hidden">
                {faces.map((face) => {
                  const named = isNamedProfile(cleanText(face.name, 80), face.userId)
                  return (
                    <MemberAvatar
                      key={face.userId}
                      mxc={face.avatarMxc}
                      name={safeDisplayName(face.name, face.userId, unnamedMember)}
                      identity={face.userId}
                      onlineLabel={
                        activeStore.isOnline?.(face.userId)
                          ? simulation
                            ? demoPresenceLabel
                            : t('console.workspace.presence.online')
                          : undefined
                      }
                      showPresenceDot={false}
                      anonymous={!named}
                      size="sm"
                      className="ring-2 ring-c-surface"
                    />
                  )
                })}
              </span>
            ) : null}
          </div>
        ) : null}
      </div>
      {canInvite &&
      directRoomId === null &&
      activeRoom !== undefined &&
      activeChannel != null &&
      !focusedDocs &&
      effectiveCanvasMode === 'chat' ? (
        <ChannelInviteDialog
          key={`${org}:${activeRoom.roomId}`}
          triggerRef={inviteTrigger}
          hideTrigger={simpleMode}
          returnFocusTo={simpleMode ? inviteReturnFocus : undefined}
          org={org}
          channel={activeChannel}
          room={activeRoom}
          store={activeStore}
          unavailable={navigationUnsettled || signedOut}
        />
      ) : null}
      {activeRoomId === null || focusedDocs || effectiveCanvasMode !== 'chat' ? null : (
        <>
          {searchPermitted ? (
            <MessageSearch store={activeStore} roomId={activeRoomId} onShow={onShowMessage} />
          ) : null}
          {organisationId !== null && searchPermitted ? (
            <Suspense fallback={null}>
              <LazyRemindersPanel
                organisationId={organisationId}
                plaintextPermitted={searchPermitted}
                onShowMessage={onShowMessage}
              />
            </Suspense>
          ) : null}
          {<PinnedMessages store={activeStore} roomId={activeRoomId} onShow={onShowMessage} />}
        </>
      )}
      {onToggleSplitDocs === undefined ? null : (
        <Button
          variant="tertiary"
          size="sm"
          icon={<KoderaIcon name="docs" />}
          data-testid="espace-split-docs-toggle"
          aria-pressed={splitDocsOpen}
          aria-label={splitCopy.toggleLabel}
          onClick={onToggleSplitDocs}
        >
          {splitCopy.toggle}
        </Button>
      )}
      {activeRoomId === null || focusedDocs ? null : (
        <Button
          variant="tertiary"
          size="sm"
          icon={<PersonIcon />}
          iconOnly
          aria-label={t('console.workspace.members.title')}
          ref={membersTrigger}
          aria-controls={membersPanelId}
          aria-expanded={membersOpen}
          onClick={onToggleMembers}
        />
      )}
      {simpleMode ? (
        <Button
          variant="tertiary"
          size="sm"
          icon={<KoderaIcon name="calls" />}
          iconOnly
          data-testid="espace-header-quick-call"
          aria-label={modeCopy.callAction.replace(
            '{name}',
            activeChannelName || t('console.workspace._.title')
          )}
          onClick={onStartQuickCall ?? onOpenCalls}
        />
      ) : (
        <StudioNavigation
          compact={narrow}
          section="call-entry"
          mode={effectiveCanvasMode}
          onOpenCalls={onOpenCalls}
          rooms={audioRooms}
          onChoose={onChooseAudioRoom}
        />
      )}
    </header>
  )
}
