import { useEffect, useMemo, useRef, useState } from 'react'
import { ApiProblem } from '../../api/client'
import type { AuthLifetime } from '../../auth/authLifetimeContext'
import {
  listBlockedMembers,
  MAX_RESOLVED_SENDERS,
  resolveSenderMemberships,
  type BlockedMemberRecord,
} from '../workspace/moderation/userBlocksApi'
import type { EspaceStoreLike } from './liveViewModel'
import type { BlockedSenders, EspaceSnapshot } from './matrix/store'
import { isMatrixUserId } from './roomInvitations'

/** A list that never ends is a fault of the server's, not a reason to ask for ever. */
const MAX_PAGES = 50
const PAGE_SIZE = 200
const RETRY_MS = 30_000

/**
 * How much of the list an answer gave: all of it, some of it, or none because this Core has no
 * blocks yet (an older one answers 404).
 */
export interface BlockedMembersAnswer {
  readonly outcome: 'complete' | 'partial' | 'unsupported'
  readonly members: readonly BlockedMemberRecord[]
}

/** Whether this Core has ever given a page of the list: a 404 is then a failure, not an older Core. */
export interface BlocksSupport {
  confirmed: boolean
}

/**
 * Every page of the list. Never rejects: a page that fails leaves the ones already read. Marks
 * `support` as soon as a page is read.
 */
export async function readBlockedMembers(
  organisationId: string,
  signal: AbortSignal,
  support: BlocksSupport = { confirmed: false }
): Promise<BlockedMembersAnswer> {
  const members: BlockedMemberRecord[] = []
  const cursors = new Set<string>()
  let cursor: string | undefined
  try {
    for (let page = 0; page < MAX_PAGES; page += 1) {
      const answer = await listBlockedMembers(organisationId, {
        limit: PAGE_SIZE,
        signal,
        ...(cursor === undefined ? {} : { cursor }),
      })
      support.confirmed = true
      members.push(...answer.items)
      if (answer.nextCursor === null) return { outcome: 'complete', members }
      if (cursors.has(answer.nextCursor)) break
      cursors.add(answer.nextCursor)
      cursor = answer.nextCursor
    }
  } catch (error) {
    if (!support.confirmed && error instanceof ApiProblem && error.status === 404)
      return { outcome: 'unsupported', members }
  }
  return { outcome: 'partial', members }
}

/**
 * The list to go by after an answer: only a complete one may bring somebody back. A Matrix account
 * once known for a member still listed stays known when an answer no longer names it, since nothing
 * else may hide what that account wrote; a newer account replaces it.
 */
export function knownBlockedMembers(
  known: readonly BlockedMemberRecord[],
  answer: BlockedMembersAnswer
): readonly BlockedMemberRecord[] {
  const before = new Map(known.map((member) => [member.membershipId, member]))
  const next = new Map(answer.outcome === 'complete' ? [] : before)
  for (const member of answer.members) {
    const matrixUserId =
      member.matrixUserId ??
      next.get(member.membershipId)?.matrixUserId ??
      before.get(member.membershipId)?.matrixUserId ??
      null
    next.set(
      member.membershipId,
      matrixUserId === member.matrixUserId ? member : { ...member, matrixUserId }
    )
  }
  return [...next.values()]
}

/** What is known for one member in one organisation; another key starts from nothing. */
interface Known {
  readonly key: string
  readonly members: readonly BlockedMemberRecord[]
  readonly senders: ReadonlyMap<string, string>
}

const NOBODY: BlockedSenders = {
  matrixIds: new Set(),
  membershipIds: new Set(),
  senderToMembership: new Map(),
}

const nothingKnown = (key: string): Known => ({ key, members: [], senders: new Map() })
const knownFor = (state: Known, key: string) => (state.key === key ? state : nothingKnown(key))

export interface UseBlockedMembersOptions {
  store: EspaceStoreLike
  snapshot: EspaceSnapshot
  organisationId: string
  channelId: string | undefined
  /** The signed-in member's Matrix user id; none leaves the store alone. */
  userId: string | undefined
  lifetime: AuthLifetime | null
}

/**
 * Hides from the store the people the member blocked in this organisation. The list is read when
 * the workspace opens and again when the member comes back to the page, since a block may be made
 * on another device. A failed read never brings anybody back; another organisation or another
 * session starts from nothing. A sign-out, another store and the end of the view each empty the
 * list the store was given.
 */
