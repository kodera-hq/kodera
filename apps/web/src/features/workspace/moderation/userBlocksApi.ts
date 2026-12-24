// The people a member blocked in one workspace (Core API 0.79.0). A block is private to the member
// who made it: Core keeps the list, and each client hides what the blocked people write.
//
// These paths are not in the generated `schema.d.ts` yet, so nothing vouches for the shape of an
// answer: every one is checked here, and a malformed one is an error, never a shorter list.

import { coreApi, workspaceBlocksCoreApi } from '../../../api/client'
import { isMatrixUserId } from '../../espace/roomInvitations'
import { POLL_END_EVENT } from '../../polls/pollState'

export interface BlockedMemberRecord {
  readonly id: string
  readonly membershipId: string
  /** `null` while Core knows no Matrix account for the membership. */
  readonly matrixUserId: string | null
  readonly createdAt: string
}

export interface BlockedMembersPage {
  readonly items: readonly BlockedMemberRecord[]
  readonly hasMore: boolean
  readonly nextCursor: string | null
}

/** Core answered 2xx with something the contract does not describe. */
export class InvalidBlocksAnswer extends Error {
  constructor() {
    super('invalid blocks answer')
    this.name = 'InvalidBlocksAnswer'
  }
}

const DEFAULT_PAGE_SIZE = 50
const MAX_PAGE_SIZE = 200
/** Senders one `resolve-senders` request may name. */
export const MAX_RESOLVED_SENDERS = 50

const BLOCKS = '/organisations/{organisation_id}/workspace/blocks'
const BLOCK = '/organisations/{organisation_id}/workspace/blocks/{membership_id}'

const MAX_CURSOR_LENGTH = 512

const UUID = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/
const NIL_UUID = '00000000-0000-0000-0000-000000000000'
const TIMESTAMP = /^(\d{4}-\d{2}-\d{2})T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/
/** The contract closes the record to exactly these fields. */
const BLOCK_FIELDS = ['id', 'membershipId', 'matrixUserId', 'createdAt'] as const

const isId = (value: unknown): value is string =>
  typeof value === 'string' && value !== NIL_UUID && UUID.test(value)

const isCursor = (value: unknown): value is string =>
  typeof value === 'string' && value !== '' && value.length <= MAX_CURSOR_LENGTH

function isTimestamp(value: unknown): value is string {
  if (typeof value !== 'string' || Number.isNaN(Date.parse(value))) return false
  const day = TIMESTAMP.exec(value)?.[1]
  if (day === undefined) return false
  // `Date` reads 30 February as 2 March: only a day that comes back unchanged is on the calendar.
  const midnight = new Date(`${day}T00:00:00Z`)
  return !Number.isNaN(midnight.getTime()) && midnight.toISOString().slice(0, 10) === day
}

interface BlocksInit {
  params: {
    path: Record<string, string>
    query?: Record<string, string | number>
    header?: Record<string, string>
  }
  headers?: Record<string, string>
  body?: unknown
  signal?: AbortSignal
}

/** Shares the Core session, problem handling and transport until `schema.d.ts` carries these paths. */
function send(
  method: 'get' | 'post' | 'delete',
  path: typeof BLOCKS | typeof BLOCK,
  init: BlocksInit
): Promise<{ data?: unknown; response: Response }> {
  const request = workspaceBlocksCoreApi().request as unknown as (
    method: string,
    path: string,
    init: BlocksInit
  ) => Promise<{ data?: unknown; response: Response }>
  return request(method, path, init)
}

function requireId(value: string): string {
  if (!isId(value)) throw new TypeError('A lowercase UUID other than the nil one is required.')
  return value
}

const fieldsOf = (value: unknown): Record<string, unknown> => {
  if (value === null || typeof value !== 'object' || Array.isArray(value))
    throw new InvalidBlocksAnswer()
  return value as Record<string, unknown>
}

function blockedMember(value: unknown): BlockedMemberRecord {
  const raw = fieldsOf(value)
  if (
    Object.keys(raw).length !== BLOCK_FIELDS.length ||
    !BLOCK_FIELDS.every((field) => Object.hasOwn(raw, field))
  )
    throw new InvalidBlocksAnswer()
  const { id, membershipId, matrixUserId, createdAt } = raw
  if (
    !isId(id) ||
    !isId(membershipId) ||
    !(
      matrixUserId === null ||
      (typeof matrixUserId === 'string' && isMatrixUserId(matrixUserId))
    ) ||
    !isTimestamp(createdAt)
  )
    throw new InvalidBlocksAnswer()
  return { id, membershipId, matrixUserId, createdAt }
}

function blockedMembersPage(value: unknown, limit: number): BlockedMembersPage {
  const { data, has_more: hasMore, next_cursor: nextCursor } = fieldsOf(value)
  if (!Array.isArray(data) || data.length > limit || typeof hasMore !== 'boolean')
    throw new InvalidBlocksAnswer()
  // Core gives a cursor exactly when there is a page to read with it.
  if (hasMore ? !isCursor(nextCursor) : nextCursor !== null) throw new InvalidBlocksAnswer()
  const items = data.map(blockedMember)
  if (new Set(items.map((item) => item.membershipId)).size !== items.length)
    throw new InvalidBlocksAnswer()
  return { items, hasMore, nextCursor: nextCursor as string | null }
}

