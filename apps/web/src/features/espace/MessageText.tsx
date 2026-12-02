import {
  forEachMarkdownInlineItem,
  InlineMarkdown,
  type InlineRunContext,
  MarkdownText,
  matrixPermalinkUser,
} from '../messaging/MarkdownText'
// A message's text with its web addresses as links (V1 bar M10): http and https only, each
// opening a new tab with no handle back on this page and no referrer. No preview is fetched.
// Everything else stays text, which React escapes.

import { Fragment, useId, useMemo, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { cx } from '../../ui/cx'
import { useMessagingOrganisation } from '../messaging/organisationContext'
import { useCachedWorkspace } from '../workspace/workspaceCache'
import { useCustomEmojis } from './customEmojiStore'
import { InternalLinkPreviews } from './InternalLinkPreview'
import { internalLink, MAX_INTERNAL_PREVIEWS, type InternalLink } from './internalLinks'
import { withGlyphs } from './KoderaEmoji'
import { LINK_TEXT } from '../../ui/linkText'
import { LEADING_MXID_TOKEN_RE } from './mentions'
import { isMatrixUserId } from './roomInvitations'

export type TextSegment = { text: string } | { text: string; href: string }

const ADDRESS = /\bhttps?:\/\/[^\s<>"]+/giu
/** Punctuation that ends a sentence more often than an address. */
const TRAILING = /[.,;:!?'»…]/u

/**
 * Drops what reads as the sentence's, not the address's: trailing punctuation, an unopened `)`.
 * The brackets are counted once and the count kept as `)` is dropped: a message is up to
 * 64 KiB, so counting again on each pass would let one message stall every reader's tab.
 */
function trim(candidate: string): string {
  let end = candidate.length
  const open = count(candidate, '(')
  let close = count(candidate, ')')
  for (;;) {
    const last = candidate[end - 1]
    if (last !== undefined && TRAILING.test(last)) {
      end--
      continue
    }
    if (last === ')' && open < close) {
      end--
      close--
      continue
    }
    return candidate.slice(0, end)
  }
}

function count(text: string, char: string): number {
  return text.split(char).length - 1
}

/** The text cut into plain runs and web addresses, in order; nothing is lost or added. */
export function linkSegments(text: string): TextSegment[] {
  const segments: TextSegment[] = []
  let from = 0
  for (const match of text.matchAll(ADDRESS)) {
    const address = trim(match[0])
    // The pattern admits http and https only; an address the URL parser refuses stays text.
    let href: string
    try {
      href = new URL(address).href
    } catch {
      continue
    }
    if (match.index > from) segments.push({ text: text.slice(from, match.index) })
    segments.push({ text: address, href })
    from = match.index + address.length
  }
  if (from < text.length) segments.push({ text: text.slice(from) })
  return segments
}

/** A member a message may name: the id a pill opens, the name the text writes after « @ ». */
export interface MentionMember {
  userId: string
  name?: string | undefined
  /** False when the label came from untrusted message markup rather than the room's roster. */
  verified?: boolean | undefined
}

/** What a mention pill does when pressed: the member's passport opens beside it. */
export type MentionClick = (userId: string, anchor: HTMLElement) => void

export type MentionSegment =
  { text: string } | { text: string; userId: string } | { text: string; room: true }

/** A full Matrix user id, `@localpart:server`, matching `mentions.ts` and `isMatrixUserId`. */
const USER_ID = new RegExp(`^@${LEADING_MXID_TOKEN_RE.source.slice(1)}`, 'iu')
const MAX_MXID_LEN = 255
/** The words that name the whole room. */
const ROOM_WORD = /^@(salon|room)/iu

/** The member a `matrix.to` permalink points at, when it is a user's; nothing for anything else. */
export const permalinkUser = matrixPermalinkUser

const EMPTY_CONTEXT: InlineRunContext = { before: '', after: '' }

/** Whether the next non-whitespace tail contains only safe sentence punctuation. */
function punctuationTail(text: string, start: number): boolean {
  for (let at = start; at < text.length;) {
    const char = String.fromCodePoint(text.codePointAt(at)!)
    if (/\s/u.test(char)) return true
    if (!/\p{P}/u.test(char) || /[_/\-[\\@#%&*:]/u.test(char)) return false
    at += char.length
  }
  return true
}

/** Remember valid punctuation tails once, including tails crossing inline formatting. */
function mentionBoundaries(text: string, after: string): (end: number) => boolean {
  // Inline context is the remaining visible message. Stop at its first word or whitespace.
  const afterPunctuation = after[0] !== ':' && punctuationTail(after, 0)
  const afterBoundary = after[0] === ':' ? punctuationTail(after, 1) : afterPunctuation
  const punctuation = new Uint8Array(text.length + 1)
  punctuation[text.length] = afterPunctuation ? 1 : 0
  for (let end = text.length; end > 0;) {
    const last = text.charCodeAt(end - 1)
    const paired =
      last >= 0xdc00 &&
      last <= 0xdfff &&
      end > 1 &&
      text.charCodeAt(end - 2) >= 0xd800 &&
      text.charCodeAt(end - 2) <= 0xdbff
    const start = end - (paired ? 2 : 1)
    const char = text.slice(start, end)
    punctuation[start] =
      /\s/u.test(char) ||
      (/\p{P}/u.test(char) && !/[_/\-[\\@#%&*:]/u.test(char) && punctuation[end] === 1)
        ? 1
        : 0
    end = start
  }
  // A colon may start sentence punctuation, but may not occur later in that tail.
  return (end) =>
    end === text.length ? afterBoundary : punctuation[text[end] === ':' ? end + 1 : end] === 1
}

/**
 * The text cut into plain runs and mentions, in order, nothing lost or added: « @Name » of a
 * known member (the longest name at each « @ »), a full user id, and « @salon » / « @room ».
 * An « @ » counts at the start of the text or after a space or an opening bracket.
 */
export function mentionSegments(
  text: string,
  members: readonly MentionMember[] = [],
  context: InlineRunContext = EMPTY_CONTEXT
): MentionSegment[] {
  if (!text.includes('@')) return [{ text }]
  const named = members
    .filter((member): member is { userId: string; name: string } => Boolean(member.name?.trim()))
    .sort((a, b) => b.name.length - a.name.length)
  const boundaryAfter = mentionBoundaries(text, context.after)
  const segments: MentionSegment[] = []
  let from = 0
  for (let at = text.indexOf('@'); at !== -1; at = text.indexOf('@', at + 1)) {
    if (at < from) continue
    const prevChar = at > 0 ? text[at - 1]! : context.before.at(-1)
    if (prevChar !== undefined && !/[\s([{«]/u.test(prevChar)) continue
    const rest = text.slice(at, at + MAX_MXID_LEN + 1)
    let found: MentionSegment | null = null
    const room = ROOM_WORD.exec(rest)
    if (room !== null && boundaryAfter(at + room[0].length)) {
      found = { text: room[0], room: true }
    }
    if (found === null) {
      const id = USER_ID.exec(rest)
      // A trailing full stop ends the sentence, not the server name.
      const raw = id?.[0].replace(/\.+$/u, '')
      if (raw !== undefined && isMatrixUserId(raw) && boundaryAfter(at + raw.length)) {
        found = { text: raw, userId: raw }
      }
    }
    if (found === null) {
      const member = named.find(
        ({ name }) => text.startsWith(name, at + 1) && boundaryAfter(at + 1 + name.length)
      )
      if (member !== undefined) {
        const distinctIds = new Set(
          named.filter(({ name }) => name === member.name).map(({ userId }) => userId)
        )
        if (distinctIds.size === 1) {
          found = { text: `@${member.name}`, userId: member.userId }
        }
      }
    }
    if (found === null) continue
    if (at > from) segments.push({ text: text.slice(from, at) })
    segments.push(found)
    from = at + found.text.length
  }
  if (from < text.length) segments.push({ text: text.slice(from) })
  return segments
}

const RELATIVE_TOKEN = /(?:^|[\s([{«])(\/[^\s<>)"'`\]}]+)/gu

/**
 * The Kodera addresses a message's text holds outside its code, in order, each once, and no more
 * than `MAX_INTERNAL_PREVIEWS`. Read from the text alone: nothing is fetched.
 */
export function internalLinksIn(body: string): InternalLink[] {
  if (!body.includes('/')) return []
  const found: InternalLink[] = []
  const seen = new Set<string>()
  const record = (candidate: string) => {
    if (found.length >= MAX_INTERNAL_PREVIEWS) return
    const link = internalLink(candidate)
    if (link === null || seen.has(link.href)) return
    seen.add(link.href)
    found.push(link)
  }
  forEachMarkdownInlineItem(body, (item) => {
    if (found.length >= MAX_INTERNAL_PREVIEWS) return
    if (item.kind === 'link') {
      record(trim(item.href))
      return
    }
    if (item.insideLink) return
    const candidates: Array<{ index: number; href: string }> = []
    for (const match of item.text.matchAll(ADDRESS)) {
      const address = trim(match[0])
      candidates.push({ index: match.index, href: address })
    }
    for (const match of item.text.matchAll(RELATIVE_TOKEN)) {
      const prefixLen = match[0].length - match[1]!.length
      if (
        match.index === 0 &&
        prefixLen === 0 &&
        item.context.before !== '' &&
        !/[\s([{«]/u.test(item.context.before.at(-1)!)
      ) {
        continue
      }
      candidates.push({ index: match.index + prefixLen, href: trim(match[1]!) })
    }
    candidates.sort((a, b) => a.index - b.index)
    for (const candidate of candidates) {
      if (found.length >= MAX_INTERNAL_PREVIEWS) break
      record(candidate.href)
    }
  })
  return found
}

export type HandleSegment = { text: string } | { text: string; handle: string }

/** What may not stand right before a handle's « @ »: a word, or an address it would be part of. */
const HANDLE_JOINED = /[\p{L}\p{N}\p{M}_+\-=/:@.\uFFFC]/u
/** A handle: letters and digits, with dots, hyphens and underscores inside, never at its end. */
const HANDLE = /[\p{L}\p{N}](?:[\p{L}\p{N}\p{M}._-]*[\p{L}\p{N}\p{M}])?/uy
/** What may not follow a handle: another address part, or a separator it was cut before. */
const HANDLE_CONTINUED = /[@/_-]|:[\p{L}\p{N}]/uy

/** What may not follow a handle across an inline formatting boundary: a word or opaque code/link. */
const HANDLE_TAIL = /[\p{L}\p{N}\p{M}\uFFFC]/uy

/**
 * The text cut into plain runs and « @handle » words no member answers to, in order, nothing lost
 * or added. A handle starts the text or follows a space or punctuation, so `user@example.com` is
 * never one. Each « @ » is read once, so a long message stays linear.
 */
export function handleSegments(
  text: string,
  context: InlineRunContext = EMPTY_CONTEXT
): HandleSegment[] {
  if (!text.includes('@')) return [{ text }]
  const segments: HandleSegment[] = []
  let from = 0
  for (let at = text.indexOf('@'); at !== -1; at = text.indexOf('@', at + 1)) {
    if (at < from) continue
    const prevChar = at > 0 ? text[at - 1]! : context.before.at(-1)
    if (prevChar !== undefined && HANDLE_JOINED.test(prevChar)) continue
    HANDLE.lastIndex = at + 1
    const match = HANDLE.exec(text)
    if (match === null) continue
    const end = at + 1 + match[0].length
    const tail = text.slice(end, end + 4) + (end + 4 > text.length ? context.after.slice(0, 4) : '')
    HANDLE_CONTINUED.lastIndex = 0
    if (HANDLE_CONTINUED.test(tail) || /^\.[\p{L}\p{N}\p{M}]/u.test(tail)) continue
    if (end === text.length && context.after !== '') {
      HANDLE_TAIL.lastIndex = 0
      if (HANDLE_TAIL.test(context.after)) continue
    }
    if (at > from) segments.push({ text: text.slice(from, at) })
    segments.push({ text: text.slice(at, end), handle: match[0] })
    from = end
  }
  if (from < text.length) segments.push({ text: text.slice(from) })
  return segments
}

const PILL = 'rounded-sm bg-c-accent-soft px-1 font-semibold text-c-accent-ink'
/**
 * A handle no member of the room answers to: set apart as a name, but quieter than a member's
 * pill, so a message cannot dress up an unknown word as someone in the room.
 */
const HANDLE_PILL = 'rounded-sm bg-c-sunken px-1 font-medium text-c-ink-2'

function ProseRun({
  text,
  context,
  organisationId,
  customShortcodes,
}: {
  text: string
  context: InlineRunContext
  organisationId: string | null
  customShortcodes: ReadonlySet<string>
}) {
  const segments = handleSegments(text, context)
  if (segments.length === 1 && !('handle' in segments[0]!))
    return <>{withGlyphs(text, organisationId, customShortcodes)}</>
  return (
    <>
      {segments.map((segment, index) =>
        'handle' in segment ? (
          <span key={index} className={HANDLE_PILL} data-handle={segment.handle}>
            {segment.text}
          </span>
        ) : (
          <Fragment key={index}>
            {withGlyphs(segment.text, organisationId, customShortcodes)}
          </Fragment>
        )
      )}
    </>
  )
}

function MentionPill({
  text,
  userId,
  verified = true,
  onMentionClick,
}: {
  text: string
  userId: string | null
  verified?: boolean | undefined
  onMentionClick: MentionClick | undefined
}) {
  const pillStyle = verified ? PILL : HANDLE_PILL
  const verifiedAttr = verified ? 'true' : 'false'
  if (userId === null || onMentionClick === undefined)
    return (
      <span
        className={pillStyle}
        data-mention={userId ?? 'room'}
        data-mention-verified={verifiedAttr}
      >
        {text}
      </span>
    )
  return (
    <button
      type="button"
      data-mention={userId}
      data-mention-verified={verifiedAttr}
      onClick={(event) => onMentionClick(userId, event.currentTarget)}
      className={cx(
        pillStyle,
        'cursor-pointer hover:underline focus-visible:ring focus-visible:outline-hidden'
      )}
    >
      {text}
    </button>
  )
}

function subContext(
  parent: InlineRunContext,
  fullText: string,
  sliceStart: number,
  sliceEnd: number
): InlineRunContext {
  return {
    before: sliceStart > 0 ? fullText.slice(0, sliceStart) : parent.before,
    after: sliceEnd < fullText.length ? fullText.slice(sliceEnd) : parent.after,
  }
}

function withSegmentOffsets<T extends { text: string }>(
  segments: readonly T[]
): Array<{ segment: T; start: number; end: number }> {
  const result: Array<{ segment: T; start: number; end: number }> = []
  let pos = 0
  for (const segment of segments) {
    const start = pos
    pos += segment.text.length
    result.push({ segment, start, end: pos })
  }
  return result
}

function MentionedRun({
  text,
  context,
  members,
  verifiedIds,
  onMentionClick,
  organisationId,
  customShortcodes,
}: {
  text: string
  context: InlineRunContext
  members: readonly MentionMember[] | undefined
  verifiedIds: ReadonlySet<string>
  onMentionClick: MentionClick | undefined
  organisationId: string | null
  customShortcodes: ReadonlySet<string>
}) {
  const segments = mentionSegments(text, members, context)
  if (segments.length === 1 && !('userId' in segments[0]!) && !('room' in segments[0]!))
    return (
      <ProseRun
        text={text}
        context={context}
        organisationId={organisationId}
        customShortcodes={customShortcodes}
      />
    )
  const positioned = withSegmentOffsets(segments)
  return (
    <>
      {positioned.map(({ segment, start, end }, index) =>
        'room' in segment ? (
          <MentionPill
            key={index}
            text={segment.text}
            userId={null}
            verified
            onMentionClick={undefined}
          />
        ) : 'userId' in segment ? (
          <MentionPill
            key={index}
            text={segment.text}
            userId={segment.userId}
            verified={verifiedIds.has(segment.userId)}
            onMentionClick={onMentionClick}
          />
        ) : (
          <ProseRun
            key={index}
            text={segment.text}
            context={subContext(context, text, start, end)}
            organisationId={organisationId}
            customShortcodes={customShortcodes}
          />
        )
      )}
    </>
  )
}

const HAS_NON_KODERA_SHORTCODE = /:(?!kodera_)[a-z0-9_]{2,32}:/u

export function MessageText({
  body,
  members,
  onMentionClick,
}: {
  body: string
  /** The room's members, so « @Name » in the text is drawn as their pill. */
  members?: readonly MentionMember[] | undefined
  /** Makes a member's pill a button; without it the pill is only highlighted text. */
  onMentionClick?: MentionClick | undefined
}) {
  const { t } = useTranslation()
  const organisationId = useMessagingOrganisation()
  const allowLinkPreviews = useCachedWorkspace(organisationId ?? '')?.allow_link_previews !== false
  const { shortcodeSet } = useCustomEmojis(organisationId, {
    autoFetch: HAS_NON_KODERA_SHORTCODE.test(body),
  })
  const newTabId = useId()
  const hasExternalUrl = /https?:\/\/(?!matrix\.to\/#\/(?:@|%40))/iu.test(body)
  const internalLinks = useMemo(
    () => (allowLinkPreviews ? internalLinksIn(body) : []),
    [allowLinkPreviews, body]
  )
  const verifiedIds = useMemo(
    () =>
      new Set(
        (members ?? []).filter((member) => member.verified !== false).map((member) => member.userId)
      ),
    [members]
  )
  const nameOf = (userId: string) => members?.find((member) => member.userId === userId)?.name
  const renderLink = (href: string, label: ReactNode) => {
    const user = permalinkUser(href)
    if (user !== null) {
      return (
        <MentionPill
          text={`@${nameOf(user)?.trim() || user}`}
          userId={user}
          verified={verifiedIds.has(user)}
          onMentionClick={onMentionClick}
        />
      )
    }
    return (
      <a
        href={href}
        target="_blank"
        rel="noopener noreferrer"
        aria-describedby={newTabId}
        className={cx(
          LINK_TEXT.inline,
          'rounded-sm focus-visible:ring focus-visible:outline-hidden'
        )}
      >
        {label}
      </a>
    )
  }
  const renderPlainRun = (run: string, context: InlineRunContext = EMPTY_CONTEXT) => {
    const segments = linkSegments(run)
    if (!segments.some((segment) => 'href' in segment))
      return (
        <MentionedRun
          text={run}
          context={context}
          members={members}
          verifiedIds={verifiedIds}
          onMentionClick={onMentionClick}
          organisationId={organisationId}
          customShortcodes={shortcodeSet}
        />
      )
    const positioned = withSegmentOffsets(segments)
    return (
      <>
        {positioned.map(({ segment, start, end }, index) =>
          'href' in segment ? (
            <Fragment key={index}>{renderLink(segment.href, segment.text)}</Fragment>
          ) : (
            <MentionedRun
              key={index}
              text={segment.text}
              context={subContext(context, run, start, end)}
              members={members}
              verifiedIds={verifiedIds}
              onMentionClick={onMentionClick}
              organisationId={organisationId}
              customShortcodes={shortcodeSet}
            />
          )
        )}
      </>
    )
  }
  return (
    <>
      <MarkdownText
        body={body}
        renderText={(blockText) => (
          <InlineMarkdown text={blockText} renderLink={renderLink} renderText={renderPlainRun} />
        )}
      />
      <InternalLinkPreviews links={internalLinks} describedBy={newTabId} />
      {hasExternalUrl || internalLinks.length > 0 ? (
        <span id={newTabId} className="sr-only">
          {t('console.common.a11y-opens-new-tab')}
        </span>
      ) : null}
    </>
  )
}
