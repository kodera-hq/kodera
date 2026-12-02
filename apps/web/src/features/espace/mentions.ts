// Mentions in the composer (V1 bar M8): « @ » opens a list of the channel's members, the chosen
// name goes into the text as « @Name », and the message carries the named members' ids in its
// `m.mentions`, which is what notifies them. Pure functions: the input is in
// `MentionInput.tsx`.

/** A member the composer can name: the id `m.mentions` carries, the name the text shows. */
export interface MentionCandidate {
  userId: string
  label: string
}

/** How many members the list offers at once. */
export const MENTION_LIMIT = 6

/** Lower case, accents removed: « Élodie » is found by « elo ». */
function fold(text: string): string {
  return text.normalize('NFD').replace(/\p{M}/gu, '').toLowerCase()
}

/**
 * The mention being typed at the caret: the « @ » that starts it, at the start of the text or
 * after a space, and the word typed after it. Null when the caret is not in one.
 */
export function mentionAt(text: string, caret: number): { start: number; query: string } | null {
  const match = /(^|\s)@([^\s@]{0,32})$/u.exec(text.slice(0, caret))
  if (match === null) return null
  return { start: match.index + match[1]!.length, query: match[2]! }
}

/**
 * The members whose name, or id, has a word that starts with the query, a query of several words
 * matching the name from one of its words on (« miguel vic »); at most `MENTION_LIMIT`.
 */
export function matchingMembers(
  members: readonly MentionCandidate[],
  query: string
): MentionCandidate[] {
  const wanted = fold(query)
  return members
    .filter(({ userId, label }) =>
      [...nameTails(label), fold(userId.slice(1))].some((word) => word.startsWith(wanted))
    )
    .slice(0, MENTION_LIMIT)
}

/** The text with the typed mention replaced by « @label », and where the caret goes after it. */
export function insertMention(
  text: string,
  mention: { start: number },
  caret: number,
  label: string
): { text: string; caret: number } {
  const inserted = `@${label} `
  const after = text.slice(caret).replace(/^\s/u, '')
  return {
    text: `${text.slice(0, mention.start)}${inserted}${after}`,
    caret: mention.start + inserted.length,
  }
}

/**
 * Leading Matrix-ID-shaped token after `@` (`localpart:server[:port]`), matching printable
 * historical localparts (`[\x21-\x39\x3b-\x7e]+`) plus DNS, IPv4, or bracketed IPv6 server names
 * without absorbing trailing sentence punctuation (`.`, `!`, `,`, `...`).
 */
export const LEADING_MXID_TOKEN_RE =
  /^[\x21-\x39\x3b-\x7e]+:(?:[A-Za-z0-9_](?:[A-Za-z0-9._-]*[A-Za-z0-9_])?|\[[0-9A-Fa-f:.]+\])(?::[0-9]+)?/

/**
 * Whether `rest` (the text after `@`) ends a mention of `label` cleanly at `label.length`.
 * Trailing sentence punctuation (`.`, `...`, `!`, `,`, `: `) counts as a boundary, whereas a
 * longer MXID token (`@bob:two.test`, `@bob+:two.test`, `@bob:[2001:db8::1]:8448`) or any handle /
 * path / symbol continuation in the non-whitespace tail (`@bob-smith`, `@bob+tag`, `@bob/admin`,
 * `@bob/.admin`, `@bob..admin`) does not match a shorter `label`.
 */
