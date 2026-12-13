// Session-scoped People state for interactive local workspaces only.
import { HttpResponse } from 'msw/http'
import type { components } from '../../api/schema'
import { problem } from '../problem'

type Membership = components['schemas']['Membership']
type Invitation = components['schemas']['Invitation']
type Batch = components['schemas']['InvitationBatchResult']
interface PeopleState {
  members: Membership[]
  invitations: Invitation[]
  versions: Record<string, number>
  replays: Record<string, { signature: string; response: Batch | Invitation }>
}
const memory = new Map<string, PeopleState>()
const readFailedOnLastLoad = new Set<string>()
type ColdInviteRow = {
  email: string
  role: components['schemas']['InvitationRole']
  invalid?: boolean | undefined
  invitation?: Invitation | undefined
  membership?: Membership | undefined
}
type PendingOp =
  | {
      kind: 'deleteMember'
      memberId: string
      ifMatch: string | null
      expectedRole: Membership['role']
      expectedState: Membership['state']
      createdAt: string
      updatedAt: string
    }
  | {
      kind: 'patchMember'
      memberId: string
      role?: Membership['role'] | undefined
      state?: Membership['state'] | undefined
      baseRole: Membership['role']
      baseState: Membership['state']
      updatedAt: string
    }
  | {
      kind: 'invite'
      key: string
      signature: string
      realm: string
      selfId: string
      now: string
      rows: ColdInviteRow[]
    }
  | { kind: 'deleteInvitation'; invitationId: string }
  | { kind: 'resendInvitation'; invitationId: string; key: string; lastSentAt: string }
