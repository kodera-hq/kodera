import type { RefObject } from 'react'
import { useTranslation } from 'react-i18next'
import { ThreadPanel } from '../../ui/ThreadPanel/ThreadPanel'
import { permitsPlaintext } from '../confidential/room-boundary'
import type { MemberProfile } from '../profile/UserProfilePopover'
import type { DraftChannel } from './draftChannel'
import { NO_MESSAGES, profileRoleIn, type EspaceStoreLike } from './liveViewModel'
import type { MessageView } from './matrix/timeline'
import type { MentionCandidate } from './mentions'
import { ThreadComposer } from './MessageComposer'
import { MessageRow, type MessageRowActions } from './MessageRow'
import { deriveThreadTitle } from './threadTitle'

export interface EspaceThreadPaneProps {
  activeStore: EspaceStoreLike
  activeRoomId: string | null
  directRoomId: string | null
  activeChannelName: string
  threadRootMessage: MessageView
  activeThreadReplies: readonly MessageView[]
  openThreadRootId: string | null
  draft: DraftChannel
  draftGeneration: number
  viewerId: string
  isArchivedChannel: boolean
  canWrite: boolean
  canReact: boolean
  simulation: boolean
  demoPresenceLabel: string
  navigationUnsettled: boolean
  threadInputId: string
  demoGuidanceId: string
  mentionCandidates: readonly MentionCandidate[]
  mentionMembers: readonly { userId: string; name: string }[] | undefined
  resolveMember: (userId: string) => MemberProfile
  onMention: ((member: MemberProfile) => void) | undefined
  onLoadMembers: () => void
  onClose: () => void
  returnFocusTo: RefObject<HTMLElement | null>
  rowActions: MessageRowActions
}

export function EspaceThreadPane({
  activeStore,
  activeRoomId,
  directRoomId,
  activeChannelName,
  threadRootMessage,
  activeThreadReplies,
  openThreadRootId,
  draft,
  draftGeneration,
  viewerId,
  isArchivedChannel,
  canWrite,
  canReact,
  simulation,
  demoPresenceLabel,
  navigationUnsettled,
  threadInputId,
  demoGuidanceId,
  mentionCandidates,
  mentionMembers,
  resolveMember,
  onMention,
  onLoadMembers,
  onClose,
  returnFocusTo,
  rowActions,
}: EspaceThreadPaneProps) {
  const { t } = useTranslation()
  const fallbackTitle = t('console.workspace.thread.title')
  const boundary = activeRoomId === null ? undefined : activeStore.getRoomBoundary?.(activeRoomId)
  const titlePermitted = boundary === undefined || permitsPlaintext(boundary)
  const derivedSubject = deriveThreadTitle(threadRootMessage.body, fallbackTitle, titlePermitted)
  const showDerivedSubject =
    derivedSubject !== fallbackTitle && derivedSubject !== threadRootMessage.body.trim()
  const channelLabel = directRoomId === null ? `# ${activeChannelName}` : `@${activeChannelName}`
  const onlineLabelFor = (sender: string) =>
    activeStore.isOnline?.(sender)
      ? simulation
        ? demoPresenceLabel
        : t('console.workspace.presence.online')
      : undefined

  return (
    <div className="row-span-3 row-start-1 flex min-h-0 narrow:contents">
      <ThreadPanel
        label={fallbackTitle}
        title={fallbackTitle}
        channel={
          showDerivedSubject ? (
            <span className="inline-flex min-w-0 items-baseline gap-1">
              <span className="shrink-0">{channelLabel}</span>
              <span aria-hidden="true" className="shrink-0">
                ·
              </span>
              <span
                data-testid="thread-derived-title"
                className="min-w-0 truncate font-medium text-c-ink-2"
              >
                {derivedSubject}
              </span>
            </span>
          ) : (
            channelLabel
          )
        }
        closeLabel={t('console.common.action-close')}
        onClose={onClose}
        returnFocusTo={returnFocusTo}
        parent={
          <MessageRow
            profileRole={profileRoleIn(activeStore, activeRoomId, threadRootMessage.sender)}
            onMention={onMention}
            mentionMembers={mentionMembers}
            resolveMember={resolveMember}
            key={threadRootMessage.key}
            onlineLabel={onlineLabelFor(threadRootMessage.sender)}
            message={threadRootMessage}
            placement="thread"
            viewerId={viewerId}
            archived={isArchivedChannel}
            canWrite={canWrite}
            canReact={canReact}
            expanded={false}
            repliedMessage={undefined}
            threadReplies={NO_MESSAGES}
            menuContextKey={`${draftGeneration}:${viewerId}:${activeRoomId}:${threadRootMessage.key}`}
            plaintextPermitted={titlePermitted}
            {...rowActions}
          />
        }
        repliesLabel={t('console.workspace.thread.label-replies')}
        composer={
          !canWrite || activeRoomId === null || openThreadRootId === null ? undefined : (
            <ThreadComposer
              store={activeStore}
              roomId={activeRoomId}
              rootEventId={openThreadRootId}
              draft={draft}
              simulation={simulation}
              navigationUnsettled={navigationUnsettled}
              inputId={threadInputId}
              guidanceId={demoGuidanceId}
              members={mentionCandidates}
              onMentionStart={onLoadMembers}
            />
          )
        }
      >
        {activeThreadReplies.map((reply) => (
          <MessageRow
            profileRole={profileRoleIn(activeStore, activeRoomId, reply.sender)}
            onMention={onMention}
            mentionMembers={mentionMembers}
            resolveMember={resolveMember}
            key={reply.key}
            onlineLabel={onlineLabelFor(reply.sender)}
            message={reply}
            placement="thread"
            viewerId={viewerId}
            archived={isArchivedChannel}
            canWrite={canWrite}
            canReact={canReact}
            expanded={false}
            repliedMessage={undefined}
            threadReplies={NO_MESSAGES}
            menuContextKey={`${draftGeneration}:${viewerId}:${activeRoomId}:${reply.key}`}
            plaintextPermitted={titlePermitted}
            {...rowActions}
          />
        ))}
      </ThreadPanel>
    </div>
  )
}
