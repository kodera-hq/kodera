import type { ConfidentialChannelFlags } from '../command-palette/omniboxIndex'
import { permitsPlaintext } from '../confidential/room-boundary'
import type { ChannelDoc } from '../docs/ChannelDocsEditor'
import type { StoredDocumentCommentEntry } from '../docs/documentCommentsStore'
import { nameOf, type EspaceStoreLike } from '../espace/liveViewModel'
import type { InviteView } from '../espace/matrix/store'
import { excerptOf } from '../espace/searchMatching'
import { deriveThreadTitle } from '../espace/threadTitle'
import type { Notification } from './notificationFeed'
import type { InboxReminder } from './remindersStore'
import type { UnifiedInboxCopy } from './unifiedInboxMessages'

export const OPEN_UNIFIED_INBOX_EVENT = 'kodera:open-unified-inbox'

export type UnifiedInboxCategory = 'all' | 'mentions' | 'threads' | 'reminders' | 'docs'

export interface UnifiedInboxItem {
  readonly id: string
  readonly category: Exclude<UnifiedInboxCategory, 'all'>
  readonly badge: string
  readonly title: string
  readonly snippet: string
  readonly timestampMs: number
  readonly unread: boolean
  readonly roomId?: string | undefined
  readonly threadRootEventId?: string | undefined
  readonly notification?: Notification | undefined
  readonly reminderId?: string | undefined
  readonly documentId?: string | undefined
}

export { isUnifiedInboxShortcut } from './unifiedInboxShortcut'

export { deriveThreadTitle }