/** One page of the people the member blocked in this workspace. */
export async function listBlockedMembers(
  organisationId: string,
  options: { cursor?: string; limit?: number; signal?: AbortSignal } = {}
): Promise<BlockedMembersPage> {
  const { cursor, limit = DEFAULT_PAGE_SIZE, signal } = options
  if (!Number.isInteger(limit) || limit < 1 || limit > MAX_PAGE_SIZE)
    throw new RangeError('A page holds between 1 and 200 blocks.')
  if (cursor !== undefined && !isCursor(cursor))
    throw new TypeError('A cursor holds between 1 and 512 characters.')
  const { data, response } = await send('get', BLOCKS, {
    params: {
      path: { organisation_id: requireId(organisationId) },
      query: { limit, ...(cursor === undefined ? {} : { cursor }) },
    },
    ...(signal === undefined ? {} : { signal }),
  })
  if (response.status !== 200) throw new InvalidBlocksAnswer()
  return blockedMembersPage(data, limit)
}

/**
 * Blocks a member. Blocking someone already blocked gives the block that stands. A caller that
 * retries after an unknown outcome passes the same `idempotencyKey` again.
 */
export async function blockMember(
  organisationId: string,
  membershipId: string,
  idempotencyKey: string = crypto.randomUUID()
): Promise<BlockedMemberRecord> {
  const { data, response } = await send('post', BLOCKS, {
    params: {
      path: { organisation_id: requireId(organisationId) },
      header: { 'Idempotency-Key': requireId(idempotencyKey) },
    },
    headers: { 'Content-Type': 'application/json' },
    body: { membershipId: requireId(membershipId) },
  })
  if (response.status !== 201 && response.status !== 200) throw new InvalidBlocksAnswer()
  const record = blockedMember(data)
  // A receipt for someone else would hide the wrong person.
  if (record.membershipId !== membershipId) throw new InvalidBlocksAnswer()
  return record
}

/** Unblocks a member. Someone who was not blocked is Core's `404`, raised as `ApiProblem`. */
export async function unblockMember(organisationId: string, membershipId: string): Promise<void> {
  const { response } = await send('delete', BLOCK, {
    params: {
      path: {
        organisation_id: requireId(organisationId),
        membership_id: requireId(membershipId),
      },
    },
  })
  if (response.status !== 204) throw new InvalidBlocksAnswer()
}

/**
 * The memberships behind a channel's senders, as Core verified them. Each sender is asked about
 * once, and at most `MAX_RESOLVED_SENDERS` together. A sender Core does not name is left out.
 * Answers for senders nobody asked about are refused. Core refuses a request that names nobody, so
 * none is sent.
 */
export async function resolveSenderMemberships(
  organisationId: string,
  channelId: string,
  matrixUserIds: readonly string[],
  signal?: AbortSignal
): Promise<ReadonlyMap<string, string>> {
  const asked = new Set(matrixUserIds)
  if (asked.size === 0) return new Map()
  if (asked.size > MAX_RESOLVED_SENDERS)
    throw new RangeError(`One request names at most ${MAX_RESOLVED_SENDERS} senders.`)
  if (![...asked].every(isMatrixUserId)) throw new TypeError('A Matrix user id is required.')
  const { data } = await coreApi().POST(
    '/organisations/{organisation_id}/workspace/reports/resolve-senders',
    {
      params: { path: { organisation_id: requireId(organisationId) } },
      body: { channelId: requireId(channelId), matrixUserIds: [...asked] },
      ...(signal === undefined ? {} : { signal }),
    }
  )
  const answer = fieldsOf(data)
  if (answer['channelId'] !== channelId) throw new InvalidBlocksAnswer()
  const resolved = new Map<string, string>()
  for (const [sender, membershipId] of Object.entries(fieldsOf(answer['members']))) {
    if (!isMatrixUserId(sender) || !asked.has(sender) || !isId(membershipId))
      throw new InvalidBlocksAnswer()
    resolved.set(sender, membershipId)
  }
  return resolved
}

/** Whether a sender is blocked, by Matrix account or by the membership known to be behind it. */
export function isBlockedSender(
  sender: string,
  blockedMatrixIds: ReadonlySet<string>,
  blockedMembershipIds: ReadonlySet<string>,
  senderToMembership: ReadonlyMap<string, string>
): boolean {
  if (blockedMatrixIds.has(sender)) return true
  const membershipId = senderToMembership.get(sender)
  return membershipId !== undefined && blockedMembershipIds.has(membershipId)
}

/**
 * A room's events without those of the blocked people: messages, edits, reactions and votes. The
 * same array when nothing is left out.
 *
 * The end of a poll stays: it shows nothing of who ended it, and without it a closed poll would
 * look open to this member alone.
 */
export function filterBlockedTimelineEvents<
  E extends { readonly sender: string; readonly type: string },
>(
  events: readonly E[],
  blockedMatrixIds: ReadonlySet<string>,
  blockedMembershipIds: ReadonlySet<string>,
  senderToMembership: ReadonlyMap<string, string>
): readonly E[] {
  if (blockedMatrixIds.size === 0 && blockedMembershipIds.size === 0) return events
  const shown = events.filter(
    (event) =>
      event.type === POLL_END_EVENT ||
      !isBlockedSender(event.sender, blockedMatrixIds, blockedMembershipIds, senderToMembership)
  )
  return shown.length === events.length ? events : shown
}
