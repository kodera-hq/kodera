// Espace's timeline, as a pure function of the raw Matrix events a room holds (messaging-pilot
// design §2.3). The store hands it what matrix-js-sdk synced; it returns what a screen draws.
// Nothing here talks to a server, so every rule is a unit test away: an edit replaces the text
// it points at, a redaction empties a message, reactions count per key, a thread reply stays in
// its thread.

import { cleanText } from '../../../ui/safeText'
import {
  attachmentRefsOf,
  attachmentsFallback,
  type AttachmentRef,
} from '../../messaging/attachments/attachmentRefs'
import {
  POLL_END_EVENT,
  POLL_RESPONSE_EVENT,
  MAX_POLL_OPTIONS,
  pollPayloadOf,
  type PollWirePayload,
} from '../../polls/pollState'
import { isMatrixUserId } from '../roomInvitations'

/** A Matrix event as the client-server API delivers it, the part Espace reads. */
export interface RawEvent {
  event_id: string
  type: string
  sender: string
  origin_server_ts: number
  content: Record<string, unknown>
  unsigned?: { redacted_because?: unknown } & Record<string, unknown>
}

/** A raw event plus what only this device knows about it. */
export interface TimelineEvent extends RawEvent {
  /** Stable across sending: the local transaction id while unsent, then kept once sent. */
  key?: string
  /** This device's own message not yet acknowledged, or refused. */
  local?: 'pending' | 'failed'
  /** The sender's display name in the room, when the homeserver holds one. */
  sender_name?: string
  /** The sender's avatar in the room (`m.room.member` `avatar_url`), an `mxc://` address. */
  sender_avatar?: string
}

/** A member a message names with a pill: `@label` in its text, `userId` behind it. */
export interface MentionPill {
  userId: string
  label: string
}

export interface Reaction {
  key: string
  count: number
  /** The signed-in member reacted with this key. */
  mine: boolean
}

export interface MessageView {
  /** The row's identity: unchanged when a sent message gets its server id. */
  key: string
  eventId: string
  sender: string
  /** The sender's display name in the room; absent when it has none, and the id is all there is. */
  senderName?: string
  body: string
  /** Structured references supplied by workspace adapters. */
  document?: { id: string; title: string }
  attachment?: { name: string }
  /** Files stored by Core that the message carries, checked (`attachmentRefs.ts`). */
  attachments?: AttachmentRef[]
  /** Structured channel or live-call poll (`io.kodera.poll`). */
  poll?: PollWirePayload
  /** Synced Matrix `io.kodera.poll.response` selections keyed by voter MXID. */
  pollResponses?: Readonly<Record<string, readonly number[]>>
  /** Synced Matrix `io.kodera.poll.end` senders referencing this poll. */
  pollEndedBy?: readonly string[]
  ts: number
  /** Replaced by a later edit from its own sender. */
  edited: boolean
  /** Deleted: its text is gone for everyone. */
  redacted: boolean
  /** `pending` until the server acknowledges it; `failed` when it refused or never answered. */
  delivery: 'sent' | 'pending' | 'failed'
  /** The message this one answers, by its event id. */
  replyTo: string | null
  reactions: Reaction[]
  /** Another member's message that names the signed-in one in its `m.mentions`; absent otherwise. */
  mentionsMe?: true
  /** The message names the whole room (`m.mentions.room`, « @salon »). */
  mentionsRoom?: true
  /** The members its `m.mentions.user_ids` names, kept so an edit preserves renamed targets. */
  mentionedUsers?: string[]
  /** The members its HTML names with a `matrix.to` pill, as its text writes them. */
  mentionPills?: MentionPill[]
  /** The sender's avatar in the room, an `mxc://` address the screen resolves (`avatarCache.ts`). */
  avatarMxc?: string
}

type Relation = { rel_type?: unknown; event_id?: unknown; key?: unknown; 'm.in_reply_to'?: unknown }

function relation(event: RawEvent): Relation | null {
  const relates = event.content['m.relates_to']
  return relates !== null && typeof relates === 'object' ? (relates as Relation) : null
}

function isRedacted(event: RawEvent): boolean {
  return event.unsigned?.redacted_because !== undefined
}

function contentOf(value: unknown): Record<string, unknown> | null {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : null
}