export function hasMentionBoundaryAfter(rest: string, label: string): boolean {
  const mxid = LEADING_MXID_TOKEN_RE.exec(rest)
  if (mxid !== null && label.length < mxid[0].length) return false
  if (rest.length === label.length) return true
  if (/\s/u.test(rest[label.length]!)) return true
  const tail = /^\S+/u.exec(rest.slice(label.length))?.[0] ?? ''
  if (!/^\p{P}+$/u.test(tail)) return false
  if (/[_/\-[\\@#%&*]/u.test(tail) || tail.indexOf(':', 1) !== -1) return false
  return true
}

/**
 * Every `{ userId, label }` candidate written in full after an « @ » in `text` (at the start or
 * after a space, ended by the end, a space or punctuation), longest label winning at each « @ »,
 * deduplicated by `userId` and `label`.
 */
export function triggersRoomMentionWord(label: string): boolean {
  return mentionsRoom(`@${label.trim()}`)
}

/**
 * The text to insert after `@` for a chosen member: their Matrix ID (`localpart:server`) whenever
 * inserting their display name would collide with another member or trigger `@salon` / `@room`.
 */
export function unambiguousMentionLabel(
  member: MentionCandidate,
  members: readonly MentionCandidate[]
): string {
  const duplicate = members.some(
    (other) => other.userId !== member.userId && other.label === member.label
  )
  if ((duplicate || triggersRoomMentionWord(member.label)) && member.userId.startsWith('@')) {
    return member.userId.slice(1)
  }
  return member.label
}

function expandedCandidates(members: readonly MentionCandidate[]): MentionCandidate[] {
  const idsByLabel = new Map<string, Set<string>>()
  for (const { userId, label } of members) {
    if (label === '') continue
    let set = idsByLabel.get(label)
    if (set === undefined) {
      set = new Set<string>()
      idsByLabel.set(label, set)
    }
    set.add(userId)
  }
  const expanded: MentionCandidate[] = [...members]
  for (const { userId, label } of members) {
    if (
      ((idsByLabel.get(label)?.size ?? 0) > 1 || triggersRoomMentionWord(label)) &&
      userId.startsWith('@')
    ) {
      expanded.push({ userId, label: userId.slice(1) })
    }
  }
  return expanded
}

export interface MentionRunContext {
  before: string
  after: string
}

const EMPTY_MENTION_CONTEXT: MentionRunContext = { before: '', after: '' }

function matchedCandidatesIn(
  text: string,
  members: readonly MentionCandidate[],
  context: MentionRunContext = EMPTY_MENTION_CONTEXT
): MentionCandidate[] {
  const expanded = expandedCandidates(members)
  const byLength = expanded
    .filter(({ label }) => label !== '' && !triggersRoomMentionWord(label))
    .sort((a, b) => b.label.length - a.label.length)
  const seen = new Set<string>()
  const matched: MentionCandidate[] = []
  for (let at = text.indexOf('@'); at !== -1; at = text.indexOf('@', at + 1)) {
    const prevChar = at > 0 ? text[at - 1]! : context.before.at(-1)
    if (prevChar !== undefined && !/[\s([{«]/u.test(prevChar)) continue
    const rest = text.slice(at + 1)
    const fullRest = rest + context.after
    const mxid = LEADING_MXID_TOKEN_RE.exec(fullRest)
    const mxidToken =
      mxid !== null && hasMentionBoundaryAfter(fullRest, mxid[0])
        ? mxid[0].replace(/\.+$/u, '')
        : null
    if (mxidToken !== null) {
      if (rest.startsWith(mxidToken)) {
        const exactId = byLength.find(
          ({ userId, label }) => userId === `@${mxidToken}` && label === mxidToken
        )
        if (exactId !== undefined) {
          const key = `${exactId.userId}\n${exactId.label}`
          if (!seen.has(key)) {
            seen.add(key)
            matched.push({ userId: exactId.userId, label: exactId.label })
          }
        }
      }
      continue
    }
    const member = byLength.find(
      ({ label }) => rest.startsWith(label) && hasMentionBoundaryAfter(fullRest, label)
    )
    if (member === undefined) continue
    const distinctIds = new Set(
      byLength.filter(({ label }) => label === member.label).map(({ userId }) => userId)
    )
    if (distinctIds.size !== 1) continue
    const key = `${member.userId}\n${member.label}`
    if (!seen.has(key)) {
      seen.add(key)
      matched.push({ userId: member.userId, label: member.label })
    }
  }
  return matched
}

/**
 * The members the text names, as « @label » followed by the end, a space or punctuation. At each
 * « @ » the longest name wins, so « @Henri Duflot » names Henri Duflot, not also an « Henri ».
 */
export function mentionedIn(
  text: string,
  members: readonly MentionCandidate[],
  context: MentionRunContext = EMPTY_MENTION_CONTEXT
): string[] {
  return [...new Set(matchedCandidatesIn(text, members, context).map(({ userId }) => userId))]
}

/** The words that name the whole room, as Element and other Matrix clients write them. */
export const ROOM_MENTION_WORDS = ['salon', 'room'] as const

/** The longest multi-word query followed after an « @ »: a full name, not a paragraph. */
const LONGEST_QUERY = 48

/** The name's words and every run of them that ends the name: « Miguel Victoria », « Victoria ». */
function nameTails(label: string): string[] {
  const folded = fold(label)
  const tails = [folded]
  for (const match of folded.matchAll(/\s+/gu))
    tails.push(folded.slice(match.index + match[0].length))
  return tails
}

/**
 * The mention being typed at the caret, a multi-word name included: « @Miguel Vic » is still one
 * while a member's name goes on that way, and stops being one at the first word no name has, so
 * the list closes and a « : » after it opens the emoji list again.
 */
export function mentionAtWith(
  text: string,
  caret: number,
  members: readonly MentionCandidate[]
): { start: number; query: string } | null {
  const single = mentionAt(text, caret)
  if (single !== null) return single
  const match = new RegExp(`(^|\\s)@([^\\n@]{1,${LONGEST_QUERY}})$`, 'u').exec(text.slice(0, caret))
  if (match === null) return null
  const query = match[2]!
  // A trailing space is still the name being typed (« @Miguel ») only if a longer name follows.
  if (!/\s/u.test(query) || /^\s/u.test(query)) return null
  const wanted = fold(query)
  const continues = members.some(({ label }) =>
    nameTails(label).some((tail) => tail.startsWith(wanted))
  )
  return continues ? { start: match.index + match[1]!.length, query } : null
}

/** Whether a mention query could still be « @salon » or « @room », once a letter of it is typed. */
export function matchesRoomMention(query: string): boolean {
  // Not on a bare « @ »: the list then is the members, and the whole room is asked for by name.
  const wanted = fold(query)
  return (
    wanted !== '' &&
    !/\s/u.test(wanted) &&
    ROOM_MENTION_WORDS.some((word) => word.startsWith(wanted))
  )
}

/**
 * Whether the text names the whole room, « @salon » or « @room » at the start or after a space,
 * ended by the end, a space or punctuation: what `m.mentions.room` carries.
 */
export function mentionsRoom(
  text: string,
  context: MentionRunContext = EMPTY_MENTION_CONTEXT
): boolean {
  for (let at = text.indexOf('@'); at !== -1; at = text.indexOf('@', at + 1)) {
    const prevChar = at > 0 ? text[at - 1]! : context.before.at(-1)
    if (prevChar !== undefined && !/[\s([{«]/u.test(prevChar)) continue
    const rest = text.slice(at + 1)
    const fullRest = rest + context.after
    for (const word of ROOM_MENTION_WORDS) {
      if (
        rest.slice(0, word.length).toLowerCase() === word &&
        hasMentionBoundaryAfter(fullRest, rest.slice(0, word.length))
      ) {
        return true
      }
    }
  }
  return false
}

/**
 * The members the text names, as the message's HTML links them (`markdownHtml.ts`): each with
 * the label the text writes, so the pill wraps exactly « @label ».
 */
export function mentionTargetsIn(
  text: string,
  members: readonly MentionCandidate[],
  context: MentionRunContext = EMPTY_MENTION_CONTEXT
): { userId: string; label: string }[] {
  const matched = new Set(
    matchedCandidatesIn(text, members, context).map(({ userId, label }) => `${userId}\n${label}`)
  )
  const seen = new Set<string>()
  const targets: { userId: string; label: string }[] = []
  for (const member of expandedCandidates(members)) {
    const key = `${member.userId}\n${member.label}`
    if (!matched.has(key) || seen.has(key)) continue
    seen.add(key)
    targets.push({ userId: member.userId, label: member.label })
  }
  return targets
}