export function useBlockedMembers({
  store,
  snapshot,
  organisationId,
  channelId,
  userId,
  lifetime,
}: UseBlockedMembersOptions): void {
  const enabled = userId !== undefined && lifetime !== null
  const key = `${organisationId}\n${userId ?? ''}`
  const [state, setState] = useState<Known>(() => nothingKnown(key))
  // Nothing of the last key's is used, even in the first render of a new one.
  const known = useMemo(() => knownFor(state, key), [state, key])
  const support = useRef<BlocksSupport>({ confirmed: false })
  /** When each sender may be asked about again, by key, channel and sender. */
  const askAfter = useRef(new Map<string, number>())

  // Everything learned belongs to one member in one organisation, and goes with them.
  useEffect(() => {
    if (!enabled) return
    return () => {
      support.current = { confirmed: false }
      askAfter.current = new Map()
      setState(nothingKnown(''))
    }
  }, [enabled, key])

  useEffect(() => {
    if (!enabled) return
    return () => store.setWorkspaceContext?.({ blocked: NOBODY })
  }, [enabled, store])

  useEffect(() => {
    if (!enabled || lifetime === null) return
    const controller = new AbortController()
    let reading = false
    let settled = false
    let timer: ReturnType<typeof setTimeout> | undefined
    const read = async () => {
      if (reading || controller.signal.aborted || !lifetime.hasUsableCredential()) return
      reading = true
      clearTimeout(timer)
      const answer = await readBlockedMembers(organisationId, controller.signal, support.current)
      reading = false
      if (controller.signal.aborted) return
      settled = answer.outcome !== 'partial'
      setState((current) => {
        const before = knownFor(current, key)
        return { ...before, members: knownBlockedMembers(before.members, answer) }
      })
      if (!settled) timer = setTimeout(() => void read(), RETRY_MS)
    }
    const onVisible = () => {
      if (document.visibilityState === 'visible') void read()
    }
    const onSession = () => {
      if (!settled) void read()
    }
    const unsubscribe = lifetime.subscribe(onSession)
    document.addEventListener('visibilitychange', onVisible)
    void read()
    return () => {
      controller.abort()
      clearTimeout(timer)
      unsubscribe()
      document.removeEventListener('visibilitychange', onVisible)
    }
  }, [enabled, lifetime, organisationId, key])

  // Core may not know a blocked member's Matrix account. The channel's senders are then asked
  // for by membership, as an abuse report does.
  const unnamed = known.members.some((member) => member.matrixUserId === null)
  const room = enabled && channelId !== undefined ? snapshot.channels.get(channelId) : undefined
  const roomId = room?.state === 'resolved' ? room.roomId : undefined
  useEffect(() => {
    if (!enabled || !unnamed || channelId === undefined || roomId === undefined) return
    const asked = askAfter.current
    const now = Date.now()
    const slot = (sender: string) => `${key}\n${channelId}\n${sender}`
    const senders = [...(store.getSenders?.(roomId) ?? [])]
      .filter(
        (sender) =>
          sender !== userId &&
          // One impossible id would have the whole request refused.
          isMatrixUserId(sender) &&
          !known.senders.has(sender) &&
          (asked.get(slot(sender)) ?? 0) <= now
      )
      .slice(0, MAX_RESOLVED_SENDERS)
    if (senders.length === 0) return
    for (const sender of senders) asked.set(slot(sender), Number.POSITIVE_INFINITY)
    resolveSenderMemberships(organisationId, channelId, senders).then(
      (resolved) => {
        // The answer of an organisation or a session since left is dropped.
        if (askAfter.current !== asked) return
        setState((current) => {
          if (current.key !== key) return current
          // A new state also when nobody was resolved, so the next senders are asked about.
          return { ...current, senders: new Map([...current.senders, ...resolved]) }
        })
      },
      () => {
        for (const sender of senders) asked.set(slot(sender), Date.now() + RETRY_MS)
      }
    )
  }, [enabled, unnamed, channelId, roomId, key, known, organisationId, snapshot, store, userId])

  useEffect(() => {
    if (!enabled) return
    store.setWorkspaceContext?.({
      blocked: {
        matrixIds: new Set(
          known.members.flatMap(({ matrixUserId }) => (matrixUserId === null ? [] : [matrixUserId]))
        ),
        membershipIds: new Set(known.members.map((member) => member.membershipId)),
        senderToMembership: known.senders,
      },
    })
  }, [enabled, store, known])
}