function text(content: unknown): string | null {
  if (content === null || typeof content !== 'object') return null
  const body = (content as { body?: unknown }).body
  return typeof body === 'string' ? body : null
}

/** Whether the message's intentional mentions (`m.mentions.user_ids`, or `room`) name `me`. */
function mentions(content: Record<string, unknown>, me: string): boolean {
  const value = content['m.mentions']
  if (value === null || typeof value !== 'object') return false
  const userIds = (value as { user_ids?: unknown }).user_ids
  return (Array.isArray(userIds) && userIds.includes(me)) || mentionsRoom(content)
}

function mentionsRoom(content: Record<string, unknown>): boolean {
  const value = content['m.mentions']
  return value !== null && typeof value === 'object' && (value as { room?: unknown }).room === true
}

const REACTION_SEGMENTER = new Intl.Segmenter(undefined, { granularity: 'grapheme' })
const REACTION_EMOJI =
  /\p{Extended_Pictographic}|\p{Emoji_Presentation}|\p{Regional_Indicator}|\u20E3/u
const REACTION_FORBIDDEN =
  // eslint-disable-next-line no-control-regex
  /(?:\s|[\u0000-\u001f\u007f-\u009f\u00AD\u061C\u200B\u200C\u200E\u200F\u202A-\u202E\u2060-\u206F\uFEFF\u{E0000}-\u{E007F}]|\u034F)/u

export function isValidReactionKey(key: unknown): key is string {
  if (typeof key !== 'string' || key.length === 0 || key.length > 32) return false
  if (REACTION_FORBIDDEN.test(key) || !REACTION_EMOJI.test(key)) return false
  let count = 0
  for (const _segment of REACTION_SEGMENTER.segment(key)) {
    count += 1
    if (count > 1) return false
  }
  return count === 1
}

const PILL = /<a\s+href="https:\/\/matrix\.to\/#\/(@[^"/?]+)"\s*>@?([^<]{1,80})<\/a>/giu

/** The HTML form of the quote a reply starts with (Matrix rich reply fallback). */
const QUOTED_HTML = /^(?:\s|\* )*<mx-reply>[\s\S]*?<\/mx-reply>/iu