const pendingOps = new Map<string, PendingOp[]>()
const pendingBaseSeed = new Map<string, PeopleState>()
const pendingBaseSeedFromStorage = new Set<string>()
const loadedFromStorage = new Set<string>()
type MemAliasMeta = {
  targetId: string
  ownerInvId: string
  ownerEmail: string
}
const committedInvAliases = new Map<string, Map<string, string>>()
const committedMemAliases = new Map<string, Map<string, string>>()
const committedMemAliasMeta = new Map<string, Map<string, MemAliasMeta>>()
const resolvedInvAliases = new Map<string, Map<string, string>>()
const resolvedMemAliases = new Map<string, Map<string, string>>()
const resolvedMemAliasMeta = new Map<string, Map<string, MemAliasMeta>>()
export function resetPeopleState() {
  memory.clear()
  pendingOps.clear()
  pendingBaseSeed.clear()
  pendingBaseSeedFromStorage.clear()
  loadedFromStorage.clear()
  readFailedOnLastLoad.clear()
  committedInvAliases.clear()
  committedMemAliases.clear()
  committedMemAliasMeta.clear()
  resolvedInvAliases.clear()
  resolvedMemAliases.clear()
  resolvedMemAliasMeta.clear()
}
function commitActiveAliases(id: string) {
  const inv = resolvedInvAliases.get(id)
  if (inv && inv.size > 0) committedInvAliases.set(id, new Map(inv))
  else committedInvAliases.delete(id)
  const mem = resolvedMemAliases.get(id)
  if (mem && mem.size > 0) committedMemAliases.set(id, new Map(mem))
  else committedMemAliases.delete(id)
  const memMeta = resolvedMemAliasMeta.get(id)
  if (memMeta && memMeta.size > 0) committedMemAliasMeta.set(id, new Map(memMeta))
  else committedMemAliasMeta.delete(id)
}
function seedState(initial: Membership[]): PeopleState {
  return {
    members: structuredClone(initial),
    invitations: [],
    versions: {},
    replays: {},
  }
}
function removedProjection(found: Membership) {
  return {
    id: found.id,
    organisation_id: found.organisation_id,
    role: found.role,
    state: 'removed' as const,
    created_at: found.created_at,
    updated_at: found.updated_at,
  }
}
function resolveMemberId(id: string | undefined, memberId: string): string {
  if (id) return resolvedMemAliases.get(id)?.get(memberId) ?? memberId
  for (const aliases of resolvedMemAliases.values()) {
    const resolved = aliases.get(memberId)
    if (resolved) return resolved
  }
  return memberId
}
function appendPendingOp(id: string, op: PendingOp) {
  const ops = pendingOps.get(id) ?? []
  ops.push(structuredClone(op))
  pendingOps.set(id, ops)
}
const prefix = 'kodera.demo.people.'
function fnv1a32(seed: number, input: string): number {
  let hash = seed >>> 0
  for (let i = 0; i < input.length; i++) {
    hash ^= input.charCodeAt(i)
    hash = Math.imul(hash, 0x01000193)
  }
  return hash >>> 0
}
function seededUuid(key: string): string {
  const p1 = fnv1a32(0x811c9dc5, `${key}:0`).toString(16).padStart(8, '0')
  const p2 = (fnv1a32(0x9e3779b9, `${key}:1`) >>> 16).toString(16).padStart(4, '0')
  const p3 = ((0x4000 | (fnv1a32(0x85ebca6b, `${key}:2`) & 0x0fff)) >>> 0)
    .toString(16)
    .padStart(4, '0')
  const p4 = ((0x8000 | (fnv1a32(0xc2b2ae35, `${key}:3`) & 0x3fff)) >>> 0)
    .toString(16)
    .padStart(4, '0')
  const p5a = fnv1a32(0x27d4eb2f, `${key}:4`).toString(16).padStart(8, '0')
  const p5b = (fnv1a32(0x165667b1, `${key}:5`) >>> 16).toString(16).padStart(4, '0')
  return `${p1}-${p2}-${p3}-${p4}-${p5a}${p5b}`
}
export function reconcileLegacyInvitations(id: string, state: PeopleState): PeopleState {
  const next = structuredClone(state)
  const backfillReplay = (invId: string, membershipId: string) => {
    for (const entry of Object.values(next.replays)) {
      const res = entry.response
      if ('results' in res && Array.isArray(res.results)) {
        for (const row of res.results) {
          if (
            row.outcome === 'created' &&
            row.invitation &&
            row.invitation.id === invId &&
            !row.invitation.membership_id
          ) {
            row.invitation.membership_id = membershipId
          }
        }
      } else if ('id' in res && res.id === invId && !res.membership_id) {
        res.membership_id = membershipId
      }
    }
  }
  const usedMemberIds = new Set(next.members.map((m) => m.id))
  const claimedByPendingInv = new Set(
    next.invitations
      .filter(
        (inv) =>
          inv.state === 'pending' &&
          typeof inv.membership_id === 'string' &&
          inv.membership_id.length > 0
      )
      .map((inv) => inv.membership_id as string)
  )
  const createInvitedMember = (inv: Invitation, membershipId: string) => {
    usedMemberIds.add(membershipId)
    claimedByPendingInv.add(membershipId)
    inv.membership_id = membershipId
    backfillReplay(inv.id, membershipId)
    next.members.push({
      id: membershipId,
      organisation_id: id,
      person_id: null,
      identity_id: null,
      email: inv.email,
      display_name: null,
      role: inv.role,
      state: 'invited',
      source: 'invitation',
      account_kind: 'hosted',
      mfa_enrolled: false,
      last_seen_at: null,
      created_at: inv.created_at,
      updated_at: inv.last_sent_at ?? inv.created_at,
    })
  }
  const linkExisting = (inv: Invitation, existing: Membership) => {
    if (!inv.membership_id) inv.membership_id = existing.id
    if (existing.state === 'invited') existing.person_id = null
    claimedByPendingInv.add(existing.id)
    backfillReplay(inv.id, inv.membership_id)
  }
  for (const inv of next.invitations) {
    if (inv.state !== 'pending') continue
    if (!(typeof inv.membership_id === 'string' && inv.membership_id.length > 0)) continue
    const existing = next.members.find((m) => m.id === inv.membership_id)
    if (existing !== undefined) linkExisting(inv, existing)
    else createInvitedMember(inv, inv.membership_id)
  }
  for (const inv of next.invitations) {
    if (inv.state !== 'pending') continue
    if (typeof inv.membership_id === 'string' && inv.membership_id.length > 0) continue
    const existingByEmail = next.members.find(
      (m) =>
        m.state === 'invited' &&
        !claimedByPendingInv.has(m.id) &&
        m.email?.toLowerCase() === inv.email.toLowerCase()
    )
    if (existingByEmail !== undefined) linkExisting(inv, existingByEmail)
  }
  for (const inv of next.invitations) {
    if (inv.state !== 'pending') continue
    if (typeof inv.membership_id === 'string' && inv.membership_id.length > 0) continue
    const existingById = next.members.find(
      (m) =>
        m.state === 'invited' &&
        !claimedByPendingInv.has(m.id) &&
        m.id === inv.id &&
        (!m.email || m.email.toLowerCase() === inv.email.toLowerCase())
    )
    if (existingById !== undefined) {
      linkExisting(inv, existingById)
      continue
    }
    let membershipId = seededUuid(`legacy-membership:${inv.id}`)
    let attempt = 1
    while (usedMemberIds.has(membershipId) || claimedByPendingInv.has(membershipId)) {
      membershipId = seededUuid(`legacy-membership:${inv.id}:collision:${attempt++}`)
    }
    createInvitedMember(inv, membershipId)
  }
  return next
}
function parseStoredState(id: string, raw: string): PeopleState | null {
  try {
    const value: unknown = JSON.parse(raw)
    if (value && typeof value === 'object') {
      const state = value as PeopleState
      if (
        Array.isArray(state.members) &&
        state.members.every((member) => member.organisation_id === id) &&
        Array.isArray(state.invitations) &&
        state.invitations.every((invitation) => invitation.organisation_id === id) &&
        state.versions &&
        state.replays
      )
        return state
    }
  } catch {
    return null
  }
  return null
}
function collectLegacyClaims(
  sources: readonly PeopleState[],
  excludeInvId: string,
  ownerEmail?: string
): { claimedMemIds: Set<string>; hasOtherSameEmailClaim: boolean } {
  const claimedMemIds = new Set<string>()
  let hasOtherSameEmailClaim = false
  const ownerEmailLower = ownerEmail?.toLowerCase()
  const claimLegacyInvitation = (inv: Invitation) => {
    if (ownerEmailLower !== undefined && inv.email.toLowerCase() === ownerEmailLower) {
      hasOtherSameEmailClaim = true
    }
    if (inv.membership_id) claimedMemIds.add(inv.membership_id)
    claimedMemIds.add(seededUuid(`legacy-membership:${inv.id}`))
    claimedMemIds.add(inv.id)
  }
  for (const source of sources) {
    for (const inv of source.invitations) {
      if (inv.id !== excludeInvId) claimLegacyInvitation(inv)
    }
    for (const entry of Object.values(source.replays)) {
      const res = entry.response
      if ('results' in res && Array.isArray(res.results)) {
        for (const item of res.results) {
          if (
            item.outcome === 'created' &&
            item.invitation &&
            item.invitation.id !== excludeInvId
          ) {
            claimLegacyInvitation(item.invitation)
          }
        }
      } else if ('id' in res && res.id !== excludeInvId) {
        claimLegacyInvitation(res)
      }
    }
  }
  return { claimedMemIds, hasOtherSameEmailClaim }
}
function resolveLegacyFallbackMembershipId(
  canonical: Pick<Invitation, 'id' | 'email'>,
  rawState: PeopleState,
  reconciled: PeopleState
): string | undefined {
  const { claimedMemIds, hasOtherSameEmailClaim } = collectLegacyClaims(
    [rawState, reconciled],
    canonical.id,
    canonical.email
  )
  const isUnclaimedLegacyTombstone = (m: Membership) =>
    m.state === 'removed' && m.person_id === null && !claimedMemIds.has(m.id)
  const matchingResendReceipts = Object.values(reconciled.replays)
    .map((entry) => entry.response)
    .filter(
      (res): res is Invitation => !('results' in res) && 'id' in res && res.id === canonical.id
    )
  if (matchingResendReceipts.length > 0) {
    return matchingResendReceipts
      .map((res) => res.membership_id)
      .find(
        (mid): mid is string =>
          typeof mid === 'string' &&
          mid.length > 0 &&
          reconciled.members.some((m) => m.id === mid && isUnclaimedLegacyTombstone(m))
      )
  }
  const byDerived = reconciled.members.find(
    (m) => isUnclaimedLegacyTombstone(m) && m.id === seededUuid(`legacy-membership:${canonical.id}`)
  )?.id
  if (byDerived) return byDerived
  const byInvId = reconciled.members.find(
    (m) => isUnclaimedLegacyTombstone(m) && m.id === canonical.id
  )?.id
  if (byInvId) return byInvId
  if (hasOtherSameEmailClaim) return undefined
  const matches = reconciled.members.filter(
    (m) => isUnclaimedLegacyTombstone(m) && m.email?.toLowerCase() === canonical.email.toLowerCase()
  )
  return matches.length === 1 ? matches[0]!.id : undefined
}
function nonEmptyId(value: string | null | undefined): string | undefined {
  return typeof value === 'string' && value.length > 0 ? value : undefined
}
function rawExplicitMembershipId(state: PeopleState, invId: string): string | undefined {
  const fromLive = nonEmptyId(state.invitations.find((inv) => inv.id === invId)?.membership_id)
  if (fromLive) return fromLive
  for (const entry of Object.values(state.replays)) {
    const res = entry.response
    if ('results' in res && Array.isArray(res.results)) {
      for (const item of res.results) {
        if (item.outcome === 'created' && item.invitation?.id === invId) {
          const fromBatch = nonEmptyId(item.invitation.membership_id)
          if (fromBatch) return fromBatch
        }
      }
    }
  }
  return undefined
}
function ownerBatchReceiptMembershipIds(
  sources: readonly PeopleState[],
  ownerInvId: string
): Set<string> {
  const ids = new Set<string>()
  for (const source of sources) {
    for (const entry of Object.values(source.replays)) {
      const res = entry.response
      if ('results' in res && Array.isArray(res.results)) {
        for (const item of res.results) {
          if (item.outcome === 'created' && item.invitation?.id === ownerInvId) {
            const mid = nonEmptyId(item.invitation.membership_id)
            if (mid) ids.add(mid)
          }
        }
      }
    }
  }
  return ids
}
function ownerPresentInState(state: PeopleState, ownerInvId: string): boolean {
  if (state.invitations.some((inv) => inv.id === ownerInvId)) return true
  for (const entry of Object.values(state.replays)) {
    const res = entry.response
    if ('results' in res && Array.isArray(res.results)) {
      if (
        res.results.some((item) => item.outcome === 'created' && item.invitation?.id === ownerInvId)
      ) {
        return true
      }
    } else if ('id' in res && res.id === ownerInvId) {
      return true
    }
  }
  return false
}
function isMemAliasTargetValid(
  meta: MemAliasMeta,
  rawState: PeopleState,
  reconciled: PeopleState
): boolean {
  if (!ownerPresentInState(reconciled, meta.ownerInvId)) return false
  const ownerInvRecords = reconciled.invitations.filter((inv) => inv.id === meta.ownerInvId)
  if (
    ownerInvRecords.some((inv) => {
      const mid = nonEmptyId(inv.membership_id)
      return mid !== undefined && mid !== meta.targetId
    })
  ) {
    return false
  }
  const ownerPendingInv = ownerInvRecords.find((inv) => inv.state === 'pending')
  const ownerPendingMemId = nonEmptyId(ownerPendingInv?.membership_id)
  const ownerBatchIds = ownerBatchReceiptMembershipIds([rawState, reconciled], meta.ownerInvId)
  if ([...ownerBatchIds].some((mid) => mid !== meta.targetId)) return false
  const { claimedMemIds } = collectLegacyClaims(
    [rawState, reconciled],
    meta.ownerInvId,
    meta.ownerEmail
  )
  if (claimedMemIds.has(meta.targetId)) return false
  const target = reconciled.members.find((m) => m.id === meta.targetId)
  if (!target || target.person_id !== null) return false
  const ownerEmailLower = meta.ownerEmail.toLowerCase()
  if (ownerPendingMemId === meta.targetId) {
    return (
      target.state === 'invited' &&
      typeof target.email === 'string' &&
      target.email.toLowerCase() === ownerEmailLower
    )
  }
  if (target.state !== 'removed') return false
  if (rawExplicitMembershipId(rawState, meta.ownerInvId) !== meta.targetId) {
    return (
      resolveLegacyFallbackMembershipId(
        { id: meta.ownerInvId, email: meta.ownerEmail },
        rawState,
        reconciled
      ) === meta.targetId
    )
  }
  return true
}
function filterValidMemAliases(
  aliases: Map<string, string> | undefined,
  metaMap: Map<string, MemAliasMeta> | undefined,
  rawState: PeopleState,
  reconciled: PeopleState
): { aliases: Map<string, string>; meta: Map<string, MemAliasMeta> } {
  const nextAliases = new Map<string, string>()
  const nextMeta = new Map<string, MemAliasMeta>()
  if (!aliases) return { aliases: nextAliases, meta: nextMeta }
  for (const [tempMemId, targetId] of aliases) {
    const meta = metaMap?.get(tempMemId)
    if (!meta) {
      nextAliases.set(tempMemId, targetId)
      continue
    }
    if (!isMemAliasTargetValid(meta, rawState, reconciled)) continue
    nextAliases.set(tempMemId, targetId)
    nextMeta.set(tempMemId, meta)
  }
  return { aliases: nextAliases, meta: nextMeta }
}
function pruneStaleAliasesForLoadedState(
  id: string,
  rawState: PeopleState,
  reconciled: PeopleState
) {
  const resolved = filterValidMemAliases(
    resolvedMemAliases.get(id),
    resolvedMemAliasMeta.get(id),
    rawState,
    reconciled
  )
  if (resolved.aliases.size > 0) resolvedMemAliases.set(id, resolved.aliases)
  else resolvedMemAliases.delete(id)
  if (resolved.meta.size > 0) resolvedMemAliasMeta.set(id, resolved.meta)
  else resolvedMemAliasMeta.delete(id)

  const committed = filterValidMemAliases(
    committedMemAliases.get(id),
    committedMemAliasMeta.get(id),
    rawState,
    reconciled
  )
  if (committed.aliases.size > 0) committedMemAliases.set(id, committed.aliases)
  else committedMemAliases.delete(id)
  if (committed.meta.size > 0) committedMemAliasMeta.set(id, committed.meta)
  else committedMemAliasMeta.delete(id)
}
function applyPendingOps(
  id: string,
  stored: PeopleState,
  ops: PendingOp[],
  committedInv?: Map<string, string>,
  committedMem?: Map<string, string>,
  committedMemMeta?: Map<string, MemAliasMeta>,
  fromEmptyStorage = false
): {
  state: PeopleState
  inviteAlias: Map<string, string>
  memberAlias: Map<string, string>
  memberAliasMeta: Map<string, MemAliasMeta>
} {
  const base = reconcileLegacyInvitations(id, stored)
  const inviteAlias = new Map<string, string>(committedInv)
  const memberAlias = new Map<string, string>(committedMem)
  const memberAliasMeta = new Map<string, MemAliasMeta>(committedMemMeta)
  for (const op of ops) {
    if (op.kind === 'deleteMember') {
      const targetMemberId = memberAlias.get(op.memberId) ?? op.memberId
      const target = base.members.find((member) => member.id === targetMemberId)
      if (!target || target.state === 'removed') continue
      const expectedEtag = peopleEtag(base, targetMemberId)
      const aliasedEtag = peopleEtag(base, targetMemberId, op.memberId)
      if (
        op.ifMatch !== null &&
        ((op.ifMatch !== expectedEtag && op.ifMatch !== aliasedEtag) ||
          target.role !== op.expectedRole ||
          target.state !== op.expectedState)
      ) {
        continue
      }
      if (!(
        target.role === 'org_owner' &&
        target.state === 'active' &&
        base.members.filter((m) => m.role === 'org_owner' && m.state === 'active').length <= 1
      )) {
        if (fromEmptyStorage) target.created_at = op.createdAt
        target.state = 'removed'
        target.updated_at = op.updatedAt
        base.invitations = base.invitations.filter((inv) => inv.membership_id !== targetMemberId)
      }
      continue
    }
    if (op.kind === 'patchMember') {
      const targetMemberId = memberAlias.get(op.memberId) ?? op.memberId
      const target = base.members.find(
        (member) =>
          member.id === targetMemberId && member.state !== 'invited' && member.state !== 'removed'
      )
      if (target) {
        const applyRole = op.role !== undefined && target.role === op.baseRole
        const applyState = op.state !== undefined && target.state === op.baseState
        if (applyRole || applyState) {
          const nextRole = applyRole ? op.role! : target.role
          const nextState = applyState ? op.state! : target.state
          const changed = nextRole !== target.role || nextState !== target.state
          const wouldLoseLastOwner =
            target.role === 'org_owner' &&
            target.state === 'active' &&
            (nextRole !== 'org_owner' || nextState !== 'active') &&
            base.members.filter((m) => m.role === 'org_owner' && m.state === 'active').length <= 1
          if (changed && !wouldLoseLastOwner) {
            target.role = nextRole
            target.state = nextState
            target.updated_at = op.updatedAt
            base.versions[targetMemberId] = (base.versions[targetMemberId] ?? 1) + 1
          }
        }
      }
      continue
    }
    if (op.kind === 'invite') {
      const existingReplay = base.replays[`invite:${op.key}`]
      if (existingReplay) {
        if (existingReplay.signature === op.signature) {
          const replayBatch = existingReplay.response as Batch
          op.rows.forEach((row, index) => {
            const email = row.email.toLowerCase()
            const tempInvId =
              row.invitation?.id ?? seededUuid(`outage-inv:${id}:${op.key}:${index}:${email}`)
            const tempMemId =
              row.membership?.id ?? seededUuid(`outage-mem:${id}:${op.key}:${index}:${email}`)
            const resultRow = replayBatch.results[index]
            const canonical = resultRow?.outcome === 'created' ? resultRow.invitation : null
            if (canonical) {
              inviteAlias.set(tempInvId, canonical.id)
              const directMembershipId =
                nonEmptyId(canonical.membership_id) ??
                nonEmptyId(base.invitations.find((inv) => inv.id === canonical.id)?.membership_id)
              const fallbackMembershipId = directMembershipId
                ? undefined
                : resolveLegacyFallbackMembershipId(canonical, stored, base)
              const canonicalMembershipId = directMembershipId ?? fallbackMembershipId
              const candidateMeta = canonicalMembershipId
                ? {
                    targetId: canonicalMembershipId,
                    ownerInvId: canonical.id,
                    ownerEmail: canonical.email,
                  }
                : null
              if (candidateMeta && isMemAliasTargetValid(candidateMeta, stored, base)) {
                memberAlias.set(tempMemId, candidateMeta.targetId)
                memberAliasMeta.set(tempMemId, candidateMeta)
              } else {
                memberAlias.delete(tempMemId)
                memberAliasMeta.delete(tempMemId)
              }
            }
          })
        }
        continue
      }
      const batch: Batch = { created: 0, skipped: 0, failed: 0, results: [] }
      for (const [rowIndex, row] of op.rows.entries()) {
        if (row.invalid) {
          batch.failed++
          batch.results.push({ email: row.email, outcome: 'invalid_email', invitation: null })
          continue
        }
        const email = row.email.toLowerCase()
        if (
          base.members.some(
            (m) =>
              m.state !== 'removed' && m.state !== 'invited' && m.email?.toLowerCase() === email
          )
        ) {
          batch.skipped++
          batch.results.push({ email, outcome: 'already_member', invitation: null })
          continue
        }
        const existingPending = base.invitations.find(
          (inv) => inv.email.toLowerCase() === email && inv.state === 'pending'
        )
        if (existingPending) {
          batch.skipped++
          batch.results.push({ email, outcome: 'already_invited', invitation: null })
          continue
        }
        const deterministicInvId = seededUuid(`outage-inv:${id}:${op.key}:${rowIndex}:${email}`)
        const deterministicMemId = seededUuid(`outage-mem:${id}:${op.key}:${rowIndex}:${email}`)
        const invCopy: Invitation = row.invitation
          ? structuredClone(row.invitation)
          : {
              id: deterministicInvId,
              organisation_id: id,
              email,
              role: row.role,
              state: 'pending',
              realm: op.realm,
              invited_by: op.selfId,
              expires_at: new Date(Date.parse(op.now) + 7 * 86_400_000).toISOString(),
              accepted_at: null,
              membership_id: deterministicMemId,
              sent_count: 1,
              last_sent_at: op.now,
              created_at: op.now,
            }
        const membershipId = invCopy.membership_id ?? deterministicMemId
        invCopy.membership_id = membershipId
        const memCopy: Membership = row.membership
          ? structuredClone(row.membership)
          : {
              id: membershipId,
              organisation_id: id,
              person_id: null,
              identity_id: null,
              email,
              display_name: null,
              role: row.role,
              state: 'invited',
              source: 'invitation',
              account_kind: 'hosted',
              mfa_enrolled: false,
              last_seen_at: null,
              created_at: op.now,
              updated_at: op.now,
            }
        base.invitations.push(invCopy)
        if (!base.members.some((m) => m.id === memCopy.id)) base.members.push(memCopy)
        batch.created++
        batch.results.push({
          email,
          outcome: 'created',
          invitation: structuredClone(invCopy),
        })
      }
      base.replays[`invite:${op.key}`] = {
        signature: op.signature,
        response: structuredClone(batch),
      }
      continue
    }
    if (op.kind === 'deleteInvitation') {
      const targetInvId = inviteAlias.get(op.invitationId) ?? op.invitationId
      const target = base.invitations.find((inv) => inv.id === targetInvId)
      if (target) {
        base.invitations = base.invitations.filter((inv) => inv.id !== targetInvId)
        base.members = base.members.filter(
          (member) => !(member.state === 'invited' && member.id === target.membership_id)
        )
      }
      continue
    }
    if (op.kind === 'resendInvitation') {
      const targetInvId = inviteAlias.get(op.invitationId) ?? op.invitationId
      const replayKey = `resend:${targetInvId}:${op.key}`
      const target = base.invitations.find((inv) => inv.id === targetInvId)
      if (target && !(replayKey in base.replays)) {
        target.sent_count = (target.sent_count ?? 1) + 1
        target.last_sent_at = op.lastSentAt
        base.replays[replayKey] = { signature: targetInvId, response: { ...target } }
      }
    }
  }
  const validated = filterValidMemAliases(memberAlias, memberAliasMeta, base, base)
  return {
    state: base,
    inviteAlias,
    memberAlias: validated.aliases,
    memberAliasMeta: validated.meta,
  }
}