export function buildUnifiedInboxItems(options: {
  readonly orgSlug?: string | undefined
  readonly documents?: readonly Pick<ChannelDoc, 'id' | 'channelId'>[] | undefined
  readonly channelsById?: ReadonlyMap<string, ConfidentialChannelFlags> | undefined
  readonly store?: EspaceStoreLike | undefined
  readonly viewerId?: string | null | undefined
  readonly channelsByRoomId?: ReadonlyMap<string, ConfidentialChannelFlags> | undefined
  readonly notifications: readonly Notification[]
  readonly invites?: readonly InviteView[] | undefined
  readonly reminders: readonly InboxReminder[]
  readonly docComments: readonly StoredDocumentCommentEntry[]
  readonly copy: UnifiedInboxCopy
  readonly notificationLabelOf: (kind: Notification['kind']) => string
}): UnifiedInboxItem[] {
  const {
    orgSlug = 'default',
    documents = [],
    channelsById,
    store,
    viewerId,
    channelsByRoomId,
    notifications,
    invites = [],
    reminders,
    docComments,
    copy,
    notificationLabelOf,
  } = options

  const items: UnifiedInboxItem[] = []
  const snapshot = store?.getSnapshot()

  const roomPermitted = (roomId: string): boolean => {
    const flags = channelsByRoomId?.get(roomId)
    const room = snapshot?.rooms.find((entry) => entry.roomId === roomId)
    const boundary = store?.getRoomBoundary?.(roomId) ?? room?.confidentiality
    return (
      flags?.isConfidential !== true &&
      flags?.is_confidential !== true &&
      !(room && 'encrypted' in room && room.encrypted === true) &&
      (room?.confidentiality === undefined || permitsPlaintext(room.confidentiality)) &&
      boundary !== undefined &&
      permitsPlaintext(boundary) &&
      (store?.getUnlockedEncryptedRoomSearchAuthority?.(roomId) ?? null) === null &&
      store?.isRoomQuarantined?.(roomId) !== true
    )
  }
  const channelProtected = (channelId: string): boolean => {
    const flags = channelsById?.get(channelId)
    if (flags?.isConfidential || flags?.is_confidential) return true
    const room = snapshot?.channels.get(channelId)
    return room?.state === 'resolved' && !roomPermitted(room.roomId)
  }

  if (store && snapshot) {
    for (const room of snapshot.rooms) {
      const permitted = roomPermitted(room.roomId)
      const timeline =
        permitted && typeof store.getTimeline === 'function'
          ? store.getTimeline(room.roomId).filter((msg) => !msg.redacted)
          : []

      if (room.mentions > 0) {
        const mentionMsg = permitted ? timeline.findLast((msg) => msg.mentionsMe) : undefined
        const snippet = !permitted
          ? copy.confidentialPreview
          : mentionMsg
            ? excerptOf(`${nameOf(mentionMsg)}: ${mentionMsg.body}`, 96)
            : ''
        items.push({
          id: `room-mention:${room.roomId}`,
          category: 'mentions',
          badge: copy.badges.mention,
          title: copy.mentionSummary(`#${room.name}`, room.mentions),
          snippet,
          timestampMs: mentionMsg?.ts ?? 0,
          unread: true,
          roomId: room.roomId,
        })
      }

      if (permitted && viewerId && timeline.length > 0 && typeof store.getThread === 'function') {
        for (const rootMsg of timeline) {
          const replies = store
            .getThread(room.roomId, rootMsg.eventId)
            .filter((reply) => !reply.redacted)
          if (replies.length === 0) continue
          const viewerParticipated =
            rootMsg.sender === viewerId || replies.some((reply) => reply.sender === viewerId)
          if (!viewerParticipated) continue
          const peerReplies = replies.filter((reply) => reply.sender !== viewerId)
          const latestPeerReply = peerReplies.at(-1)
          if (!latestPeerReply) continue
          const threadSubject = deriveThreadTitle(
            rootMsg.body,
            copy.threadReplySummary(`#${room.name}`, peerReplies.length),
            true
          )
          items.push({
            id: `thread-reply:${room.roomId}:${rootMsg.eventId}`,
            category: 'threads',
            badge: copy.badges.thread,
            title: `${threadSubject} · #${room.name}`,
            snippet: excerptOf(`${nameOf(latestPeerReply)}: ${latestPeerReply.body}`, 96),
            timestampMs: latestPeerReply.ts,
            unread: room.unread > 0,
            roomId: room.roomId,
            threadRootEventId: rootMsg.eventId,
          })
        }
      }
    }
  }

  for (const invite of invites) {
    items.push({
      id: `invite:${invite.roomId}`,
      category: 'mentions',
      badge: copy.badges.invitation,
      title: invite.name || invite.roomId,
      snippet: invite.inviter ?? '',
      timestampMs: 0,
      unread: true,
      roomId: invite.roomId,
    })
  }

  // Defensive deduplication when reminders share Core PersonalReminder UUIDs.
  const activeReminderIds = new Set(
    reminders.filter((reminder) => reminder.completedAt === null).map((reminder) => reminder.id)
  )
  const notificationDisplay: Record<
    Notification['kind'],
    { readonly category: Exclude<UnifiedInboxCategory, 'all'>; readonly badge: string }
  > = {
    mention: { category: 'mentions', badge: copy.badges.mention },
    invitation: { category: 'mentions', badge: copy.badges.invitation },
    moderation: { category: 'mentions', badge: copy.badges.moderation },
    document: { category: 'docs', badge: copy.badges.docs },
    reminder: { category: 'reminders', badge: copy.badges.reminder },
  }

  for (const notification of notifications) {
    if (notification.kind === 'reminder' && activeReminderIds.has(notification.resourceId)) {
      continue
    }
    const { category, badge } = notificationDisplay[notification.kind]
    items.push({
      id: `notification:${notification.id}`,
      category,
      badge,
      title: notificationLabelOf(notification.kind),
      snippet: '',
      timestampMs: Date.parse(notification.createdAt) || 0,
      unread: notification.readAt === null,
      notification,
    })
  }

  for (const reminder of reminders) {
    if (reminder.completedAt !== null) continue
    items.push({
      id: `reminder:${reminder.id}`,
      category: 'reminders',
      badge: copy.badges.reminder,
      title: reminder.title,
      snippet: reminder.channelLabel ? `#${reminder.channelLabel}` : '',
      timestampMs: Date.parse(reminder.dueAt) || Date.parse(reminder.createdAt) || 0,
      unread: true,
      roomId: reminder.roomId,
      reminderId: reminder.id,
    })
  }

  for (const entry of docComments) {
    const source = documents.find(
      (doc) => doc.id === entry.documentId || `channel:${doc.id}` === entry.documentId
    )
    if (
      entry.orgSlug !== orgSlug ||
      entry.comment.resolved ||
      (entry.channelId && channelProtected(entry.channelId)) ||
      (source && channelProtected(source.channelId))
    )
      continue
    items.push({
      id: `doc-comment:${entry.documentId}:${entry.comment.id}`,
      category: 'docs',
      badge: copy.badges.docs,
      title: copy.docCommentSummary(entry.documentTitle, entry.comment.authorName),
      snippet: excerptOf(
        entry.comment.quote
          ? `« ${entry.comment.quote} » — ${entry.comment.body}`
          : entry.comment.body,
        96
      ),
      timestampMs: entry.comment.createdAtMs ?? 0,
      unread: Boolean(viewerId && entry.comment.authorId !== viewerId),
      documentId: entry.documentId,
    })
  }

  return items.sort((a, b) => Number(b.unread) - Number(a.unread) || b.timestampMs - a.timestampMs)
}