function decodeEntities(text: string): string {
  return text
    .replace(/&lt;/gu, '<')
    .replace(/&gt;/gu, '>')
    .replace(/&quot;/gu, '"')
    .replace(/&#39;/gu, "'")
    .replace(/&amp;/gu, '&')
}

/**
 * The user pills of a message's HTML (`<a href="https://matrix.to/#/@id">Name</a>`), read with a
 * pattern and never parsed as HTML: only the id and the words go on, as text.
 */
function mentionPillsOf(content: Record<string, unknown>): MentionPill[] {
  if (content.format !== 'org.matrix.custom.html') return []
  const html = content.formatted_body
  if (typeof html !== 'string' || html.length > 65_536) return []
  const pills = new Map<string, MentionPill>()
  // The names in a reply's quote are not named by the reply.
  for (const match of html.replace(QUOTED_HTML, '').matchAll(PILL)) {
    let userId: string
    try {
      userId = decodeURIComponent(match[1]!)
    } catch {
      continue
    }
    if (!isMatrixUserId(userId)) continue
    const label = cleanText(decodeEntities(match[2]!).trim(), 80)
    if (label !== '' && !pills.has(`${userId}\n${label}`))
      pills.set(`${userId}\n${label}`, { userId, label })
  }
  return [...pills.values()]
}

/**
 * The latest edit of a message: its `m.new_content` replaces the message's content as a whole,
 * mentions and pills included (Matrix spec, m.replace), so a name an edit removes is no longer
 * a mention of it.
 */
interface Edit {
  body: string
  content: Record<string, unknown>
  ts: number
}

function collectRelations(events: readonly TimelineEvent[]) {
  // An edit counts only from the message's own sender (Matrix spec, m.replace), and the latest
  // one wins. A redacted edit no longer counts.
  const senders = new Map(events.map((event) => [event.event_id, event.sender]))
  const edits = new Map<string, Edit>()
  const reactions = new Map<string, Map<string, Set<string>>>()
  const pollResponses = new Map<string, Map<string, readonly number[]>>()
  const pollEnds = new Map<string, Set<string>>()

  for (const event of events) {
    if (isRedacted(event)) continue
    const rel = relation(event)
    if (event.type === POLL_RESPONSE_EVENT) {
      if (event.local === 'failed') continue
      const targetId =
        typeof rel?.event_id === 'string'
          ? rel.event_id
          : typeof event.content.pollId === 'string'
            ? event.content.pollId
            : null
      const rawIndexes = event.content.optionIndexes
      if (targetId !== null && Array.isArray(rawIndexes)) {
        const cleaned = rawIndexes
          .filter(
            (idx): idx is number =>
              typeof idx === 'number' && Number.isInteger(idx) && idx >= 0 && idx < MAX_POLL_OPTIONS
          )
          .slice(0, MAX_POLL_OPTIONS)
        const byVoter = pollResponses.get(targetId) ?? new Map<string, readonly number[]>()
        byVoter.set(event.sender, cleaned)
        pollResponses.set(targetId, byVoter)
      }
      continue
    }
    if (event.type === POLL_END_EVENT) {
      if (event.local === 'failed') continue
      const targetId =
        typeof rel?.event_id === 'string'
          ? rel.event_id
          : typeof event.content.pollId === 'string'
            ? event.content.pollId
            : null
      if (targetId !== null) {
        const who = pollEnds.get(targetId) ?? new Set<string>()
        who.add(event.sender)
        pollEnds.set(targetId, who)
      }
      continue
    }
    if (rel === null || typeof rel.event_id !== 'string') continue
    if (event.type === 'm.room.message' && rel.rel_type === 'm.replace') {
      if (senders.get(rel.event_id) !== event.sender) continue
      const content = contentOf(event.content['m.new_content'])
      const body = text(content)
      const known = edits.get(rel.event_id)
      if (
        content !== null &&
        body !== null &&
        (known === undefined || event.origin_server_ts >= known.ts)
      ) {
        edits.set(rel.event_id, { body, content, ts: event.origin_server_ts })
      }
    } else if (event.type === 'm.reaction' && rel.rel_type === 'm.annotation') {
      if (!isValidReactionKey(rel.key)) continue
      const byKey = reactions.get(rel.event_id) ?? new Map<string, Set<string>>()
      const who = byKey.get(rel.key) ?? new Set<string>()
      who.add(event.sender)
      byKey.set(rel.key, who)
      reactions.set(rel.event_id, byKey)
    }
  }

  return { edits, reactions, pollResponses, pollEnds }
}

/**
 * How a Matrix reply names the person it quotes: `> <@user:server> …`, or `> * <@user:server> …`
 * for an emote, after a `* ` when it is the text of an edit.
 */
const QUOTED_SENDER = /^(?:\* )?> (?:\* )?<@[^>\s]+>/u

/**
 * A reply's own words, without the quote some clients put before them (Matrix rich reply
 * fallback). The quoted person may be one the member blocked, and `replyTo` already says which
 * message is answered. A quote the member typed names no Matrix account, and stays.
 */
export function withoutReplyFallback(body: string): string {
  if (!QUOTED_SENDER.test(body)) return body
  const lines = body.split('\n')
  let at = 1
  while (at < lines.length && lines[at]!.startsWith('>')) at += 1
  if (lines[at] === '') at += 1
  return lines.slice(at).join('\n')
}

/** The text and files a message shows: the files' fallback line is not shown as text twice. */
function messageText(
  event: TimelineEvent,
  redacted: boolean,
  edited: string | undefined,
  isReply: boolean
): { body: string; attachments?: AttachmentRef[] } {
  if (redacted) return { body: '' }
  const said = edited ?? text(event.content) ?? ''
  const body = isReply ? withoutReplyFallback(said) : said
  const attachments = attachmentRefsOf(event.content)
  if (attachments.length === 0) return { body }
  return { body: body === attachmentsFallback(attachments) ? '' : body, attachments }
}

function pillsOf(
  content: Record<string, unknown>,
  redacted: boolean
): { mentionPills?: MentionPill[] } {
  if (redacted) return {}
  const pills = mentionPillsOf(content)
  return pills.length === 0 ? {} : { mentionPills: pills }
}

function mentionedUsersOf(
  content: Record<string, unknown>,
  redacted: boolean
): { mentionedUsers?: string[] } {
  if (redacted) return {}
  const value = content['m.mentions']
  if (value === null || typeof value !== 'object') return {}
  const raw = (value as { user_ids?: unknown }).user_ids
  if (!Array.isArray(raw)) return {}
  const users: string[] = []
  const seen = new Set<string>()
  for (const id of raw) {
    if (typeof id !== 'string' || !isMatrixUserId(id) || seen.has(id)) continue
    seen.add(id)
    users.push(id)
  }
  return users.length === 0 ? {} : { mentionedUsers: users }
}

function toMessageView(
  event: TimelineEvent,
  me: string,
  edits: ReadonlyMap<string, Edit>,
  reactions: ReadonlyMap<string, Map<string, Set<string>>>,
  pollResponses?: ReadonlyMap<string, Map<string, readonly number[]>>,
  pollEnds?: ReadonlyMap<string, Set<string>>
): MessageView {
  const rel = relation(event)
  const redacted = isRedacted(event)
  const edit = edits.get(event.event_id)
  // What the message says now: an edit's new content, never the edit's `* …` fallback.
  const current = edit?.content ?? event.content
  const inReply = rel?.['m.in_reply_to']
  const replyTo =
    inReply !== null && typeof inReply === 'object'
      ? (inReply as { event_id?: unknown }).event_id
      : undefined
  const isReply = typeof replyTo === 'string'
  const fileName = text(event.content) ?? ''
  const poll = !redacted ? pollPayloadOf(event.content) : undefined
  const pollResponseMap = poll !== undefined ? pollResponses?.get(event.event_id) : undefined
  const pollEndSet = poll !== undefined ? pollEnds?.get(event.event_id) : undefined
  return {
    key: event.key ?? event.event_id,
    eventId: event.event_id,
    sender: event.sender,
    ...(event.sender_name === undefined ? {} : { senderName: event.sender_name }),
    ...messageText(event, redacted, edit?.body, isReply),
    ...(poll === undefined ? {} : { poll }),
    ...(pollResponseMap === undefined || pollResponseMap.size === 0
      ? {}
      : { pollResponses: Object.fromEntries(pollResponseMap) }),
    ...(pollEndSet === undefined || pollEndSet.size === 0 ? {} : { pollEndedBy: [...pollEndSet] }),
    ...(!redacted &&
    ['m.file', 'm.image', 'm.audio', 'm.video'].includes(String(event.content.msgtype))
      ? { attachment: { name: isReply ? withoutReplyFallback(fileName) : fileName } }
      : {}),
    ts: event.origin_server_ts,
    edited: !redacted && edit !== undefined,
    redacted,
    delivery: event.local ?? 'sent',
    replyTo: isReply ? replyTo : null,
    ...(!redacted && event.sender !== me && mentions(current, me) ? { mentionsMe: true } : {}),
    ...(!redacted && mentionsRoom(current) ? { mentionsRoom: true } : {}),
    ...mentionedUsersOf(current, redacted),
    ...pillsOf(current, redacted),
    ...(event.sender_avatar === undefined ? {} : { avatarMxc: event.sender_avatar }),
    reactions: redacted
      ? []
      : [...(reactions.get(event.event_id) ?? new Map<string, Set<string>>())].map(
          ([key, who]) => ({ key, count: who.size, mine: who.has(me) })
        ),
  }
}

/**
 * The messages of a room's main timeline, oldest first.
 *
 * A redacted event has lost its content, `m.relates_to` included. The store hands its relation
 * back when it saw the event before the redaction, so a deleted edit or thread reply stays out
 * of the main timeline; one never seen whole is shown as a deleted message.
 *
 * @param events the room's events in timeline order, as synced, local echoes last
 * @param me the signed-in member's Matrix user id
 */
export function timelineView(events: readonly TimelineEvent[], me: string): MessageView[] {
  const { edits, reactions, pollResponses, pollEnds } = collectRelations(events)
  const messages: MessageView[] = []
  for (const event of events) {
    if (event.type !== 'm.room.message') continue
    const rel = relation(event)
    // An edit is folded into its message; a thread reply belongs to its thread's panel.
    if (rel?.rel_type === 'm.replace' || rel?.rel_type === 'm.thread') continue
    messages.push(toMessageView(event, me, edits, reactions, pollResponses, pollEnds))
  }
  return messages
}

/**
 * The replies of a thread rooted at `rootEventId`, oldest first.
 *
 * @param events the room's events in timeline order, as synced, local echoes last
 * @param rootEventId the event id of the thread's parent message
 * @param me the signed-in member's Matrix user id
 */
export function threadView(
  events: readonly TimelineEvent[],
  rootEventId: string,
  me: string
): MessageView[] {
  const { edits, reactions, pollResponses, pollEnds } = collectRelations(events)
  const replies: MessageView[] = []
  for (const event of events) {
    if (event.type !== 'm.room.message') continue
    const rel = relation(event)
    if (rel?.rel_type !== 'm.thread' || rel.event_id !== rootEventId) continue
    replies.push(toMessageView(event, me, edits, reactions, pollResponses, pollEnds))
  }
  return replies
}

/**
 * A room's main timeline and every one of its threads, from one pass over its events.
 *
 * The same as `timelineView` and a `threadView` per root, without re-reading the room for each
 * root: the relations are collected once and each thread reply is filed under its root as it is
 * met, so a room of `M` messages and `E` events costs `O(E)` rather than `O(M × E)`.
 *
 * @param events the room's events in timeline order, as synced, local echoes last
 * @param me the signed-in member's Matrix user id
 * @returns the main timeline, oldest first, and the replies by thread root, oldest first
 */
export function roomViews(
  events: readonly TimelineEvent[],
  me: string
): { timeline: MessageView[]; threads: Map<string, MessageView[]> } {
  const { edits, reactions, pollResponses, pollEnds } = collectRelations(events)
  const timeline: MessageView[] = []
  const threads = new Map<string, MessageView[]>()
  for (const event of events) {
    if (event.type !== 'm.room.message') continue
    const rel = relation(event)
    if (rel?.rel_type === 'm.replace') continue
    if (rel?.rel_type === 'm.thread') {
      if (typeof rel.event_id !== 'string') continue
      let replies = threads.get(rel.event_id)
      if (replies === undefined) threads.set(rel.event_id, (replies = []))
      replies.push(toMessageView(event, me, edits, reactions, pollResponses, pollEnds))
      continue
    }
    timeline.push(toMessageView(event, me, edits, reactions, pollResponses, pollEnds))
  }
  return { timeline, threads }
}

/** Who is in an audio room, from the room-access service's state event (design §2.2). */
export interface Occupancy {
  /** The members in the call, by Matrix user id, each once. */
  participants: string[]
  /** Those of them sharing a screen. */
  screenShare: string[]
}

const OCCUPANCY_VERSION = 1

/**
 * The `io.kodera.room.occupancy` content, or null when absent or not of that shape.
 *
 * The room-access service (kodera-core `room_access/`) is the producer and the source of truth:
 * `{"version": 1, "participants": [{"user_id", "devices", "screen_share", "camera"}, …],
 * "at_ms"}`. Fields this reader does not know are ignored, so the producer can add some; an
 * entry that is not of that shape is dropped and the others kept, rather than guessed at. Another
 * version is not read at all: its fields may no longer mean the same thing.
 */
export function occupancyOf(content: unknown): Occupancy | null {
  if (content === null || typeof content !== 'object') return null
  const { version, participants } = content as Record<string, unknown>
  if (version !== OCCUPANCY_VERSION || !Array.isArray(participants)) return null
  const inRoom: string[] = []
  const sharing: string[] = []
  for (const item of participants as unknown[]) {
    if (item === null || typeof item !== 'object') continue
    const {
      user_id: userId,
      devices,
      screen_share: screenShare,
      camera,
    } = item as Record<string, unknown>
    if (typeof userId !== 'string' || !userId.startsWith('@') || !userId.includes(':')) continue
    // In the call on at least one device: the producer counts each, and writes no entry with
    // none; an entry with 0, or no count, would put someone in the room who is not.
    if (!Number.isSafeInteger(devices) || (devices as number) < 1) continue
    if (screenShare !== undefined && typeof screenShare !== 'boolean') continue
    if (camera !== undefined && typeof camera !== 'boolean') continue
    if (inRoom.includes(userId)) continue
    inRoom.push(userId)
    if (screenShare === true) sharing.push(userId)
  }
  return { participants: inRoom, screenShare: sharing }
}