export function readPeopleState(id: string, initial: Membership[]): PeopleState {
  const fresh = (): PeopleState => ({
    members: initial,
    invitations: [],
    versions: {},
    replays: {},
  })
  try {
    const stored = sessionStorage.getItem(prefix + id)
    const hadReadFailure = readFailedOnLastLoad.delete(id)
    const ops = pendingOps.get(id)
    if (ops && ops.length > 0) {
      const parsedStored = stored ? parseStoredState(id, stored) : null
      const base = parsedStored ?? structuredClone(pendingBaseSeed.get(id) ?? seedState(initial))
      const baseSnapshot = structuredClone(base)
      const effectiveCommitted = filterValidMemAliases(
        committedMemAliases.get(id),
        committedMemAliasMeta.get(id),
        base,
        reconcileLegacyInvitations(id, base)
      )
      const {
        state: merged,
        inviteAlias,
        memberAlias,
        memberAliasMeta,
      } = applyPendingOps(
        id,
        base,
        ops,
        committedInvAliases.get(id),
        effectiveCommitted.aliases,
        effectiveCommitted.meta,
        parsedStored === null && !pendingBaseSeedFromStorage.has(id)
      )
      if (inviteAlias.size > 0) resolvedInvAliases.set(id, new Map(inviteAlias))
      else resolvedInvAliases.delete(id)
      if (memberAlias.size > 0) resolvedMemAliases.set(id, new Map(memberAlias))
      else resolvedMemAliases.delete(id)
      if (memberAliasMeta.size > 0) resolvedMemAliasMeta.set(id, new Map(memberAliasMeta))
      else resolvedMemAliasMeta.delete(id)
      if (parsedStored !== null) {
        pendingBaseSeed.set(id, baseSnapshot)
        pendingBaseSeedFromStorage.add(id)
      }
      memory.set(id, structuredClone(merged))
      try {
        sessionStorage.setItem(prefix + id, JSON.stringify(merged))
        pendingOps.delete(id)
        commitActiveAliases(id)
        loadedFromStorage.add(id)
        pendingBaseSeed.set(id, structuredClone(merged))
        pendingBaseSeedFromStorage.add(id)
      } catch {
        /* Keep pendingOps and committed aliases intact until storage write succeeds. */
      }
      return reconcileLegacyInvitations(id, merged)
    }
    if (!stored) {
      const resetToFresh =
        !pendingBaseSeed.has(id) || (!hadReadFailure && loadedFromStorage.has(id))
      if (resetToFresh) {
        memory.delete(id)
        committedInvAliases.delete(id)
        committedMemAliases.delete(id)
        committedMemAliasMeta.delete(id)
        resolvedInvAliases.delete(id)
        resolvedMemAliases.delete(id)
        resolvedMemAliasMeta.delete(id)
        pendingBaseSeed.set(id, seedState(initial))
        pendingBaseSeedFromStorage.delete(id)
      }
      loadedFromStorage.delete(id)
      const retained = structuredClone(pendingBaseSeed.get(id)!)
      const reconciledRetained = reconcileLegacyInvitations(id, retained)
      if (!resetToFresh) {
        pruneStaleAliasesForLoadedState(id, retained, reconciledRetained)
      }
      return reconciledRetained
    }
    const state = parseStoredState(id, stored)
    if (state) {
      loadedFromStorage.add(id)
      const reconciled = reconcileLegacyInvitations(id, state)
      pruneStaleAliasesForLoadedState(id, state, reconciled)
      pendingBaseSeed.set(id, structuredClone(reconciled))
      pendingBaseSeedFromStorage.add(id)
      memory.set(id, structuredClone(reconciled))
      return reconciled
    }
  } catch {
    readFailedOnLastLoad.add(id)
    if (!pendingBaseSeed.has(id)) {
      pendingBaseSeed.set(id, structuredClone(memory.get(id) ?? seedState(initial)))
    }
    return reconcileLegacyInvitations(
      id,
      memory.get(id) ?? structuredClone(pendingBaseSeed.get(id)!)
    )
  }
  return fresh()
}
function savePeopleState(id: string, state: PeopleState, op: PendingOp) {
  memory.set(id, structuredClone(state))
  if (readFailedOnLastLoad.has(id)) {
    appendPendingOp(id, op)
    return
  }
  try {
    sessionStorage.setItem(prefix + id, JSON.stringify(state))
    pendingOps.delete(id)
    commitActiveAliases(id)
    loadedFromStorage.add(id)
    pendingBaseSeed.set(id, structuredClone(state))
    pendingBaseSeedFromStorage.add(id)
  } catch {
    appendPendingOp(id, op)
  }
}
export function peopleEtag(state: PeopleState, id: string, labelId = id) {
  const member = state.members.find((m) => m.id === id)
  const suffix = member ? `-${member.role}-${member.state}` : ''
  return `"${labelId}-${state.versions[id] ?? 1}${suffix}"`
}
const responseHeaders = (etag?: string) => ({
  'X-Request-Id': crypto.randomUUID(),
  ...(etag ? { ETag: etag } : {}),
})
export function memberDetail(state: PeopleState, memberId: string, selfId: string) {
  const orgId = state.members[0]?.organisation_id ?? state.invitations[0]?.organisation_id
  const targetMemberId = resolveMemberId(orgId, memberId)
  const found = state.members.find(
    (member) => member.id === targetMemberId && member.state !== 'removed'
  )
  if (!found) return problem('https://kodera.io/problems/not-found')
  const self = found.id === selfId
  const lastOwner =
    found.role === 'org_owner' &&
    found.state === 'active' &&
    state.members.filter((member) => member.role === 'org_owner' && member.state === 'active')
      .length <= 1
  const invitation =
    found.state === 'invited'
      ? state.invitations.find((inv) => inv.membership_id === found.id && inv.state === 'pending')
      : undefined
  return HttpResponse.json(
    {
      ...found,
      can_change_role: !self && !lastOwner && found.state !== 'invited',
      can_remove: !self && !lastOwner,
      blocked_reason: self ? 'self' : lastOwner ? 'last_owner' : null,
      invitation_id: invitation?.id ?? null,
    },
    { headers: responseHeaders(peopleEtag(state, targetMemberId)) }
  )
}
const PATCH_ROLES = new Set(['org_owner', 'org_admin', 'org_billing', 'org_member'])
const PATCH_STATES = new Set(['active', 'suspended'])
function parseMembershipPatch(
  value: unknown
): { role?: Membership['role']; state?: Membership['state'] } | null {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return null
  const record = value as Record<string, unknown>
  for (const [key, item] of Object.entries(record)) {
    if ((key !== 'role' && key !== 'state') || typeof item !== 'string') return null
  }
  if (record.role !== undefined && !PATCH_ROLES.has(record.role as string)) return null
  if (record.state !== undefined && !PATCH_STATES.has(record.state as string)) return null
  return record as { role?: Membership['role']; state?: Membership['state'] }
}
export async function mutateMember(
  id: string,
  loadState: () => PeopleState,
  memberId: string,
  selfId: string,
  request: Request
) {
  const rawBody: unknown =
    request.method === 'DELETE' ? null : await request.json().catch(() => undefined)
  const state = loadState()
  const targetMemberId = resolveMemberId(id, memberId)
  const found = state.members.find((member) => member.id === targetMemberId)
  if (!found) return problem('https://kodera.io/problems/not-found')
  if (found.state === 'removed') {
    if (request.method === 'DELETE') {
      return HttpResponse.json(removedProjection(found), { headers: responseHeaders() })
    }
    return problem('https://kodera.io/problems/not-found')
  }
  if (found.id === selfId) return problem('https://kodera.io/problems/forbidden')
  if (
    found.role === 'org_owner' &&
    found.state === 'active' &&
    state.members.filter((member) => member.role === 'org_owner' && member.state === 'active')
      .length <= 1
  )
    return problem('https://kodera.io/problems/last-owner-protected')
  const current = peopleEtag(state, targetMemberId)
  const aliasedCurrent =
    targetMemberId !== memberId ? peopleEtag(state, targetMemberId, memberId) : null
  const supplied = request.headers.get('If-Match')
  if (supplied !== null && supplied !== current && supplied !== aliasedCurrent)
    return problem('https://kodera.io/problems/precondition-failed', { currentEtag: current })
  if (request.method === 'DELETE') {
    const expectedRole = found.role
    const expectedState = found.state
    const createdAt = found.created_at
    found.state = 'removed'
    found.updated_at = new Date().toISOString()
    state.invitations = state.invitations.filter((inv) => inv.membership_id !== targetMemberId)
    savePeopleState(id, state, {
      kind: 'deleteMember',
      memberId,
      ifMatch: supplied,
      expectedRole,
      expectedState,
      createdAt,
      updatedAt: found.updated_at,
    })
    return HttpResponse.json(removedProjection(found), { headers: responseHeaders() })
  }
  const patch = parseMembershipPatch(rawBody)
  if (!patch) return problem('https://kodera.io/problems/malformed-request')
  if (found.state === 'invited') {
    return problem('https://kodera.io/problems/invalid-state-transition', {
      allowedStates: ['active', 'suspended'],
    })
  }
  const nextRole = patch.role ?? found.role
  const nextState = patch.state ?? found.state
  if (nextRole === found.role && nextState === found.state) {
    return HttpResponse.json(found, { headers: responseHeaders(current) })
  }
  const baseRole = found.role
  const baseState = found.state
  found.role = nextRole
  found.state = nextState
  found.updated_at = new Date().toISOString()
  state.versions[targetMemberId] = (state.versions[targetMemberId] ?? 1) + 1
  savePeopleState(id, state, {
    kind: 'patchMember',
    memberId,
    role: patch.role,
    state: patch.state,
    baseRole,
    baseState,
    updatedAt: found.updated_at,
  })
  return HttpResponse.json(found, { headers: responseHeaders(peopleEtag(state, targetMemberId)) })
}
export async function invitePeople(
  id: string,
  realm: string,
  loadState: () => PeopleState,
  selfId: string,
  request: Request
) {
  const key = request.headers.get('Idempotency-Key')
  if (!key) return problem('https://kodera.io/problems/idempotency-key-missing')
  const body = (await request.json().catch(() => null)) as {
    invitations?: { email: string; role?: components['schemas']['InvitationRole'] }[]
  } | null
  if (!body || !Array.isArray(body.invitations))
    return problem('https://kodera.io/problems/malformed-request')
  const state = loadState()
  const signature = JSON.stringify(body)
  const replay = state.replays[`invite:${key}`]
  if (replay)
    return replay.signature === signature
      ? HttpResponse.json(replay.response, { status: 201, headers: responseHeaders() })
      : problem('https://kodera.io/problems/idempotency-key-reuse')
  const result: Batch = { created: 0, skipped: 0, failed: 0, results: [] }
  const opRows: ColdInviteRow[] = []
  for (const row of body.invitations) {
    const email = typeof row.email === 'string' ? row.email.trim().toLowerCase() : ''
    if (
      !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email) ||
      (row.role !== undefined && !['org_admin', 'org_billing', 'org_member'].includes(row.role))
    ) {
      result.failed++
      result.results.push({ email, outcome: 'invalid_email', invitation: null })
      opRows.push({ email, role: 'org_member', invalid: true })
      continue
    }
    if (
      state.members.some(
        (member) =>
          member.state !== 'removed' &&
          member.state !== 'invited' &&
          member.email?.toLowerCase() === email
      )
    ) {
      result.skipped++
      result.results.push({ email, outcome: 'already_member', invitation: null })
      opRows.push({ email, role: row.role ?? 'org_member' })
      continue
    }
    if (
      state.invitations.some(
        (invitation) => invitation.email.toLowerCase() === email && invitation.state === 'pending'
      )
    ) {
      result.skipped++
      result.results.push({ email, outcome: 'already_invited', invitation: null })
      opRows.push({ email, role: row.role ?? 'org_member' })
      continue
    }
    const now = new Date().toISOString()
    const invitationId = crypto.randomUUID()
    const membershipId = crypto.randomUUID()
    const role = row.role ?? 'org_member'
    const invitation: Invitation = {
      id: invitationId,
      organisation_id: id,
      email,
      role,
      state: 'pending',
      realm,
      invited_by: selfId,
      expires_at: new Date(Date.now() + 7 * 86_400_000).toISOString(),
      accepted_at: null,
      membership_id: membershipId,
      sent_count: 1,
      last_sent_at: now,
      created_at: now,
    }
    const membership: Membership = {
      id: membershipId,
      organisation_id: id,
      person_id: null,
      identity_id: null,
      email,
      display_name: null,
      role,
      state: 'invited',
      source: 'invitation',
      account_kind: 'hosted',
      mfa_enrolled: false,
      last_seen_at: null,
      created_at: now,
      updated_at: now,
    }
    state.invitations.push(invitation)
    state.members.push(membership)
    result.created++
    result.results.push({ email, outcome: 'created', invitation: { ...invitation } })
    opRows.push({ email, role, invitation, membership })
  }
  const batchNow = new Date().toISOString()
  state.replays[`invite:${key}`] = { signature, response: structuredClone(result) }
  savePeopleState(id, state, {
    kind: 'invite',
    key,
    signature,
    realm,
    selfId,
    now: batchNow,
    rows: opRows,
  })
  return HttpResponse.json(result, { status: 201, headers: responseHeaders() })
}
export function mutateInvitation(
  id: string,
  state: PeopleState,
  invitationId: string,
  request: Request
) {
  const targetInvitationId = resolvedInvAliases.get(id)?.get(invitationId) ?? invitationId
  const found = state.invitations.find((invitation) => invitation.id === targetInvitationId)
  if (!found) return problem('https://kodera.io/problems/not-found')
  if (request.method === 'DELETE') {
    state.invitations = state.invitations.filter(
      (invitation) => invitation.id !== targetInvitationId
    )
    state.members = state.members.filter(
      (member) => !(member.state === 'invited' && member.id === found.membership_id)
    )
    savePeopleState(id, state, { kind: 'deleteInvitation', invitationId })
    return new HttpResponse(null, { status: 204, headers: responseHeaders() })
  }
  const key = request.headers.get('Idempotency-Key')
  if (!key) return problem('https://kodera.io/problems/idempotency-key-missing')
  const replayKey = `resend:${targetInvitationId}:${key}`
  if (state.replays[replayKey])
    return HttpResponse.json(state.replays[replayKey].response, { headers: responseHeaders() })
  found.sent_count = (found.sent_count ?? 1) + 1
  found.last_sent_at = new Date().toISOString()
  state.replays[replayKey] = { signature: targetInvitationId, response: { ...found } }
  savePeopleState(id, state, {
    kind: 'resendInvitation',
    invitationId,
    key,
    lastSentAt: found.last_sent_at,
  })
  return HttpResponse.json(found, { headers: responseHeaders() })
}
