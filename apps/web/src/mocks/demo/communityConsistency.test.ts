import { resolveCurrentIdentity, isCurrentIdentityMfaEnrolled } from '../../app/currentIdentity'
import { createLocalWorkspaceStore } from './workspaceStore'
import { afterAll, afterEach, beforeAll, expect, it, vi } from 'vitest'
import { setupServer } from 'msw/node'
import '../../i18n'
import { handlers } from '../overlays/demo.groupe-vercelli'
import { COMMUNITY_ORGANISATION_ID, COMMUNITY_TENANT_ID, communityWorkspace } from './community'
import { localClaim } from '../../features/onboarding/instantClaimClient'
import {
  localFixtureIds,
  localMe,
  withLocalMemberships,
  registerLocalWorkspace,
  resetLocalWorkspaces,
  restoreLocalWorkspaces,
} from './localWorkspaces'
import { isDemoActive, registerInteractiveDemo } from '../../app/interactiveDemo'
import { readPeopleState, reconcileLegacyInvitations, resetPeopleState } from './peopleState'

const server = setupServer(...handlers)
const base = 'https://core.test/api/v1'
const token = (slug: string) => ({
  Authorization: `Bearer test.${btoa(JSON.stringify({ sub: `mock-user-${slug}` }))}.mock`,
})
const get = async (path: string, slug = 'community') =>
  (await fetch(base + path, { headers: token(slug) })).json()
beforeAll(() => {
  vi.stubEnv('VITE_KEYCLOAK_URL', 'https://id.example.test')
  server.listen({ onUnhandledFrame: 'error' })
})
afterAll(() => {
  server.close()
  vi.unstubAllEnvs()
})
afterEach(() => {
  resetPeopleState()
  resetLocalWorkspaces()
  sessionStorage.clear()
  registerInteractiveDemo(undefined)
})

it('keeps every community console identity, member count, domain and status consistent', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = await get(`${org}/memberships`)
  expect(roster.data).toHaveLength(6)
  expect(await get(`${org}/memberships/count`)).toMatchObject({ count: roster.data.length })
  expect(await get(`${org}/memberships/count?state=active`)).toMatchObject({ count: 6 })
  expect(await get(`${org}/memberships/count?role=org_admin`)).toMatchObject({ count: 0 })
  expect(await get(`${org}/memberships/count?state=invited`)).toMatchObject({ count: 0 })
  const inviteResponse = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'invite-count-check',
    },
    body: JSON.stringify({
      invitations: [{ email: 'new-member@example.test', role: 'org_member' }],
    }),
  })
  expect(inviteResponse.status).toBe(201)
  const invitePayload = await inviteResponse.json()
  const createdInvitationId = invitePayload.results[0].invitation.id as string
  const repeatInvite = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'invite-repeat-check',
    },
    body: JSON.stringify({
      invitations: [{ email: 'new-member@example.test', role: 'org_member' }],
    }),
  })
  expect(repeatInvite.status).toBe(201)
  expect(await repeatInvite.json()).toMatchObject({
    created: 0,
    skipped: 1,
    results: [{ email: 'new-member@example.test', outcome: 'already_invited', invitation: null }],
  })
  expect(await get(`${org}/memberships/count?state=invited`)).toMatchObject({ count: 1 })
  expect(await get(`${org}/memberships/count?state=invited&role=org_member`)).toMatchObject({
    count: 1,
  })
  expect(await get(`${org}/memberships/count?state=invited&role=org_admin`)).toMatchObject({
    count: 0,
  })
  const invitedDirectory = await get(`${org}/memberships?state=invited&role=org_member`)
  expect(invitedDirectory.data).toMatchObject([
    { email: 'new-member@example.test', role: 'org_member', state: 'invited' },
  ])
  const invitedId = invitedDirectory.data[0].id as string
  const invitedDetailRes = await fetch(base + `${org}/memberships/${invitedId}`, {
    headers: token('community'),
  })
  const invitedEtag = invitedDetailRes.headers.get('ETag')!
  expect(invitedEtag).toBeTruthy()
  const invitedDetail = await invitedDetailRes.json()
  expect(invitedDetail).toMatchObject({
    id: invitedId,
    person_id: null,
    state: 'invited',
    email: 'new-member@example.test',
    can_change_role: false,
    invitation_id: createdInvitationId,
  })
  for (const badPatch of [{ role: 'unknown' }, [], { extra: true }, { role: null }]) {
    const malformedPatchInvited = await fetch(base + `${org}/memberships/${invitedId}`, {
      method: 'PATCH',
      headers: {
        ...token('community'),
        'Content-Type': 'application/merge-patch+json',
        'If-Match': invitedEtag,
      },
      body: JSON.stringify(badPatch),
    })
    expect(malformedPatchInvited.status).toBe(400)
    expect(await malformedPatchInvited.json()).toMatchObject({
      type: 'https://kodera.io/problems/malformed-request',
    })
  }
  const patchInvited = await fetch(base + `${org}/memberships/${invitedId}`, {
    method: 'PATCH',
    headers: {
      ...token('community'),
      'Content-Type': 'application/merge-patch+json',
      'If-Match': invitedEtag,
    },
    body: JSON.stringify({ role: 'org_admin' }),
  })
  expect(patchInvited.status).toBe(409)
  expect(await patchInvited.json()).toMatchObject({
    type: 'https://kodera.io/problems/invalid-state-transition',
  })
  expect(await get(`${org}/memberships/${invitedId}`)).toMatchObject({
    role: 'org_member',
    state: 'invited',
  })
  for (const invalidQuery of [
    'account_kind=hosted',
    'role=unknown',
    'state=unknown',
    'state=active&state=invited',
    'limit=10',
    'state=',
    '&',
    'state=active&',
    'state',
  ]) {
    const res = await fetch(base + `${org}/memberships/count?${invalidQuery}`, {
      headers: token('community'),
    })
    expect(res.status).toBe(400)
    expect(await res.json()).toMatchObject({ type: 'https://kodera.io/problems/malformed-request' })
  }
  const rejectedDirAccountKind = await fetch(base + `${org}/memberships?account_kind=hosted`, {
    headers: token('community'),
  })
  expect(rejectedDirAccountKind.status).toBe(400)
  const revokeInvite = await fetch(base + `/invitations/${createdInvitationId}`, {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(revokeInvite.status).toBe(204)
  expect(await get(`${org}/memberships/count?state=invited`)).toMatchObject({ count: 0 })
  expect((await get(`${org}/memberships?state=invited`)).data).toHaveLength(0)

  const secondInvite = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'invite-member-delete-check',
    },
    body: JSON.stringify({
      invitations: [{ email: 'second-member@example.test', role: 'org_member' }],
    }),
  })
  const secondMembershipId = (await secondInvite.json()).results[0].invitation
    .membership_id as string
  const deleteInvitedMember = await fetch(base + `${org}/memberships/${secondMembershipId}`, {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(deleteInvitedMember.status).toBe(200)
  expect((await get(`${org}/invitations`)).data).toHaveLength(0)
  expect(await get(`${org}/memberships/count?state=invited`)).toMatchObject({ count: 0 })

  // Legacy unpaired pending invitations in sessionStorage are reconciled on read.
  sessionStorage.setItem(
    `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`,
    JSON.stringify({
      members: [],
      invitations: [
        {
          id: 'legacy-inv-1',
          organisation_id: COMMUNITY_ORGANISATION_ID,
          email: 'legacy@example.test',
          role: 'org_member',
          state: 'pending',
          realm: 'community',
          invited_by: 'legacy-owner',
          expires_at: new Date(Date.now() + 86_400_000).toISOString(),
          accepted_at: null,
          membership_id: null,
          sent_count: 1,
          last_sent_at: new Date().toISOString(),
          created_at: new Date().toISOString(),
        },
      ],
      versions: {},
      replays: {},
    })
  )
  expect(await get(`${org}/memberships/count?state=invited`)).toMatchObject({ count: 1 })
  const legacyInvited = (await get(`${org}/memberships?state=invited`)).data
  expect(legacyInvited).toMatchObject([
    { email: 'legacy@example.test', person_id: null, state: 'invited' },
  ])
  expect(await get(`${org}/memberships/${legacyInvited[0].id}`)).toMatchObject({
    id: legacyInvited[0].id,
    person_id: null,
    state: 'invited',
    invitation_id: 'legacy-inv-1',
  })
  sessionStorage.clear()
  expect(await get(`${org}/memberships/count?state=active`)).toMatchObject({ count: 6 })
  const responses = await Promise.all([
    get(org),
    get(`${org}/bootstrap`),
    get(`${org}/status-summary`),
    get(`${org}/tenants`),
    get(`/tenants/${COMMUNITY_TENANT_ID}/status`),
    get(`/tenants/${COMMUNITY_TENANT_ID}/domains`),
    get('/status/components'),
    get('/status/incidents'),
    get('/support/help-context'),
  ])
  expect(JSON.stringify(responses)).not.toMatch(/Vercelli|vercelli|Inès|groupe-vercelli/)
  expect(await get(`/tenants/${COMMUNITY_TENANT_ID}/domains`)).toMatchObject({
    data: [{ fqdn: 'community.kodera.io' }],
  })
  expect((await get(`${org}/entitlements`)).data).toContainEqual(
    expect.objectContaining({ code: 'federation', enabled: true })
  )
  expect(await get(`${org}/subscriptions`)).toMatchObject({ data: [] })
  expect(await get(`${org}/invoices`)).toMatchObject({ data: [] })
})

it('scopes enrolment and import responses to community', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  for (const endpoint of ['enrolment-tokens', 'member-imports']) {
    const response = await fetch(base + `${org}/${endpoint}`, {
      method: 'POST',
      headers: { ...token('community'), 'Idempotency-Key': 'community-test' },
      body: '{}',
    })
    const body = await response.json()
    expect(body.organisation_id).toBe(COMMUNITY_ORGANISATION_ID)
    expect(JSON.stringify(body)).not.toMatch(/VERCELLI|Vercelli|vercelli|Lucia|Ferraro/)
  }
})

it('registers, restores and resolves newly created workspaces without crossing data', async () => {
  const claim = localClaim({
    organizationName: 'Review Team',
    slug: 'review-team',
    hostingMode: 'self-host',
    templateId: 'tech-studio',
    themeId: 'ardoise',
    soundPackId: 'silence',
    enabledConnectors: [],
  })
  registerLocalWorkspace(claim)
  expect(isDemoActive('review-team')).toBe(true)
  resetLocalWorkspaces()
  restoreLocalWorkspaces()
  expect(isDemoActive('review-team')).toBe(true)
  const me = await get('/me', 'review-team')
  const membership = me.organisations.find(
    (entry: { organisation: { slug: string } }) => entry.organisation.slug === 'review-team'
  )
  expect(membership.organisation.name).toBe('Review Team')
  const identity = me.identities.find((entry: { realm: string }) => entry.realm === 'review-team')
  expect(identity.id).toBe(membership.identity_id)
  const ids = localFixtureIds(claim)
  const org = `/organisations/${ids.organisation}`
  expect(await get(`${org}/memberships/count`, 'review-team')).toMatchObject({ count: 1 })
  expect(await get(`${org}/bootstrap`, 'review-team')).toMatchObject({
    organisation_id: ids.organisation,
    slug: 'review-team',
  })
  const status = await get(`${org}/status-summary`, 'review-team')
  expect(status).toMatchObject({
    organisation_id: ids.organisation,
    tenant_id: ids.tenant,
  })
  const tenant = await get(`/tenants/${ids.tenant}/status`, 'review-team')
  expect(tenant).toMatchObject({ tenant_id: ids.tenant, domains: [] })
  expect(JSON.stringify([status, tenant])).not.toMatch(/Vercelli|vercelli|groupe-vercelli/)
})

it('refuses invalid, reserved and duplicate local workspaces without replacing existing data', () => {
  const claim = localClaim({
    organizationName: 'Review Team',
    slug: 'review-team',
    hostingMode: 'self-host',
    templateId: 'tech-studio',
    themeId: 'ardoise',
    soundPackId: 'silence',
    enabledConnectors: [],
  })
  for (const slug of [
    '',
    'ab',
    'community',
    'vercelli',
    'admin',
    'master',
    'synth-test',
    'this-workspace-name-is-too-long',
  ]) {
    expect(() => registerLocalWorkspace({ ...claim, payload: { ...claim.payload, slug } })).toThrow(
      'invalid-workspace'
    )
  }
  registerLocalWorkspace(claim)
  expect(() =>
    registerLocalWorkspace({
      ...claim,
      payload: { ...claim.payload, organizationName: 'Replacement' },
    })
  ).toThrow('workspace-already-exists')
})

it('retains local messages, reactions, threads, invites and created channels through a full page restart', async () => {
  const workspace = communityWorkspace()
  const store = createLocalWorkspaceStore(workspace, 'community', true)
  const channel = {
    ...workspace.categories[0]!.channels[0]!,
    id: 'custom-room',
    name: 'review-room',
  }
  store.addChannel(channel)
  const room = store.getSnapshot().channels.get(channel.id)!
  if (room.state !== 'resolved') throw new Error('Room not resolved')
  await store.send(room.roomId, 'Retained message')
  const message = store.getTimeline(room.roomId)[0]!
  await store.toggleReaction!(room.roomId, message.eventId!, '✅')
  await store.send(room.roomId, 'Retained thread', { threadRootId: message.eventId! })
  await store.inviteToRoom!(room.roomId, '@visitor:example.test')
  const restored = createLocalWorkspaceStore(workspace, 'community', true)
  expect(restored.getSnapshot().channels.get(channel.id)).toEqual(room)
  expect(restored.getTimeline(room.roomId)[0]).toMatchObject({
    body: 'Retained message',
    reactions: [{ key: '✅', mine: true }],
  })
  expect(restored.getThread!(room.roomId, message.eventId!)[0]?.body).toBe('Retained thread')
  expect(restored.getMembers!(room.roomId)).toContainEqual({ userId: '@visitor:example.test' })
  const fresh = createLocalWorkspaceStore(workspace, 'community')
  expect(fresh.getSnapshot().channels.has(channel.id)).toBe(false)
})

it('persists community membership mutations and protects the signed-in owner', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const rows = (await get(`${org}/memberships`)).data
  const change = async (id: string, method: 'PATCH' | 'DELETE', body?: unknown, etag?: string) =>
    fetch(base + `${org}/memberships/${id}`, {
      method,
      headers: { ...token('community'), ...(etag ? { 'If-Match': etag } : {}) },
      ...(body ? { body: JSON.stringify(body) } : {}),
    })
  const detail = await fetch(base + `${org}/memberships/${rows[1].id}`, {
    headers: token('community'),
  })
  const updated = await change(
    rows[1].id,
    'PATCH',
    { role: 'org_admin', state: 'suspended' },
    detail.headers.get('ETag')!
  )
  expect(updated.status).toBe(200)
  expect((await get(`${org}/memberships`)).data[1]).toMatchObject({
    role: 'org_admin',
    state: 'suspended',
  })
  expect(
    (await change(rows[1].id, 'PATCH', { role: 'org_member' }, detail.headers.get('ETag')!)).status
  ).toBe(412)
  expect((await change(rows[0].id, 'PATCH', { role: 'org_member' })).status).toBe(403)
  expect((await change(rows[0].id, 'DELETE')).status).toBe(403)
  expect((await change(rows[2].id, 'DELETE')).status).toBe(200)
  expect(await get(`${org}/memberships/count`)).toMatchObject({ count: 5 })
  expect(
    (await get(`${org}/memberships`)).data.some((item: { id: string }) => item.id === rows[2].id)
  ).toBe(false)
  expect((await get('/organisations/vercelli/memberships', 'vercelli')).data).toHaveLength(138)
})

it('persists invitations, deduplicates requests and scopes resend/revoke to the active workspace', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const body = { invitations: [{ email: 'visitor@example.test', role: 'org_member' }] }
  const invite = async () =>
    fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: { ...token('community'), 'Idempotency-Key': 'invite-1' },
      body: JSON.stringify(body),
    })
  const created = await (await invite()).json()
  expect(created.created).toBe(1)
  const invitation = created.results[0].invitation
  expect(invitation.organisation_id).toBe(COMMUNITY_ORGANISATION_ID)
  expect((await get(`${org}/invitations`)).data).toHaveLength(1)
  expect((await (await invite()).json()).created).toBe(1)
  expect((await get(`${org}/invitations`)).data).toHaveLength(1)
  const claim = localClaim({
    organizationName: 'Review Team',
    slug: 'review-team',
    hostingMode: 'self-host',
    templateId: 'tech-studio',
    themeId: 'ardoise',
    soundPackId: 'silence',
    enabledConnectors: [],
  })
  registerLocalWorkspace(claim)
  expect(
    (await get(`/organisations/${claim.workspaceId}/invitations`, 'review-team')).data
  ).toEqual([])
  const resend = await fetch(base + `/invitations/${invitation.id}/actions/resend`, {
    method: 'POST',
    headers: { ...token('community'), 'Idempotency-Key': 'resend-1' },
  })
  expect((await resend.json()).sent_count).toBe(2)
  expect(
    (
      await fetch(base + `/invitations/${invitation.id}`, {
        method: 'DELETE',
        headers: token('review-team'),
      })
    ).status
  ).toBe(404)
  expect(
    (
      await fetch(base + `/invitations/${invitation.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)
  expect((await get(`${org}/invitations`)).data).toEqual([])
})

it('keeps UUID fixture identifiers across reload and satisfies the real current-identity MFA guard', async () => {
  const claim = localClaim({
    organizationName: 'Identity Team',
    slug: 'identity-team',
    hostingMode: 'self-host',
    templateId: 'tech-studio',
    themeId: 'ardoise',
    soundPackId: 'silence',
    enabledConnectors: [],
  })
  registerLocalWorkspace(claim)
  const before = localFixtureIds(claim)
  const me = withLocalMemberships(localMe(claim, new Date()), new Date())
  const active = {
    issuer: 'https://id.example.test/realms/identity-team',
    subject: 'mock-user-identity-team',
  }
  expect(resolveCurrentIdentity(me, active, 'identity-team')).toMatchObject({
    identity: { id: before.identity },
    membership: { membership_id: before.membership, organisation: { id: before.organisation } },
  })
  expect(isCurrentIdentityMfaEnrolled(me, active, 'identity-team')).toBe(true)
  resetLocalWorkspaces()
  restoreLocalWorkspaces()
  expect(localFixtureIds(claim)).toEqual(before)
  const refreshed = await get('/me', 'identity-team')
  expect(isCurrentIdentityMfaEnrolled(refreshed, active, 'identity-team')).toBe(true)
  const tenant = await get(`/organisations/${before.organisation}/tenants`, 'identity-team')
  expect(tenant.data[0]).toMatchObject({ id: before.tenant, organisation_id: before.organisation })
  const workspace = await get(`/organisations/${before.organisation}/workspace`, 'identity-team')
  expect(workspace).toMatchObject({ id: before.workspace, organisation_id: before.organisation })
})

it('searches the demo directory beyond its first page before pagination', async () => {
  const path = '/organisations/vercelli/memberships'
  const all = (await get(path, 'vercelli')).data
  const wanted = all.at(-1)
  const first = await get(`${path}?limit=25`, 'vercelli')
  expect(first.data).toHaveLength(25)
  expect(first.data.some((row: { id: string }) => row.id === wanted.id)).toBe(false)
  const q = encodeURIComponent(`  ${wanted.email.toUpperCase()}  `)
  const found = await get(`${path}?limit=25&q=${q}`, 'vercelli')
  expect(found.data.map((row: { id: string }) => row.id)).toContain(wanted.id)
  expect(found.has_more).toBe(false)
})

it('preserves concurrent community writes across awaited request body parsing', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const origJson = Request.prototype.json

  // Probe 1: slow POST /invitations body parse must not overwrite a faster concurrent POST /invitations.
  let holdFirstInvite = true
  let releaseFirstInvite!: () => void
  const firstInviteReleased = new Promise<void>((resolve) => {
    releaseFirstInvite = resolve
  })
  let notifyFirstInviteParsing!: () => void
  const firstInviteParsing = new Promise<void>((resolve) => {
    notifyFirstInviteParsing = resolve
  })

  const spy1 = vi.spyOn(Request.prototype, 'json').mockImplementation(async function (
    this: Request
  ) {
    const parsed = await origJson.call(this)
    if (holdFirstInvite) {
      holdFirstInvite = false
      notifyFirstInviteParsing()
      await firstInviteReleased
    }
    return parsed
  })
  try {
    const slowInvite = fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'concurrent-invite-slow',
      },
      body: JSON.stringify({
        invitations: [{ email: 'slow-invite@example.test', role: 'org_member' }],
      }),
    })
    await firstInviteParsing
    const fastInvite = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'concurrent-invite-fast',
      },
      body: JSON.stringify({
        invitations: [{ email: 'fast-invite@example.test', role: 'org_member' }],
      }),
    })
    expect(fastInvite.status).toBe(201)
    releaseFirstInvite()
    expect((await slowInvite).status).toBe(201)
  } finally {
    spy1.mockRestore()
  }

  const invitesAfterBoth = await get(`${org}/invitations`)
  expect(invitesAfterBoth.data.map((i: { email: string }) => i.email)).toEqual(
    expect.arrayContaining(['slow-invite@example.test', 'fast-invite@example.test'])
  )

  // Probe 2: slow PATCH /memberships/:id body parse must not lose an intervening POST /invitations.
  const roster = (await get(`${org}/memberships`)).data as Array<{ id: string; role: string }>
  const targetMember = roster.find((member) => member.role !== 'org_owner')!
  const targetDetailRes = await fetch(base + `${org}/memberships/${targetMember.id}`, {
    headers: token('community'),
  })
  const targetEtag = targetDetailRes.headers.get('ETag')!
  expect(targetEtag).toBeTruthy()
  let holdPatch = true
  let releasePatch!: () => void
  const patchReleased = new Promise<void>((resolve) => {
    releasePatch = resolve
  })
  let notifyPatchParsing!: () => void
  const patchParsing = new Promise<void>((resolve) => {
    notifyPatchParsing = resolve
  })

  const spy2 = vi.spyOn(Request.prototype, 'json').mockImplementation(async function (
    this: Request
  ) {
    const parsed = await origJson.call(this)
    if (holdPatch && this.method === 'PATCH') {
      holdPatch = false
      notifyPatchParsing()
      await patchReleased
    }
    return parsed
  })
  try {
    const slowPatch = fetch(base + `${org}/memberships/${targetMember.id}`, {
      method: 'PATCH',
      headers: {
        ...token('community'),
        'Content-Type': 'application/merge-patch+json',
        'If-Match': targetEtag,
      },
      body: JSON.stringify({ role: 'org_admin' }),
    })
    await patchParsing
    const interveningInvite = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'concurrent-invite-during-patch',
      },
      body: JSON.stringify({
        invitations: [{ email: 'during-patch@example.test', role: 'org_member' }],
      }),
    })
    expect(interveningInvite.status).toBe(201)
    releasePatch()
    expect((await slowPatch).status).toBe(200)
  } finally {
    spy2.mockRestore()
  }

  expect(await get(`${org}/memberships/${targetMember.id}`)).toMatchObject({ role: 'org_admin' })
  const invitesAfterPatch = await get(`${org}/invitations`)
  expect(invitesAfterPatch.data.map((i: { email: string }) => i.email)).toContain(
    'during-patch@example.test'
  )
})

it('keeps legacy invitation reconciliation stable on storage quota failure and omitted membership_id', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const now = new Date().toISOString()

  // Case 1: QuotaExceededError when persisting reconciled legacy invitation keeps deterministic ID via memory fallback.
  sessionStorage.setItem(
    `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`,
    JSON.stringify({
      members: [],
      invitations: [
        {
          id: 'quota-inv-1',
          organisation_id: COMMUNITY_ORGANISATION_ID,
          email: 'quota@example.test',
          role: 'org_member',
          state: 'pending',
          realm: 'community',
          invited_by: 'legacy-owner',
          expires_at: new Date(Date.now() + 86_400_000).toISOString(),
          accepted_at: null,
          membership_id: null,
          sent_count: 1,
          last_sent_at: now,
          created_at: now,
        },
      ],
      versions: {},
      replays: {},
    })
  )
  let quotaMembershipId!: string
  const setItemSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceededError', 'QuotaExceededError')
  })
  try {
    const firstList = (await get(`${org}/memberships?state=invited`)).data
    const secondList = (await get(`${org}/memberships?state=invited`)).data
    expect(firstList).toHaveLength(1)
    expect(secondList[0].id).toBe(firstList[0].id)
    expect(firstList[0].person_id).toBeNull()
    quotaMembershipId = firstList[0].id as string
    expect(quotaMembershipId).not.toBe('quota-inv-1')
    expect(await get(`${org}/memberships/${quotaMembershipId}`)).toMatchObject({
      id: quotaMembershipId,
      person_id: null,
      state: 'invited',
      invitation_id: 'quota-inv-1',
    })
    const quotaResend = await fetch(base + `/invitations/quota-inv-1/actions/resend`, {
      method: 'POST',
      headers: { ...token('community'), 'Idempotency-Key': 'quota-reconcile-resend' },
    })
    expect(quotaResend.status).toBe(200)
    expect((await quotaResend.json()).sent_count).toBe(2)
    expect(setItemSpy).toHaveBeenCalled()
  } finally {
    setItemSpy.mockRestore()
  }
  expect((await get(`${org}/memberships?state=invited`)).data).toMatchObject([
    { id: quotaMembershipId, person_id: null, state: 'invited' },
  ])
  expect((await get(`${org}/invitations`)).data).toMatchObject([
    { id: 'quota-inv-1', membership_id: quotaMembershipId, sent_count: 2 },
  ])
  expect(await get(`${org}/memberships/${quotaMembershipId}`)).toMatchObject({
    id: quotaMembershipId,
    person_id: null,
    state: 'invited',
    invitation_id: 'quota-inv-1',
  })

  sessionStorage.clear()

  // Case 2: Omitting membership_id on a stored pending invitation still reconciles by email without creating a duplicate row.
  const existingInvitedId = '11111111-2222-4333-8444-555555555555'
  sessionStorage.setItem(
    `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`,
    JSON.stringify({
      members: [
        {
          id: existingInvitedId,
          organisation_id: COMMUNITY_ORGANISATION_ID,
          person_id: 'legacy-person-ref',
          identity_id: null,
          email: 'omitted-link@example.test',
          display_name: null,
          role: 'org_member',
          state: 'invited',
          source: 'invitation',
          account_kind: 'hosted',
          mfa_enrolled: false,
          last_seen_at: null,
          created_at: now,
          updated_at: now,
        },
      ],
      invitations: [
        {
          id: 'omitted-inv-1',
          organisation_id: COMMUNITY_ORGANISATION_ID,
          email: 'Omitted-Link@example.test',
          role: 'org_member',
          state: 'pending',
          realm: 'community',
          invited_by: 'legacy-owner',
          expires_at: new Date(Date.now() + 86_400_000).toISOString(),
          accepted_at: null,
          sent_count: 1,
          last_sent_at: now,
          created_at: now,
        },
      ],
      versions: {},
      replays: {},
    })
  )
  expect(await get(`${org}/memberships/count?state=invited`)).toMatchObject({ count: 1 })
  expect(await get(`${org}/memberships/${existingInvitedId}`)).toMatchObject({
    id: existingInvitedId,
    person_id: null,
    state: 'invited',
    invitation_id: 'omitted-inv-1',
  })
  const revokeOmitted = await fetch(base + '/invitations/omitted-inv-1', {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(revokeOmitted.status).toBe(204)
  expect(await get(`${org}/memberships/count?state=invited`)).toMatchObject({ count: 0 })

  // Case 3: Stored removed memberships are excluded from directory and counts.
  sessionStorage.clear()
  const ts = new Date().toISOString()
  sessionStorage.setItem(
    `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`,
    JSON.stringify({
      members: [
        {
          id: '22222222-2222-4222-8222-222222222221',
          organisation_id: COMMUNITY_ORGANISATION_ID,
          person_id: '33333333-3333-4333-8333-333333333331',
          identity_id: null,
          email: 'active-only@example.test',
          display_name: 'Active Only',
          role: 'org_owner',
          state: 'active',
          source: 'owner_claim',
          account_kind: 'hosted',
          mfa_enrolled: true,
          last_seen_at: null,
          created_at: ts,
          updated_at: ts,
        },
        {
          id: '22222222-2222-4222-8222-222222222222',
          organisation_id: COMMUNITY_ORGANISATION_ID,
          person_id: '33333333-3333-4333-8333-333333333332',
          identity_id: null,
          email: 'removed-row@example.test',
          display_name: 'Removed Row',
          role: 'org_member',
          state: 'removed',
          source: 'invitation',
          account_kind: 'hosted',
          mfa_enrolled: false,
          last_seen_at: null,
          created_at: ts,
          updated_at: ts,
        },
      ],
      invitations: [],
      versions: {},
      replays: {},
    })
  )
  expect(await get(`${org}/memberships/count`)).toMatchObject({ count: 1 })
  expect(await get(`${org}/memberships/count?state=removed`)).toMatchObject({ count: 0 })
  expect((await get(`${org}/memberships`)).data).toHaveLength(1)

  // Case 4: Mutations under QuotaExceededError (readable store, full writes) retain creates, deletes, and unmutated creation receipts.
  sessionStorage.clear()
  resetPeopleState()
  const mutQuotaSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceededError', 'QuotaExceededError')
  })
  try {
    const qCreate = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'mut-quota-create',
      },
      body: JSON.stringify({
        invitations: [{ email: 'mut-quota@example.test', role: 'org_member' }],
      }),
    })
    expect(qCreate.status).toBe(201)
    const qCreatedInv = (await qCreate.json()).results[0].invitation as {
      id: string
      membership_id: string
    }
    expect(await get(`${org}/memberships/count?state=invited`)).toMatchObject({ count: 1 })
    expect(await get(`${org}/memberships/${qCreatedInv.membership_id}`)).toMatchObject({
      id: qCreatedInv.membership_id,
      person_id: null,
      state: 'invited',
      invitation_id: qCreatedInv.id,
    })
    const qResend = await fetch(base + `/invitations/${qCreatedInv.id}/actions/resend`, {
      method: 'POST',
      headers: { ...token('community'), 'Idempotency-Key': 'mut-quota-resend' },
    })
    expect(qResend.status).toBe(200)
    expect((await qResend.json()).sent_count).toBe(2)
    const qCreateReplay = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'mut-quota-create',
      },
      body: JSON.stringify({
        invitations: [{ email: 'mut-quota@example.test', role: 'org_member' }],
      }),
    })
    expect(qCreateReplay.status).toBe(201)
    expect(await qCreateReplay.json()).toMatchObject({
      created: 1,
      results: [
        {
          email: 'mut-quota@example.test',
          outcome: 'created',
          invitation: { id: qCreatedInv.id, sent_count: 1 },
        },
      ],
    })
    const qRevoke = await fetch(base + `/invitations/${qCreatedInv.id}`, {
      method: 'DELETE',
      headers: token('community'),
    })
    expect(qRevoke.status).toBe(204)
    expect(await get(`${org}/memberships/count?state=invited`)).toMatchObject({ count: 0 })
    expect((await get(`${org}/invitations`)).data).toHaveLength(0)
  } finally {
    mutQuotaSpy.mockRestore()
  }

  // Pure readPeopleState never mutates cached pre-migration snapshots.
  sessionStorage.clear()
  resetPeopleState()
  const preMigrationSnapshot = {
    members: [],
    invitations: [
      {
        id: 'pure-read-inv',
        organisation_id: COMMUNITY_ORGANISATION_ID,
        email: 'pure@example.test',
        role: 'org_member' as const,
        state: 'pending' as const,
        realm: 'community',
        invited_by: 'legacy-owner',
        expires_at: new Date(Date.now() + 86_400_000).toISOString(),
        accepted_at: null,
        membership_id: null,
        sent_count: 1,
        last_sent_at: ts,
        created_at: ts,
      },
    ],
    versions: {},
    replays: {},
  }
  sessionStorage.setItem(
    `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`,
    JSON.stringify(preMigrationSnapshot)
  )
  const reconciledDirect = reconcileLegacyInvitations(
    COMMUNITY_ORGANISATION_ID,
    preMigrationSnapshot
  )
  expect(reconciledDirect).not.toBe(preMigrationSnapshot)
  expect(reconciledDirect.members).toHaveLength(1)
  expect(preMigrationSnapshot.members).toHaveLength(0)
  expect(preMigrationSnapshot.invitations[0]?.membership_id).toBeNull()
  const reconciledRead = readPeopleState(COMMUNITY_ORGANISATION_ID, [])
  expect(reconciledRead.members).toHaveLength(1)

  // Case 5: Cold-reload SecurityError outage recovery preserves saved invites, deletes, equal-version PATCHes, and duplicate-email replays.
  sessionStorage.clear()
  resetPeopleState()
  const seededRoster = (await get(`${org}/memberships`)).data as Array<{
    id: string
    role: string
  }>
  const memberToDelete = seededRoster.find((m) => m.role !== 'org_owner')!
  const memberToPromote = seededRoster.find(
    (m) => m.role !== 'org_owner' && m.id !== memberToDelete.id
  )!
  const promoteDetailRes = await fetch(base + `${org}/memberships/${memberToPromote.id}`, {
    headers: token('community'),
  })
  const promoteEtag = promoteDetailRes.headers.get('ETag')!
  expect(
    (
      await fetch(base + `${org}/memberships/${memberToPromote.id}`, {
        method: 'PATCH',
        headers: {
          ...token('community'),
          'Content-Type': 'application/merge-patch+json',
          'If-Match': promoteEtag,
        },
        body: JSON.stringify({ role: 'org_admin' }),
      })
    ).status
  ).toBe(200)
  const savedCollision = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'cold-collision-key-a',
    },
    body: JSON.stringify({
      invitations: [{ email: 'collision@example.test', role: 'org_member' }],
    }),
  })
  expect(savedCollision.status).toBe(201)
  const savedCollisionId = (await savedCollision.json()).results[0].invitation.id as string

  // Cold reload, then both getItem and setItem throw SecurityError before any read succeeds.
  resetPeopleState()
  const secGetSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('SecurityError', 'SecurityError')
  })
  const secSetSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('SecurityError', 'SecurityError')
  })
  let outageCollisionInv: { id: string; membership_id: string }
  try {
    expect(
      (
        await fetch(base + `${org}/memberships/${memberToDelete.id}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
    const fallbackDetailRes = await fetch(base + `${org}/memberships/${memberToPromote.id}`, {
      headers: token('community'),
    })
    const fallbackEtag = fallbackDetailRes.headers.get('ETag')!
    expect(
      (
        await fetch(base + `${org}/memberships/${memberToPromote.id}`, {
          method: 'PATCH',
          headers: {
            ...token('community'),
            'Content-Type': 'application/merge-patch+json',
            'If-Match': fallbackEtag,
          },
          body: JSON.stringify({ state: 'suspended' }),
        })
      ).status
    ).toBe(200)
    const outageCollision = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'cold-collision-key-b',
      },
      body: JSON.stringify({
        invitations: [{ email: 'collision@example.test', role: 'org_member' }],
      }),
    })
    expect(outageCollision.status).toBe(201)
    outageCollisionInv = (await outageCollision.json()).results[0].invitation as {
      id: string
      membership_id: string
    }
    const outageExtra = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'cold-extra-key',
      },
      body: JSON.stringify({
        invitations: [{ email: 'outage-extra@example.test', role: 'org_member' }],
      }),
    })
    expect(outageExtra.status).toBe(201)
  } finally {
    secGetSpy.mockRestore()
    secSetSpy.mockRestore()
  }

  // Trigger recovery read, verify temporary collision IDs do not alias savedCollisionId, then reload from sessionStorage.
  expect((await get(`${org}/invitations`)).data.map((i: { id: string }) => i.id)).toContain(
    savedCollisionId
  )
  expect(
    (
      await fetch(base + `${org}/memberships/${outageCollisionInv.membership_id}`, {
        headers: token('community'),
      })
    ).status
  ).toBe(404)
  expect(
    (
      await fetch(base + `/invitations/${outageCollisionInv.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
  expect((await get(`${org}/invitations`)).data.map((i: { id: string }) => i.id)).toContain(
    savedCollisionId
  )
  resetPeopleState()
  expect(
    (await fetch(base + `${org}/memberships/${memberToDelete.id}`, { headers: token('community') }))
      .status
  ).toBe(404)
  expect(await get(`${org}/memberships/${memberToPromote.id}`)).toMatchObject({
    role: 'org_admin',
    state: 'suspended',
  })
  const recoveredInvites = (await get(`${org}/invitations`)).data as Array<{
    id: string
    email: string
  }>
  expect(recoveredInvites.map((i) => i.email)).toEqual([
    'collision@example.test',
    'outage-extra@example.test',
  ])
  expect(recoveredInvites[0]?.id).toBe(savedCollisionId)
  const retryKeyB = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'cold-collision-key-b',
    },
    body: JSON.stringify({
      invitations: [{ email: 'collision@example.test', role: 'org_member' }],
    }),
  })
  expect(retryKeyB.status).toBe(201)
  expect(await retryKeyB.json()).toMatchObject({
    created: 0,
    skipped: 1,
    results: [{ email: 'collision@example.test', outcome: 'already_invited', invitation: null }],
  })

  // Case 6: Same-key retry during cold outage followed by DELETE revokes the canonical saved invitation on recovery.
  sessionStorage.clear()
  resetPeopleState()
  const savedRevokeTarget = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'cold-revoke-key',
    },
    body: JSON.stringify({
      invitations: [{ email: 'cold-revoke@example.test', role: 'org_member' }],
    }),
  })
  expect(savedRevokeTarget.status).toBe(201)
  resetPeopleState()
  const revokeGetSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('SecurityError', 'SecurityError')
  })
  const revokeSetSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('SecurityError', 'SecurityError')
  })
  try {
    const tempCreate = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'cold-revoke-key',
      },
      body: JSON.stringify({
        invitations: [{ email: 'cold-revoke@example.test', role: 'org_member' }],
      }),
    })
    expect(tempCreate.status).toBe(201)
    const tempInvId = (await tempCreate.json()).results[0].invitation.id as string
    const delTemp = await fetch(base + `/invitations/${tempInvId}`, {
      method: 'DELETE',
      headers: token('community'),
    })
    expect(delTemp.status).toBe(204)
  } finally {
    revokeGetSpy.mockRestore()
    revokeSetSpy.mockRestore()
  }
  expect((await get(`${org}/invitations`)).data).toEqual([])
  expect(await get(`${org}/memberships/count?state=invited`)).toMatchObject({ count: 0 })

  // Case 7: Deleted seeded member re-invited during cold outage still produces a valid created row on recovery.
  sessionStorage.clear()
  resetPeopleState()
  const baseRoster = (await get(`${org}/memberships`)).data as Array<{
    id: string
    role: string
    email: string
  }>
  const deletedMember = baseRoster.find((m) => m.role !== 'org_owner')!
  expect(
    (
      await fetch(base + `${org}/memberships/${deletedMember.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)
  resetPeopleState()
  const reinviteGetSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('SecurityError', 'SecurityError')
  })
  const reinviteSetSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('SecurityError', 'SecurityError')
  })
  try {
    const outageReinvite = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'cold-reinvite-deleted',
      },
      body: JSON.stringify({
        invitations: [{ email: deletedMember.email, role: 'org_member' }],
      }),
    })
    expect(outageReinvite.status).toBe(201)
    expect((await outageReinvite.json()).results[0].outcome).toBe('already_member')
  } finally {
    reinviteGetSpy.mockRestore()
    reinviteSetSpy.mockRestore()
  }
  const recoveredReinvite = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'cold-reinvite-deleted',
    },
    body: JSON.stringify({
      invitations: [{ email: deletedMember.email, role: 'org_member' }],
    }),
  })
  expect(recoveredReinvite.status).toBe(201)
  const recoveredReinvitePayload = await recoveredReinvite.json()
  expect(recoveredReinvitePayload).toMatchObject({
    created: 1,
    skipped: 0,
    failed: 0,
  })
  expect(recoveredReinvitePayload.results).toHaveLength(1)
  const recoveredMembershipId = recoveredReinvitePayload.results[0].invitation
    .membership_id as string
  expect(await get(`${org}/memberships/${recoveredMembershipId}`)).toMatchObject({
    id: recoveredMembershipId,
    person_id: null,
    state: 'invited',
  })
})

it('does not alias an already_invited replay onto a newer invitation during cold outage recovery', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const email = 'dup-outage@groupe-vercelli.test'
  const firstRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'alias-first',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  expect(firstRes.status).toBe(201)
  const firstInvId = (await firstRes.json()).results[0].invitation.id as string

  const alreadyRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'alias-already',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  expect(alreadyRes.status).toBe(201)
  expect((await alreadyRes.json()).results[0]).toMatchObject({
    outcome: 'already_invited',
    invitation: null,
  })

  expect(
    (
      await fetch(base + `/invitations/${firstInvId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const secondRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'alias-second',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  expect(secondRes.status).toBe(201)
  const secondInvId = (await secondRes.json()).results[0].invitation.id as string

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempInvId: string
  try {
    const outageRes = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'alias-already',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    expect(outageRes.status).toBe(201)
    tempInvId = (await outageRes.json()).results[0].invitation.id as string
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  const revokeTempRes = await fetch(base + `/invitations/${tempInvId}`, {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(revokeTempRes.status).toBe(404)
  const remaining = (await get(`${org}/invitations`)) as { data: { id: string }[] }
  expect(remaining.data.some((inv) => inv.id === secondInvId)).toBe(true)
})

it('maps temp membership aliases from legacy replay receipts with null membership_id', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const email = 'legacy-replay@groupe-vercelli.test'
  const createRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'legacy-receipt-key',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  expect(createRes.status).toBe(201)
  const createdInv = (await createRes.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const persisted = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: { id: string }[]
    invitations: { id: string; membership_id: string | null }[]
    replays: Record<
      string,
      {
        response: { results: { invitation: { id: string; membership_id: string | null } | null }[] }
      }
    >
  }
  persisted.members = persisted.members.filter((m) => m.id !== createdInv.membership_id)
  persisted.invitations = persisted.invitations.map((inv) =>
    inv.id === createdInv.id ? { ...inv, membership_id: null } : inv
  )
  persisted.replays['invite:legacy-receipt-key']!.response.results[0]!.invitation!.membership_id =
    null
  sessionStorage.setItem(storageKey, JSON.stringify(persisted))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const outageRetry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'legacy-receipt-key',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    expect(outageRetry.status).toBe(201)
    tempMemId = (await outageRetry.json()).results[0].invitation.membership_id as string
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  const deleteViaTemp = await fetch(base + `${org}/memberships/${tempMemId}`, {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(deleteViaTemp.status).toBe(200)
  const invAfter = (await get(`${org}/invitations`)) as { data: { id: string }[] }
  expect(invAfter.data.some((inv) => inv.id === createdInv.id)).toBe(false)
})

it('resolves temp outage IDs when post-recovery reads and deletes run after storage restores', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const emailA = 'post-recover-inv@groupe-vercelli.test'
  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'post-recover-a',
    },
    body: JSON.stringify({ invitations: [{ email: emailA, role: 'org_member' }] }),
  })
  expect(createA.status).toBe(201)
  const canonicalA = (await createA.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  const emailB = 'post-recover-mem@groupe-vercelli.test'
  const createB = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'post-recover-b',
    },
    body: JSON.stringify({ invitations: [{ email: emailB, role: 'org_member' }] }),
  })
  expect(createB.status).toBe(201)
  const canonicalB = (await createB.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempA: { id: string; membership_id: string }
  let tempB: { id: string; membership_id: string }
  try {
    const retryA = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'post-recover-a',
      },
      body: JSON.stringify({ invitations: [{ email: emailA, role: 'org_member' }] }),
    })
    tempA = (await retryA.json()).results[0].invitation
    const retryB = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'post-recover-b',
      },
      body: JSON.stringify({ invitations: [{ email: emailB, role: 'org_member' }] }),
    })
    tempB = (await retryB.json()).results[0].invitation
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(await get(`${org}/memberships/${tempA.membership_id}`)).toMatchObject({
    id: canonicalA.membership_id,
    state: 'invited',
    invitation_id: canonicalA.id,
  })
  expect(
    (
      await fetch(base + `/invitations/${tempA.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)
  expect(
    (
      await fetch(base + `${org}/memberships/${tempB.membership_id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)
  const remaining = (await get(`${org}/invitations`)) as { data: { id: string }[] }
  expect(remaining.data.some((inv) => inv.id === canonicalA.id || inv.id === canonicalB.id)).toBe(
    false
  )
})

it('uses deterministic IDs when reconstructing a skipped cold-outage invite row', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; email: string; role: string }[]
  }
  const deletedMember = roster.data.find((m) => m.role !== 'org_owner')!
  expect(
    (
      await fetch(base + `${org}/memberships/${deletedMember.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)

  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const snapshot = sessionStorage.getItem(storageKey)!
  const runCycle = async () => {
    sessionStorage.setItem(storageKey, snapshot)
    resetPeopleState()
    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    try {
      const res = await fetch(base + `${org}/invitations`, {
        method: 'POST',
        headers: {
          ...token('community'),
          'Content-Type': 'application/json',
          'Idempotency-Key': 'deterministic-outage-row',
        },
        body: JSON.stringify({
          invitations: [{ email: deletedMember.email, role: 'org_member' }],
        }),
      })
      expect(res.status).toBe(201)
    } finally {
      getSpy.mockRestore()
      setSpy.mockRestore()
    }
    const list = (await get(`${org}/invitations`)) as {
      data: { id: string; membership_id: string | null; email: string }[]
    }
    return list.data.find((inv) => inv.email === deletedMember.email.toLowerCase())!
  }

  const first = await runCycle()
  const second = await runCycle()
  expect(first.id).toBe(second.id)
  expect(first.membership_id).toBe(second.membership_id)
})

it('preserves saved invitations when storage reads fail but writes succeed before recovery', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const firstRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'read-fail-first',
    },
    body: JSON.stringify({
      invitations: [{ email: 'read-fail-1@example.test', role: 'org_member' }],
    }),
  })
  expect(firstRes.status).toBe(201)
  const firstId = (await firstRes.json()).results[0].invitation.id as string

  resetPeopleState()
  const getOnlySpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Read blocked', 'SecurityError')
  })
  let secondId: string
  try {
    const secondRes = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'read-fail-second',
      },
      body: JSON.stringify({
        invitations: [{ email: 'read-fail-2@example.test', role: 'org_member' }],
      }),
    })
    expect(secondRes.status).toBe(201)
    secondId = (await secondRes.json()).results[0].invitation.id as string
  } finally {
    getOnlySpy.mockRestore()
  }

  const list = (await get(`${org}/invitations`)) as { data: { id: string }[] }
  expect(list.data.map((inv) => inv.id)).toContain(firstId)
  expect(list.data.map((inv) => inv.id)).toContain(secondId)
})

it('drops a conflicting same-field cold-outage PATCH instead of overwriting newer saved changes', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  const detail = await fetch(base + `${org}/memberships/${target.id}`, {
    headers: token('community'),
  })
  const initialEtag = detail.headers.get('ETag')!

  expect(
    (
      await fetch(base + `${org}/memberships/${target.id}`, {
        method: 'PATCH',
        headers: {
          ...token('community'),
          'Content-Type': 'application/merge-patch+json',
          'If-Match': initialEtag,
        },
        body: JSON.stringify({ role: 'org_admin' }),
      })
    ).status
  ).toBe(200)

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    const fallbackDetail = await fetch(base + `${org}/memberships/${target.id}`, {
      headers: token('community'),
    })
    const fallbackEtag = fallbackDetail.headers.get('ETag')!
    const outagePatch = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'PATCH',
      headers: {
        ...token('community'),
        'Content-Type': 'application/merge-patch+json',
        'If-Match': fallbackEtag,
      },
      body: JSON.stringify({ role: 'org_billing' }),
    })
    expect(outagePatch.status).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(await get(`${org}/memberships/${target.id}`)).toMatchObject({
    id: target.id,
    role: 'org_admin',
  })
})

it('does not allow cold-outage PATCH replay to reactivate a stored removed membership', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  const initialCount = ((await get(`${org}/memberships/count?state=active`)) as { count: number })
    .count
  expect(
    (
      await fetch(base + `${org}/invitations`, {
        method: 'POST',
        headers: {
          ...token('community'),
          'Content-Type': 'application/json',
          'Idempotency-Key': 'removed-setup-key',
        },
        body: JSON.stringify({
          invitations: [{ email: 'removed-setup@example.test', role: 'org_member' }],
        }),
      })
    ).status
  ).toBe(201)
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const saved = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: { id: string; state: string }[]
  }
  saved.members = saved.members.map((m) => (m.id === target.id ? { ...m, state: 'removed' } : m))
  sessionStorage.setItem(storageKey, JSON.stringify(saved))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    const fallbackDetail = await fetch(base + `${org}/memberships/${target.id}`, {
      headers: token('community'),
    })
    const fallbackEtag = fallbackDetail.headers.get('ETag')!
    expect(
      (
        await fetch(base + `${org}/memberships/${target.id}`, {
          method: 'PATCH',
          headers: {
            ...token('community'),
            'Content-Type': 'application/merge-patch+json',
            'If-Match': fallbackEtag,
          },
          body: JSON.stringify({ state: 'active' }),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (await fetch(base + `${org}/memberships/${target.id}`, { headers: token('community') })).status
  ).toBe(404)
  expect(await get(`${org}/memberships/count?state=active`)).toMatchObject({
    count: initialCount - 1,
  })
})

it('does not alias skipped already_invited replay results even when invitation is populated', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const email = 'populated-skipped@example.test'
  const createRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'populated-skip-first',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const canonicalInv = (await createRes.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  const skippedRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'populated-skip-replay',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  expect(skippedRes.status).toBe(201)

  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const persisted = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    replays: Record<
      string,
      { response: { results: Array<{ outcome: string; invitation: unknown }> } }
    >
  }
  persisted.replays['invite:populated-skip-replay']!.response.results[0]!.invitation = canonicalInv
  sessionStorage.setItem(storageKey, JSON.stringify(persisted))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempInvId: string
  try {
    const outageRetry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'populated-skip-replay',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    tempInvId = (await outageRetry.json()).results[0].invitation.id as string
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `/invitations/${tempInvId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
  const list = (await get(`${org}/invitations`)) as { data: { id: string }[] }
  expect(list.data.some((inv) => inv.id === canonicalInv.id)).toBe(true)
})

it('preserves external storage writes when a warm-cache read fails before saving a new invite', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'warm-fail-a',
    },
    body: JSON.stringify({ invitations: [{ email: 'warm-a@example.test', role: 'org_member' }] }),
  })
  expect(createA.status).toBe(201)
  const invA = (await createA.json()).results[0].invitation as {
    id: string
    created_at: string
    expires_at: string
    invited_by: string
    realm: string
  }

  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const saved = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown>>
    invitations: Array<Record<string, unknown>>
  }
  const invBId = '22222222-3333-4444-8555-666666666666'
  const memBId = '33333333-4444-4555-8666-777777777777'
  saved.invitations.push({
    id: invBId,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    email: 'warm-b@example.test',
    role: 'org_member',
    state: 'pending',
    realm: invA.realm,
    invited_by: invA.invited_by,
    expires_at: invA.expires_at,
    accepted_at: null,
    membership_id: memBId,
    sent_count: 1,
    last_sent_at: invA.created_at,
    created_at: invA.created_at,
  })
  saved.members.push({
    id: memBId,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    person_id: null,
    identity_id: null,
    email: 'warm-b@example.test',
    display_name: null,
    role: 'org_member',
    state: 'invited',
    source: 'invitation',
    account_kind: 'hosted',
    mfa_enrolled: false,
    last_seen_at: null,
    created_at: invA.created_at,
    updated_at: invA.created_at,
  })
  sessionStorage.setItem(storageKey, JSON.stringify(saved))

  const getOnlySpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Read blocked', 'SecurityError')
  })
  let invCId: string
  try {
    const createC = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'warm-fail-c',
      },
      body: JSON.stringify({ invitations: [{ email: 'warm-c@example.test', role: 'org_member' }] }),
    })
    expect(createC.status).toBe(201)
    invCId = (await createC.json()).results[0].invitation.id as string
  } finally {
    getOnlySpy.mockRestore()
  }

  const ids = ((await get(`${org}/invitations`)) as { data: { id: string }[] }).data.map(
    (inv) => inv.id
  )
  expect(ids).toContain(invA.id)
  expect(ids).toContain(invBId)
  expect(ids).toContain(invCId)
})

it('retains pending outage mutations when recovery hit quota and another tab writes before retry', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'quota-rec-a',
    },
    body: JSON.stringify({ invitations: [{ email: 'qrec-a@example.test', role: 'org_member' }] }),
  })
  const invA = (await createA.json()).results[0].invitation as {
    id: string
    created_at: string
    expires_at: string
    invited_by: string
    realm: string
  }

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceeded', 'QuotaExceededError')
  })
  let invBId: string
  try {
    const createB = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'quota-rec-b',
      },
      body: JSON.stringify({ invitations: [{ email: 'qrec-b@example.test', role: 'org_member' }] }),
    })
    expect(createB.status).toBe(201)
    invBId = (await createB.json()).results[0].invitation.id as string
  } finally {
    getSpy.mockRestore()
  }

  const firstRecoveryIds = (
    (await get(`${org}/invitations`)) as { data: { id: string }[] }
  ).data.map((inv) => inv.id)
  expect(firstRecoveryIds).toEqual([invA.id, invBId])
  setSpy.mockRestore()

  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const externalSaved = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown>>
    invitations: Array<Record<string, unknown>>
  }
  const invCId = '44444444-5555-4666-8777-888888888888'
  const memCId = '55555555-6666-4777-8888-999999999999'
  externalSaved.invitations.push({
    id: invCId,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    email: 'qrec-c@example.test',
    role: 'org_member',
    state: 'pending',
    realm: invA.realm,
    invited_by: invA.invited_by,
    expires_at: invA.expires_at,
    accepted_at: null,
    membership_id: memCId,
    sent_count: 1,
    last_sent_at: invA.created_at,
    created_at: invA.created_at,
  })
  externalSaved.members.push({
    id: memCId,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    person_id: null,
    identity_id: null,
    email: 'qrec-c@example.test',
    display_name: null,
    role: 'org_member',
    state: 'invited',
    source: 'invitation',
    account_kind: 'hosted',
    mfa_enrolled: false,
    last_seen_at: null,
    created_at: invA.created_at,
    updated_at: invA.created_at,
  })
  sessionStorage.setItem(storageKey, JSON.stringify(externalSaved))

  const finalIds = ((await get(`${org}/invitations`)) as { data: { id: string }[] }).data.map(
    (inv) => inv.id
  )
  expect(finalIds).toContain(invA.id)
  expect(finalIds).toContain(invBId)
  expect(finalIds).toContain(invCId)

  const replayB = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'quota-rec-b',
    },
    body: JSON.stringify({ invitations: [{ email: 'qrec-b@example.test', role: 'org_member' }] }),
  })
  expect((await replayB.json()).results[0].invitation.id).toBe(invBId)
})

it('applies an independent state PATCH after an earlier role PATCH conflicts on recovery', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  const initialDetail = await fetch(base + `${org}/memberships/${target.id}`, {
    headers: token('community'),
  })
  const initialEtag = initialDetail.headers.get('ETag')!

  expect(
    (
      await fetch(base + `${org}/memberships/${target.id}`, {
        method: 'PATCH',
        headers: {
          ...token('community'),
          'Content-Type': 'application/merge-patch+json',
          'If-Match': initialEtag,
        },
        body: JSON.stringify({ role: 'org_admin' }),
      })
    ).status
  ).toBe(200)

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    const fallbackDetail = await fetch(base + `${org}/memberships/${target.id}`, {
      headers: token('community'),
    })
    const fallbackEtag1 = fallbackDetail.headers.get('ETag')!
    const rolePatch = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'PATCH',
      headers: {
        ...token('community'),
        'Content-Type': 'application/merge-patch+json',
        'If-Match': fallbackEtag1,
      },
      body: JSON.stringify({ role: 'org_billing' }),
    })
    expect(rolePatch.status).toBe(200)
    const fallbackEtag2 = rolePatch.headers.get('ETag')!
    const statePatch = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'PATCH',
      headers: {
        ...token('community'),
        'Content-Type': 'application/merge-patch+json',
        'If-Match': fallbackEtag2,
      },
      body: JSON.stringify({ state: 'suspended' }),
    })
    expect(statePatch.status).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(await get(`${org}/memberships/${target.id}`)).toMatchObject({
    id: target.id,
    role: 'org_admin',
    state: 'suspended',
  })
})

it('enforces If-Match on queued cold-outage membership DELETE during recovery', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  const initialDetail = await fetch(base + `${org}/memberships/${target.id}`, {
    headers: token('community'),
  })
  const initialEtag = initialDetail.headers.get('ETag')!

  expect(
    (
      await fetch(base + `${org}/memberships/${target.id}`, {
        method: 'PATCH',
        headers: {
          ...token('community'),
          'Content-Type': 'application/merge-patch+json',
          'If-Match': initialEtag,
        },
        body: JSON.stringify({ role: 'org_admin' }),
      })
    ).status
  ).toBe(200)

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    const fallbackDetail = await fetch(base + `${org}/memberships/${target.id}`, {
      headers: token('community'),
    })
    const staleEtag = fallbackDetail.headers.get('ETag')!
    expect(
      (
        await fetch(base + `${org}/memberships/${target.id}`, {
          method: 'DELETE',
          headers: {
            ...token('community'),
            'If-Match': staleEtag,
          },
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(await get(`${org}/memberships/${target.id}`)).toMatchObject({
    id: target.id,
    role: 'org_admin',
  })
})

it('does not commit a divergent already_invited receipt when only the first read throws', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const email = 'once-fail-dup@example.test'
  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'once-fail-a',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  expect(createA.status).toBe(201)
  const invAId = (await createA.json()).results[0].invitation.id as string

  resetPeopleState()
  const origGetItem = Storage.prototype.getItem
  let threwPeopleRead = false
  const getOnceSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(function (
    this: Storage,
    key: string
  ) {
    if (!threwPeopleRead && key.startsWith('kodera.demo.people.')) {
      threwPeopleRead = true
      throw new DOMException('Transient read error', 'SecurityError')
    }
    return origGetItem.call(this, key)
  })
  let tempInvId: string
  try {
    const postB = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'once-fail-b',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    expect(postB.status).toBe(201)
    tempInvId = (await postB.json()).results[0].invitation.id as string
  } finally {
    getOnceSpy.mockRestore()
  }

  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const rawAfterPost = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    invitations: { id: string }[]
    replays: Record<string, unknown>
  }
  expect(rawAfterPost.invitations.map((inv) => inv.id)).toEqual([invAId])
  expect(rawAfterPost.replays['invite:once-fail-b']).toBeUndefined()

  expect(
    (
      await fetch(base + `/invitations/${tempInvId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
  expect(
    ((await get(`${org}/invitations`)) as { data: { id: string }[] }).data.map((i) => i.id)
  ).toEqual([invAId])
})

it('preserves stored removed tombstones across both live and cold-outage DELETE calls', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  expect(
    (
      await fetch(base + `${org}/invitations`, {
        method: 'POST',
        headers: {
          ...token('community'),
          'Content-Type': 'application/json',
          'Idempotency-Key': 'tombstone-setup',
        },
        body: JSON.stringify({ invitations: [{ email: 'tomb@example.test', role: 'org_member' }] }),
      })
    ).status
  ).toBe(201)

  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const saved = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: { id: string; state: string }[]
  }
  saved.members = saved.members.map((m) => (m.id === target.id ? { ...m, state: 'removed' } : m))
  sessionStorage.setItem(storageKey, JSON.stringify(saved))

  const liveRepeatDelete = await fetch(base + `${org}/memberships/${target.id}`, {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(liveRepeatDelete.status).toBe(200)
  expect(await liveRepeatDelete.json()).toMatchObject({ id: target.id, state: 'removed' })

  const storedAfterLive = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: { id: string; state: string }[]
  }
  expect(storedAfterLive.members.find((m) => m.id === target.id)?.state).toBe('removed')

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    const outageDelete = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'DELETE',
      headers: token('community'),
    })
    expect(outageDelete.status).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (await fetch(base + `${org}/memberships/${target.id}`, { headers: token('community') })).status
  ).toBe(404)
  const storedAfterCold = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: { id: string; state: string }[]
  }
  expect(storedAfterCold.members.find((m) => m.id === target.id)?.state).toBe('removed')
})

it('accepts conditional DELETE with temp outage ETag after cold same-key invite retry', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const createRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'alias-etag-delete',
    },
    body: JSON.stringify({
      invitations: [{ email: 'etag-alias@example.test', role: 'org_member' }],
    }),
  })
  expect(createRes.status).toBe(201)
  const canonicalInv = (await createRes.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    const retryRes = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'alias-etag-delete',
      },
      body: JSON.stringify({
        invitations: [{ email: 'etag-alias@example.test', role: 'org_member' }],
      }),
    })
    const tempMemId = (await retryRes.json()).results[0].invitation.membership_id as string
    const tempDetail = await fetch(base + `${org}/memberships/${tempMemId}`, {
      headers: token('community'),
    })
    const tempEtag = tempDetail.headers.get('ETag')!
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: { ...token('community'), 'If-Match': tempEtag },
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${canonicalInv.membership_id}`, {
        headers: token('community'),
      })
    ).status
  ).toBe(404)
  const invList = (await get(`${org}/invitations`)) as { data: { id: string }[] }
  expect(invList.data.some((inv) => inv.id === canonicalInv.id)).toBe(false)
})

it('preserves non-conflicting state change when role conflicts inside the same combined PATCH', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  const detail = await fetch(base + `${org}/memberships/${target.id}`, {
    headers: token('community'),
  })
  const etag = detail.headers.get('ETag')!

  expect(
    (
      await fetch(base + `${org}/memberships/${target.id}`, {
        method: 'PATCH',
        headers: {
          ...token('community'),
          'Content-Type': 'application/merge-patch+json',
          'If-Match': etag,
        },
        body: JSON.stringify({ role: 'org_admin' }),
      })
    ).status
  ).toBe(200)

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    const fallbackDetail = await fetch(base + `${org}/memberships/${target.id}`, {
      headers: token('community'),
    })
    const fallbackEtag = fallbackDetail.headers.get('ETag')!
    expect(
      (
        await fetch(base + `${org}/memberships/${target.id}`, {
          method: 'PATCH',
          headers: {
            ...token('community'),
            'Content-Type': 'application/merge-patch+json',
            'If-Match': fallbackEtag,
          },
          body: JSON.stringify({ role: 'org_billing', state: 'suspended' }),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(await get(`${org}/memberships/${target.id}`)).toMatchObject({
    id: target.id,
    role: 'org_admin',
    state: 'suspended',
  })
})

it('allows fresh post-recovery role PATCH and DELETE against quota-blocked recovery reads', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const nonOwners = roster.data.filter((m) => m.role !== 'org_owner')
  const patchTarget = nonOwners[0]!
  const deleteTarget = nonOwners[1]!

  for (const target of [patchTarget, deleteTarget]) {
    const detail = await fetch(base + `${org}/memberships/${target.id}`, {
      headers: token('community'),
    })
    expect(
      (
        await fetch(base + `${org}/memberships/${target.id}`, {
          method: 'PATCH',
          headers: {
            ...token('community'),
            'Content-Type': 'application/merge-patch+json',
            'If-Match': detail.headers.get('ETag')!,
          },
          body: JSON.stringify({ role: 'org_admin' }),
        })
      ).status
    ).toBe(200)
  }

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceeded', 'QuotaExceededError')
  })
  try {
    for (const target of [patchTarget, deleteTarget]) {
      const fbDetail = await fetch(base + `${org}/memberships/${target.id}`, {
        headers: token('community'),
      })
      expect(
        (
          await fetch(base + `${org}/memberships/${target.id}`, {
            method: 'PATCH',
            headers: {
              ...token('community'),
              'Content-Type': 'application/merge-patch+json',
              'If-Match': fbDetail.headers.get('ETag')!,
            },
            body: JSON.stringify({ role: 'org_billing' }),
          })
        ).status
      ).toBe(200)
    }
  } finally {
    getSpy.mockRestore()
  }

  const recPatchDetail = await fetch(base + `${org}/memberships/${patchTarget.id}`, {
    headers: token('community'),
  })
  expect(
    (
      await fetch(base + `${org}/memberships/${patchTarget.id}`, {
        method: 'PATCH',
        headers: {
          ...token('community'),
          'Content-Type': 'application/merge-patch+json',
          'If-Match': recPatchDetail.headers.get('ETag')!,
        },
        body: JSON.stringify({ role: 'org_billing' }),
      })
    ).status
  ).toBe(200)

  const recDeleteDetail = await fetch(base + `${org}/memberships/${deleteTarget.id}`, {
    headers: token('community'),
  })
  expect(
    (
      await fetch(base + `${org}/memberships/${deleteTarget.id}`, {
        method: 'DELETE',
        headers: {
          ...token('community'),
          'If-Match': recDeleteDetail.headers.get('ETag')!,
        },
      })
    ).status
  ).toBe(200)

  setSpy.mockRestore()
  expect(await get(`${org}/memberships/${patchTarget.id}`)).toMatchObject({
    id: patchTarget.id,
    role: 'org_billing',
  })
  expect(
    (await fetch(base + `${org}/memberships/${deleteTarget.id}`, { headers: token('community') }))
      .status
  ).toBe(404)
})

it('maps reconstructed deleted-member outage invite IDs onto later external same-key creation receipts', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; email: string; role: string }[]
  }
  const deletedMember = roster.data.find((m) => m.role !== 'org_owner')!
  expect(
    (
      await fetch(base + `${org}/memberships/${deletedMember.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceeded', 'QuotaExceededError')
  })
  try {
    const outageInv = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'reconst-alias-key',
      },
      body: JSON.stringify({ invitations: [{ email: deletedMember.email, role: 'org_member' }] }),
    })
    expect((await outageInv.json()).results[0].outcome).toBe('already_member')
  } finally {
    getSpy.mockRestore()
  }

  const recRetry = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'reconst-alias-key',
    },
    body: JSON.stringify({ invitations: [{ email: deletedMember.email, role: 'org_member' }] }),
  })
  const recInv = (await recRetry.json()).results[0].invitation as {
    id: string
    membership_id: string
  }
  expect(await get(`${org}/memberships/${recInv.membership_id}`)).toMatchObject({
    id: recInv.membership_id,
    state: 'invited',
    invitation_id: recInv.id,
  })
  expect(
    (
      await fetch(base + `${org}/memberships/${recInv.membership_id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)

  setSpy.mockRestore()
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const externalSaved = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown>>
    invitations: Array<Record<string, unknown>>
    replays: Record<string, unknown>
  }
  const canonicalId = '66666666-7777-4888-8999-aaaaaaaaaaaa'
  const canonicalMemId = '77777777-8888-4999-8aaa-bbbbbbbbbbbb'
  const nowTs = new Date().toISOString()
  const canonicalInv = {
    id: canonicalId,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    email: deletedMember.email.toLowerCase(),
    role: 'org_member',
    state: 'pending',
    realm: 'groupe-vercelli',
    invited_by: roster.data.find((m) => m.role === 'org_owner')!.id,
    expires_at: nowTs,
    accepted_at: null,
    membership_id: canonicalMemId,
    sent_count: 1,
    last_sent_at: nowTs,
    created_at: nowTs,
  }
  externalSaved.invitations.push(canonicalInv)
  externalSaved.members.push({
    id: canonicalMemId,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    person_id: null,
    identity_id: null,
    email: deletedMember.email.toLowerCase(),
    display_name: null,
    role: 'org_member',
    state: 'invited',
    source: 'invitation',
    account_kind: 'hosted',
    mfa_enrolled: false,
    last_seen_at: null,
    created_at: nowTs,
    updated_at: nowTs,
  })
  externalSaved.replays['invite:reconst-alias-key'] = {
    signature: JSON.stringify({
      invitations: [{ email: deletedMember.email, role: 'org_member' }],
    }),
    response: {
      created: 1,
      skipped: 0,
      failed: 0,
      results: [
        { email: deletedMember.email.toLowerCase(), outcome: 'created', invitation: canonicalInv },
      ],
    },
  }
  sessionStorage.setItem(storageKey, JSON.stringify(externalSaved))

  const finalInvs = (await get(`${org}/invitations`)) as { data: { id: string }[] }
  expect(finalInvs.data.some((inv) => inv.id === canonicalId)).toBe(false)
})

it('discards speculative aliases when quota-blocked recovery replay targets a later changed snapshot', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const other = roster.data.find((m) => m.role !== 'org_owner')!

  const createCanonicalX = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'speculative-alias-key',
    },
    body: JSON.stringify({
      invitations: [{ email: 'spec-alias@example.test', role: 'org_member' }],
    }),
  })
  const canonicalX = (await createCanonicalX.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceeded', 'QuotaExceededError')
  })
  let tempInv: { id: string; membership_id: string }
  try {
    const outageRetry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'speculative-alias-key',
      },
      body: JSON.stringify({
        invitations: [{ email: 'spec-alias@example.test', role: 'org_member' }],
      }),
    })
    tempInv = (await outageRetry.json()).results[0].invitation as {
      id: string
      membership_id: string
    }
  } finally {
    getSpy.mockRestore()
  }

  expect(((await get(`${org}/invitations`)) as { data: { id: string }[] }).data[0]?.id).toBe(
    canonicalX.id
  )
  setSpy.mockRestore()

  sessionStorage.clear()
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const baseWithRoleEdit = {
    members: roster.data.map((m) => (m.id === other.id ? { ...m, role: 'org_admin' } : m)),
    invitations: [],
    versions: { [other.id]: 2 },
    replays: {},
  }
  sessionStorage.setItem(storageKey, JSON.stringify(baseWithRoleEdit))

  expect(await get(`${org}/memberships/${tempInv.membership_id}`)).toMatchObject({
    id: tempInv.membership_id,
    state: 'invited',
    invitation_id: tempInv.id,
  })
  expect(
    (
      await fetch(base + `/invitations/${tempInv.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)
})

it('returns exact Core tombstone projection across repeated conditional DELETEs', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  const detail = await fetch(base + `${org}/memberships/${target.id}`, {
    headers: token('community'),
  })
  const etag = detail.headers.get('ETag')!

  const firstDelete = await fetch(base + `${org}/memberships/${target.id}`, {
    method: 'DELETE',
    headers: { ...token('community'), 'If-Match': etag },
  })
  expect(firstDelete.status).toBe(200)
  const firstPayload = (await firstDelete.json()) as Record<string, unknown>
  expect(Object.keys(firstPayload).sort()).toEqual([
    'created_at',
    'id',
    'organisation_id',
    'role',
    'state',
    'updated_at',
  ])
  expect(firstPayload.state).toBe('removed')

  const retryDelete = await fetch(base + `${org}/memberships/${target.id}`, {
    method: 'DELETE',
    headers: { ...token('community'), 'If-Match': etag },
  })
  expect(retryDelete.status).toBe(200)
  const retryPayload = (await retryDelete.json()) as Record<string, unknown>
  expect(retryPayload).toEqual(firstPayload)
  expect(
    (await fetch(base + `${org}/memberships/${target.id}`, { headers: token('community') })).status
  ).toBe(404)
})

it('allows reading and reactivating a suspended second owner when an active owner exists', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const second = roster.data.find((m) => m.role !== 'org_owner')!
  const d1 = await fetch(base + `${org}/memberships/${second.id}`, { headers: token('community') })
  const promote = await fetch(base + `${org}/memberships/${second.id}`, {
    method: 'PATCH',
    headers: {
      ...token('community'),
      'Content-Type': 'application/merge-patch+json',
      'If-Match': d1.headers.get('ETag')!,
    },
    body: JSON.stringify({ role: 'org_owner' }),
  })
  expect(promote.status).toBe(200)

  const suspend = await fetch(base + `${org}/memberships/${second.id}`, {
    method: 'PATCH',
    headers: {
      ...token('community'),
      'Content-Type': 'application/merge-patch+json',
      'If-Match': promote.headers.get('ETag')!,
    },
    body: JSON.stringify({ state: 'suspended' }),
  })
  expect(suspend.status).toBe(200)

  const suspendedDetail = await get(`${org}/memberships/${second.id}`)
  expect(suspendedDetail).toMatchObject({
    id: second.id,
    role: 'org_owner',
    state: 'suspended',
    can_change_role: true,
    can_remove: true,
    blocked_reason: null,
  })

  const reactivate = await fetch(base + `${org}/memberships/${second.id}`, {
    method: 'PATCH',
    headers: {
      ...token('community'),
      'Content-Type': 'application/merge-patch+json',
      'If-Match': suspend.headers.get('ETag')!,
    },
    body: JSON.stringify({ state: 'active' }),
  })
  expect(reactivate.status).toBe(200)
  expect(await get(`${org}/memberships/${second.id}`)).toMatchObject({
    id: second.id,
    role: 'org_owner',
    state: 'active',
  })
})

it('rejects a queued conditional DELETE when equal-version stored role conflicts with outage edit', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  const detail = await fetch(base + `${org}/memberships/${target.id}`, {
    headers: token('community'),
  })
  const initialEtag = detail.headers.get('ETag')!

  expect(
    (
      await fetch(base + `${org}/memberships/${target.id}`, {
        method: 'PATCH',
        headers: {
          ...token('community'),
          'Content-Type': 'application/merge-patch+json',
          'If-Match': initialEtag,
        },
        body: JSON.stringify({ role: 'org_admin' }),
      })
    ).status
  ).toBe(200)

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    const fbDetail = await fetch(base + `${org}/memberships/${target.id}`, {
      headers: token('community'),
    })
    const billingPatch = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'PATCH',
      headers: {
        ...token('community'),
        'Content-Type': 'application/merge-patch+json',
        'If-Match': fbDetail.headers.get('ETag')!,
      },
      body: JSON.stringify({ role: 'org_billing' }),
    })
    expect(billingPatch.status).toBe(200)
    expect(
      (
        await fetch(base + `${org}/memberships/${target.id}`, {
          method: 'DELETE',
          headers: {
            ...token('community'),
            'If-Match': billingPatch.headers.get('ETag')!,
          },
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(await get(`${org}/memberships/${target.id}`)).toMatchObject({
    id: target.id,
    role: 'org_admin',
    state: 'active',
  })
})

it('accepts conditional DELETE through a temp membership URL after its alias is committed during write outage', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const email = 'committed-temp-del@example.test'
  const createRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'committed-temp-key',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const canonical = (await createRes.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceeded', 'QuotaExceededError')
  })
  let tempMemId: string
  let tempEtag: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'committed-temp-key',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
    const tempDetail = await fetch(base + `${org}/memberships/${tempMemId}`, {
      headers: token('community'),
    })
    tempEtag = tempDetail.headers.get('ETag')!
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  // Trigger recovery to commit alias, then block writes for DELETE through temporary URL.
  expect(((await get(`${org}/invitations`)) as { data: { id: string }[] }).data[0]?.id).toBe(
    canonical.id
  )
  const writeFailSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceeded', 'QuotaExceededError')
  })
  try {
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: { ...token('community'), 'If-Match': tempEtag },
        })
      ).status
    ).toBe(200)
  } finally {
    writeFailSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${canonical.membership_id}`, {
        headers: token('community'),
      })
    ).status
  ).toBe(404)
  const list = (await get(`${org}/invitations`)) as { data: { id: string }[] }
  expect(list.data.some((inv) => inv.id === canonical.id)).toBe(false)
})

it('resolves queued outage revoke against recreated temp invitation when speculative snapshot drops', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const other = roster.data.find((m) => m.role !== 'org_owner')!

  await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'spec-revoke-key',
    },
    body: JSON.stringify({ invitations: [{ email: 'spec-rev@example.test', role: 'org_member' }] }),
  })

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceeded', 'QuotaExceededError')
  })
  let tempInvId: string
  try {
    const outageRetry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'spec-revoke-key',
      },
      body: JSON.stringify({
        invitations: [{ email: 'spec-rev@example.test', role: 'org_member' }],
      }),
    })
    tempInvId = (await outageRetry.json()).results[0].invitation.id as string
  } finally {
    getSpy.mockRestore()
  }

  // Trigger speculative alias during quota block, then revoke tempInvId while quota still blocks.
  await get(`${org}/invitations`)
  expect(
    (
      await fetch(base + `/invitations/${tempInvId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)
  setSpy.mockRestore()

  // External snapshot drops the saved receipt before writes resume.
  sessionStorage.clear()
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.setItem(
    storageKey,
    JSON.stringify({
      members: roster.data.map((m) => (m.id === other.id ? { ...m, role: 'org_admin' } : m)),
      invitations: [],
      versions: { [other.id]: 2 },
      replays: {},
    })
  )

  const list = (await get(`${org}/invitations`)) as { data: { id: string }[] }
  expect(list.data).toHaveLength(0)
})

it('commits resolved aliases when savePeopleState persists after recovery read hit quota', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const createFirst = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'alias-save-commit-k1',
    },
    body: JSON.stringify({
      invitations: [{ email: 'commit-alias-1@example.test', role: 'org_member' }],
    }),
  })
  const canonical1 = (await createFirst.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceeded', 'QuotaExceededError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'alias-save-commit-k1',
      },
      body: JSON.stringify({
        invitations: [{ email: 'commit-alias-1@example.test', role: 'org_member' }],
      }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  // First setItem (recovery inside readPeopleState during POST) throws; POST's own savePeopleState succeeds.
  const origSetItem = Storage.prototype.setItem
  let failedOnce = false
  const onceSetSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (
    this: Storage,
    k: string,
    v: string
  ) {
    if (!failedOnce) {
      failedOnce = true
      throw new DOMException('Transient quota', 'QuotaExceededError')
    }
    return origSetItem.call(this, k, v)
  })
  try {
    expect(
      (
        await fetch(base + `${org}/invitations`, {
          method: 'POST',
          headers: {
            ...token('community'),
            'Content-Type': 'application/json',
            'Idempotency-Key': 'alias-save-commit-k2',
          },
          body: JSON.stringify({
            invitations: [{ email: 'commit-alias-2@example.test', role: 'org_member' }],
          }),
        })
      ).status
    ).toBe(201)
  } finally {
    onceSetSpy.mockRestore()
  }

  // Trigger a later quota-and-recovery cycle; committed alias for tempMemId must survive.
  const secondQuotaSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceeded', 'QuotaExceededError')
  })
  try {
    expect(
      (
        await fetch(base + `${org}/invitations`, {
          method: 'POST',
          headers: {
            ...token('community'),
            'Content-Type': 'application/json',
            'Idempotency-Key': 'alias-save-commit-k3',
          },
          body: JSON.stringify({
            invitations: [{ email: 'commit-alias-3@example.test', role: 'org_member' }],
          }),
        })
      ).status
    ).toBe(201)
  } finally {
    secondQuotaSpy.mockRestore()
  }

  expect(await get(`${org}/memberships/${tempMemId}`)).toMatchObject({
    id: canonical1.membership_id,
    invitation_id: canonical1.id,
  })
})

it('does not advance ETag on empty PATCH {} so subsequent conditional DELETE succeeds on recovery', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    const fbDetail = await fetch(base + `${org}/memberships/${target.id}`, {
      headers: token('community'),
    })
    const initialEtag = fbDetail.headers.get('ETag')!
    const noopPatch = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'PATCH',
      headers: {
        ...token('community'),
        'Content-Type': 'application/merge-patch+json',
        'If-Match': initialEtag,
      },
      body: JSON.stringify({}),
    })
    expect(noopPatch.status).toBe(200)
    expect(noopPatch.headers.get('ETag')).toBe(initialEtag)
    expect(
      (
        await fetch(base + `${org}/memberships/${target.id}`, {
          method: 'DELETE',
          headers: { ...token('community'), 'If-Match': noopPatch.headers.get('ETag')! },
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (await fetch(base + `${org}/memberships/${target.id}`, { headers: token('community') })).status
  ).toBe(404)
})

it('returns identical tombstone created_at across cold-outage DELETE and later retry as time advances', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  sessionStorage.clear()
  resetPeopleState()

  vi.useFakeTimers()
  try {
    const startMs = Date.UTC(2026, 11, 13, 15, 0, 0)
    vi.setSystemTime(startMs)
    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    let firstTombstone: Record<string, unknown>
    try {
      const firstDelete = await fetch(base + `${org}/memberships/${target.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
      expect(firstDelete.status).toBe(200)
      firstTombstone = (await firstDelete.json()) as Record<string, unknown>
    } finally {
      getSpy.mockRestore()
      setSpy.mockRestore()
    }

    vi.setSystemTime(startMs + 2000)
    const retryDelete = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'DELETE',
      headers: token('community'),
    })
    expect(retryDelete.status).toBe(200)
    expect(await retryDelete.json()).toEqual(firstTombstone)
  } finally {
    vi.useRealTimers()
  }
})

it('rejects post-recovery conditional DELETE with equal-version conflicting billing ETag as 412', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  const detail = await fetch(base + `${org}/memberships/${target.id}`, {
    headers: token('community'),
  })
  const initialEtag = detail.headers.get('ETag')!

  expect(
    (
      await fetch(base + `${org}/memberships/${target.id}`, {
        method: 'PATCH',
        headers: {
          ...token('community'),
          'Content-Type': 'application/merge-patch+json',
          'If-Match': initialEtag,
        },
        body: JSON.stringify({ role: 'org_admin' }),
      })
    ).status
  ).toBe(200)

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let staleBillingEtag: string
  try {
    const fbDetail = await fetch(base + `${org}/memberships/${target.id}`, {
      headers: token('community'),
    })
    const billingPatch = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'PATCH',
      headers: {
        ...token('community'),
        'Content-Type': 'application/merge-patch+json',
        'If-Match': fbDetail.headers.get('ETag')!,
      },
      body: JSON.stringify({ role: 'org_billing' }),
    })
    expect(billingPatch.status).toBe(200)
    staleBillingEtag = billingPatch.headers.get('ETag')!
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${target.id}`, {
        method: 'DELETE',
        headers: { ...token('community'), 'If-Match': staleBillingEtag },
      })
    ).status
  ).toBe(412)
  expect(await get(`${org}/memberships/${target.id}`)).toMatchObject({
    id: target.id,
    role: 'org_admin',
    state: 'active',
  })
})

it('preserves created_at and ETag across empty-storage outage read and recovered empty PATCH', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  sessionStorage.clear()
  resetPeopleState()

  vi.useFakeTimers()
  try {
    const startMs = Date.UTC(2026, 11, 13, 16, 0, 0)
    vi.setSystemTime(startMs)
    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    let initialDetail: { created_at: string }
    let initialEtag: string
    try {
      const fbRes = await fetch(base + `${org}/memberships/${target.id}`, {
        headers: token('community'),
      })
      initialEtag = fbRes.headers.get('ETag')!
      initialDetail = (await fbRes.json()) as { created_at: string }
    } finally {
      getSpy.mockRestore()
      setSpy.mockRestore()
    }

    vi.setSystemTime(startMs + 5000)
    const noopRes = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'PATCH',
      headers: {
        ...token('community'),
        'Content-Type': 'application/merge-patch+json',
        'If-Match': initialEtag,
      },
      body: JSON.stringify({}),
    })
    expect(noopRes.status).toBe(200)
    expect(noopRes.headers.get('ETag')).toBe(initialEtag)
    expect(((await noopRes.json()) as { created_at: string }).created_at).toBe(
      initialDetail.created_at
    )
  } finally {
    vi.useRealTimers()
  }
})

it('resolves removed legacy membership aliases across cold-outage retry and post-recovery DELETE', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const email = 'legacy-tombstone-retry@example.test'
  const createRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'legacy-tomb-key',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const createdInv = (await createRes.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: { id: string }[]
    invitations: { id: string; membership_id: string | null }[]
    versions: Record<string, number>
    replays: Record<
      string,
      {
        signature?: string
        response: {
          results: {
            outcome?: string
            invitation: { id?: string; membership_id: string | null } | null
          }[]
        }
      }
    >
  }
  snap.members = snap.members.filter((m) => m.id !== createdInv.membership_id)
  snap.invitations = snap.invitations.map((inv) =>
    inv.id === createdInv.id ? { ...inv, membership_id: null } : inv
  )
  snap.replays['invite:legacy-tomb-key']!.response.results[0]!.invitation!.membership_id = null
  const preservedSkippedInv = { id: createdInv.id, membership_id: null }
  snap.replays['invite:legacy-skipped-keep'] = {
    signature: 'sig',
    response: {
      results: [{ outcome: 'already_invited', invitation: preservedSkippedInv }],
    },
  }
  const directReconciled = reconcileLegacyInvitations(
    COMMUNITY_ORGANISATION_ID,
    snap as unknown as Parameters<typeof reconcileLegacyInvitations>[1]
  )
  expect(
    snap.replays['invite:legacy-tomb-key']!.response.results[0]!.invitation!.membership_id
  ).toBeNull()
  expect(directReconciled).not.toBe(snap)
  const reconciledInvMemId = (
    directReconciled.replays['invite:legacy-tomb-key']!.response as {
      results: { invitation: { membership_id: string | null } | null }[]
    }
  ).results[0]!.invitation!.membership_id
  expect(reconciledInvMemId).toBeTruthy()
  expect(
    (
      directReconciled.replays['invite:legacy-skipped-keep']!.response as {
        results: { invitation: { membership_id: string | null } | null }[]
      }
    ).results[0]!.invitation!.membership_id
  ).toBeNull()
  sessionStorage.setItem(storageKey, JSON.stringify(snap))

  resetPeopleState()
  const replayPost = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'legacy-tomb-key',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  expect((await replayPost.json()).results[0].invitation.membership_id).toBe(reconciledInvMemId)
  const migratedInvList = (await get(`${org}/invitations`)) as {
    data: { id: string; membership_id: string }[]
  }
  const migratedMemId = migratedInvList.data.find((inv) => inv.id === createdInv.id)!.membership_id
  expect(migratedMemId).toBe(reconciledInvMemId)
  const migratedDelete = await fetch(base + `${org}/memberships/${migratedMemId}`, {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(migratedDelete.status).toBe(200)
  const expectedTombstone = (await migratedDelete.json()) as Record<string, unknown>

  const clearedSnap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    replays: Record<
      string,
      { response: { results: { invitation: { membership_id: string | null } | null }[] } }
    >
  }
  clearedSnap.replays['invite:legacy-tomb-key']!.response.results[0]!.invitation!.membership_id =
    null
  expect(
    clearedSnap.replays['invite:legacy-tomb-key']!.response.results[0]!.invitation!.membership_id
  ).toBeNull()
  sessionStorage.setItem(storageKey, JSON.stringify(clearedSnap))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const outageRetry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'legacy-tomb-key',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    tempMemId = (await outageRetry.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  const retryViaTemp = await fetch(base + `${org}/memberships/${tempMemId}`, {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(retryViaTemp.status).toBe(200)
  expect(await retryViaTemp.json()).toEqual(expectedTombstone)
})

it('rejects post-recovery conditional DELETE when version and role match but state differs', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.setItem(
    storageKey,
    JSON.stringify({
      members: roster.data.map((m) =>
        m.id === target.id ? { ...m, role: 'org_member', state: 'active' } : m
      ),
      invitations: [],
      versions: { [target.id]: 2 },
      replays: {},
    })
  )
  resetPeopleState()
  const activeV2Detail = await fetch(base + `${org}/memberships/${target.id}`, {
    headers: token('community'),
  })
  const activeV2Etag = activeV2Detail.headers.get('ETag')!

  sessionStorage.setItem(
    storageKey,
    JSON.stringify({
      members: roster.data.map((m) =>
        m.id === target.id ? { ...m, role: 'org_member', state: 'suspended' } : m
      ),
      invitations: [],
      versions: { [target.id]: 2 },
      replays: {},
    })
  )
  resetPeopleState()

  expect(
    (
      await fetch(base + `${org}/memberships/${target.id}`, {
        method: 'DELETE',
        headers: { ...token('community'), 'If-Match': activeV2Etag },
      })
    ).status
  ).toBe(412)
  expect(await get(`${org}/memberships/${target.id}`)).toMatchObject({
    id: target.id,
    role: 'org_member',
    state: 'suspended',
  })
})

it('resolves email-reused removed legacy membership aliases across cold-outage retry DELETE', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const email = 'legacy-reused-tomb@example.test'
  const createRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'legacy-reused-tomb-key',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const createdInv = (await createRes.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  const reusedMemId = '88888888-9999-4aaa-8bbb-cccccccccccc'
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<{ id: string } & Record<string, unknown>>
    invitations: Array<{ id: string; membership_id: string | null }>
    replays: Record<
      string,
      { response: { results: { invitation: { membership_id: string | null } | null }[] } }
    >
  }
  snap.members = snap.members.map((m) =>
    m.id === createdInv.membership_id ? { ...m, id: reusedMemId, email } : m
  )
  snap.invitations = snap.invitations.map((inv) =>
    inv.id === createdInv.id ? { ...inv, membership_id: null } : inv
  )
  snap.replays['invite:legacy-reused-tomb-key']!.response.results[0]!.invitation!.membership_id =
    null
  const directReusedReconciled = reconcileLegacyInvitations(
    COMMUNITY_ORGANISATION_ID,
    snap as unknown as Parameters<typeof reconcileLegacyInvitations>[1]
  )
  expect(
    snap.replays['invite:legacy-reused-tomb-key']!.response.results[0]!.invitation!.membership_id
  ).toBeNull()
  expect(
    (
      directReusedReconciled.replays['invite:legacy-reused-tomb-key']!.response as {
        results: { invitation: { membership_id: string | null } | null }[]
      }
    ).results[0]!.invitation!.membership_id
  ).toBe(reusedMemId)
  sessionStorage.setItem(storageKey, JSON.stringify(snap))

  resetPeopleState()
  const reusedReplayPost = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'legacy-reused-tomb-key',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  expect((await reusedReplayPost.json()).results[0].invitation.membership_id).toBe(reusedMemId)
  const migratedInvList = (await get(`${org}/invitations`)) as {
    data: { id: string; membership_id: string }[]
  }
  const migratedMemId = migratedInvList.data.find((inv) => inv.id === createdInv.id)!.membership_id
  expect(migratedMemId).toBe(reusedMemId)
  const migratedDelete = await fetch(base + `${org}/memberships/${reusedMemId}`, {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(migratedDelete.status).toBe(200)
  const expectedTombstone = (await migratedDelete.json()) as Record<string, unknown>

  const clearedSnap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    replays: Record<
      string,
      { response: { results: { invitation: { membership_id: string | null } | null }[] } }
    >
  }
  clearedSnap.replays[
    'invite:legacy-reused-tomb-key'
  ]!.response.results[0]!.invitation!.membership_id = null
  expect(
    clearedSnap.replays['invite:legacy-reused-tomb-key']!.response.results[0]!.invitation!
      .membership_id
  ).toBeNull()
  sessionStorage.setItem(storageKey, JSON.stringify(clearedSnap))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const outageRetry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'legacy-reused-tomb-key',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    tempMemId = (await outageRetry.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  const retryViaTemp = await fetch(base + `${org}/memberships/${tempMemId}`, {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(retryViaTemp.status).toBe(200)
  expect(await retryViaTemp.json()).toEqual(expectedTombstone)
})

it('preserves seeded created_at after warm-cache outage DELETE when storage clears before recovery', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  sessionStorage.clear()
  resetPeopleState()

  vi.useFakeTimers()
  try {
    const startMs = Date.UTC(2026, 11, 13, 17, 0, 0)
    vi.setSystemTime(startMs)
    expect(
      (
        await fetch(base + `${org}/invitations`, {
          method: 'POST',
          headers: {
            ...token('community'),
            'Content-Type': 'application/json',
            'Idempotency-Key': 'warm-clear-created-at',
          },
          body: JSON.stringify({
            invitations: [{ email: 'warm-clear@example.test', role: 'org_member' }],
          }),
        })
      ).status
    ).toBe(201)
    resetPeopleState()
    await get(`${org}/memberships`)

    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    let firstTombstone: Record<string, unknown>
    try {
      const firstDelete = await fetch(base + `${org}/memberships/${target.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
      expect(firstDelete.status).toBe(200)
      firstTombstone = (await firstDelete.json()) as Record<string, unknown>
    } finally {
      getSpy.mockRestore()
    }

    sessionStorage.clear()
    vi.setSystemTime(startMs + 5000)
    const retryDelete = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'DELETE',
      headers: token('community'),
    })
    expect(retryDelete.status).toBe(200)
    expect(await retryDelete.json()).toEqual(firstTombstone)
  } finally {
    vi.useRealTimers()
  }
})

it('does not alias a revoked legacy receipt onto a newer pending invitation created under another key', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const email = 'revoked-legacy-noalias@example.test'
  const createOld = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'legacy-revoked-old',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const oldInv = (await createOld.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  expect(
    (
      await fetch(base + `/invitations/${oldInv.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const createNew = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'legacy-revoked-new',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const newInv = (await createNew.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const persisted = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    replays: Record<
      string,
      { response: { results: { invitation: { membership_id: string | null } | null }[] } }
    >
  }
  persisted.replays['invite:legacy-revoked-old']!.response.results[0]!.invitation!.membership_id =
    null
  sessionStorage.setItem(storageKey, JSON.stringify(persisted))
  expect(
    JSON.parse(sessionStorage.getItem(storageKey)!).replays['invite:legacy-revoked-old'].response
      .results[0].invitation.membership_id
  ).toBeNull()

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    const retryOld = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'legacy-revoked-old',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    const tempMemId = (await retryOld.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(await get(`${org}/memberships/${newInv.membership_id}`)).toMatchObject({
    id: newInv.membership_id,
    state: 'invited',
    invitation_id: newInv.id,
  })
})

it('preserves seeded created_at after populated-store warm outage GET when storage clears before noop PATCH', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; role: string }[]
  }
  const target = roster.data.find((m) => m.role !== 'org_owner')!
  sessionStorage.clear()
  resetPeopleState()

  vi.useFakeTimers()
  try {
    const startMs = Date.UTC(2026, 11, 13, 18, 0, 0)
    vi.setSystemTime(startMs)
    expect(
      (
        await fetch(base + `${org}/invitations`, {
          method: 'POST',
          headers: {
            ...token('community'),
            'Content-Type': 'application/json',
            'Idempotency-Key': 'pop-warm-noop',
          },
          body: JSON.stringify({
            invitations: [{ email: 'pop-warm@example.test', role: 'org_member' }],
          }),
        })
      ).status
    ).toBe(201)

    resetPeopleState()
    const warmRes = await fetch(base + `${org}/memberships/${target.id}`, {
      headers: token('community'),
    })
    const warmEtag = warmRes.headers.get('ETag')!
    const warmDetail = (await warmRes.json()) as { created_at: string }

    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    try {
      expect(
        (
          await fetch(base + `${org}/memberships/${target.id}`, {
            headers: token('community'),
          })
        ).status
      ).toBe(200)
    } finally {
      getSpy.mockRestore()
    }

    sessionStorage.clear()
    vi.setSystemTime(startMs + 5000)
    const recoveredPatch = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'PATCH',
      headers: {
        ...token('community'),
        'Content-Type': 'application/merge-patch+json',
        'If-Match': warmEtag,
      },
      body: JSON.stringify({}),
    })
    expect(recoveredPatch.status).toBe(200)
    expect(((await recoveredPatch.json()) as { created_at: string }).created_at).toBe(
      warmDetail.created_at
    )
  } finally {
    vi.useRealTimers()
  }
})

it('does not delete an active member whose ID collides with a revoked legacy invitation ID', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const roster = (await get(`${org}/memberships`)) as {
    data: { id: string; email: string; role: string }[]
  }
  const activeTarget = roster.data.find((m) => m.role !== 'org_owner')!
  const email = 'colliding-active-id@example.test'

  const createOld = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'active-id-collision-old',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const oldInv = (await createOld.json()).results[0].invitation as { id: string }
  expect(
    (
      await fetch(base + `/invitations/${oldInv.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const persisted = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    replays: Record<
      string,
      {
        response: {
          results: { invitation: { id: string; membership_id: string | null } | null }[]
        }
      }
    >
  }
  persisted.replays['invite:active-id-collision-old']!.response.results[0]!.invitation!.id =
    activeTarget.id
  persisted.replays[
    'invite:active-id-collision-old'
  ]!.response.results[0]!.invitation!.membership_id = null
  sessionStorage.setItem(storageKey, JSON.stringify(persisted))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'active-id-collision-old',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    const tempMemId = (await retry.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (await fetch(base + `${org}/memberships/${activeTarget.id}`, { headers: token('community') }))
      .status
  ).toBe(200)
})

it('does not map a revoked legacy receipt onto a removed tombstone claimed by another replay key', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const email = 'cross-key-tomb-iso@example.test'

  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'cross-key-iso-a',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const invA = (await createA.json()).results[0].invitation as { id: string }
  expect(
    (
      await fetch(base + `/invitations/${invA.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const createB = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'cross-key-iso-b',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const invB = (await createB.json()).results[0].invitation as { membership_id: string }
  expect(
    (
      await fetch(base + `${org}/memberships/${invB.membership_id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)

  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const persisted = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    replays: Record<
      string,
      { response: { results: { invitation: { membership_id: string | null } | null }[] } }
    >
  }
  persisted.replays['invite:cross-key-iso-a']!.response.results[0]!.invitation!.membership_id = null
  sessionStorage.setItem(storageKey, JSON.stringify(persisted))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemA: string
  try {
    const retryA = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'cross-key-iso-a',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    tempMemA = (await retryA.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemA}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemA}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
})

it('refreshes pendingBaseSeed from populated snapshot after an earlier empty store read', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  vi.useFakeTimers()
  try {
    const t0Ms = Date.UTC(2024, 10, 27, 0, 0, 0)
    const t1Ms = Date.UTC(2024, 10, 28, 0, 0, 0)
    const t2Ms = Date.UTC(2024, 11, 1, 0, 0, 0)
    const t0Iso = new Date(t0Ms).toISOString()
    vi.setSystemTime(t0Ms)
    const roster = (await get(`${org}/memberships`)) as {
      data: Array<{ id: string; role: string } & Record<string, unknown>>
    }
    const target = roster.data.find((m) => m.role !== 'org_owner')!
    const snapshotT0 = {
      members: roster.data.map((m) => ({ ...m, created_at: t0Iso })),
      invitations: [],
      versions: {},
      replays: {},
    }

    vi.setSystemTime(t1Ms)
    resetPeopleState()
    await get(`${org}/memberships`)

    const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
    sessionStorage.setItem(storageKey, JSON.stringify(snapshotT0))
    const warmDetail = (await get(`${org}/memberships/${target.id}`)) as { created_at: string }
    const warmEtag = (
      await fetch(base + `${org}/memberships/${target.id}`, { headers: token('community') })
    ).headers.get('ETag')!
    expect(warmDetail.created_at).toBe(new Date(t0Ms).toISOString())

    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    try {
      expect(
        (await fetch(base + `${org}/memberships/${target.id}`, { headers: token('community') }))
          .status
      ).toBe(200)
    } finally {
      getSpy.mockRestore()
    }

    sessionStorage.clear()
    vi.setSystemTime(t2Ms)
    const recoveredPatch = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'PATCH',
      headers: {
        ...token('community'),
        'Content-Type': 'application/merge-patch+json',
        'If-Match': warmEtag,
      },
      body: JSON.stringify({}),
    })
    expect(recoveredPatch.status).toBe(200)
    expect(((await recoveredPatch.json()) as { created_at: string }).created_at).toBe(
      new Date(t0Ms).toISOString()
    )
  } finally {
    vi.useRealTimers()
  }
})

it('preserves populated created_at and PATCH across write-only quota outage followed by clear', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  vi.useFakeTimers()
  try {
    const t0Ms = Date.UTC(2024, 10, 27, 0, 0, 0)
    const t2Ms = Date.UTC(2024, 11, 1, 0, 0, 0)
    const t0Iso = new Date(t0Ms).toISOString()
    vi.setSystemTime(t0Ms)
    const roster = (await get(`${org}/memberships`)) as {
      data: Array<{ id: string; role: string } & Record<string, unknown>>
    }
    const target = roster.data.find((m) => m.role !== 'org_owner')!
    const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
    sessionStorage.setItem(
      storageKey,
      JSON.stringify({
        members: roster.data.map((m) => ({ ...m, created_at: t0Iso })),
        invitations: [],
        versions: {},
        replays: {},
      })
    )
    resetPeopleState()

    vi.setSystemTime(t2Ms)
    const detailRes = await fetch(base + `${org}/memberships/${target.id}`, {
      headers: token('community'),
    })
    const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('QuotaExceeded', 'QuotaExceededError')
    })
    try {
      expect(
        (
          await fetch(base + `${org}/memberships/${target.id}`, {
            method: 'PATCH',
            headers: {
              ...token('community'),
              'Content-Type': 'application/merge-patch+json',
              'If-Match': detailRes.headers.get('ETag')!,
            },
            body: JSON.stringify({ state: 'suspended' }),
          })
        ).status
      ).toBe(200)
    } finally {
      setSpy.mockRestore()
    }

    sessionStorage.clear()
    expect(await get(`${org}/memberships/${target.id}`)).toMatchObject({
      id: target.id,
      state: 'suspended',
      created_at: new Date(t0Ms).toISOString(),
    })
  } finally {
    vi.useRealTimers()
  }
})

it('does not let a revoked legacy receipt claim another key explicitly owned removed tombstone on derived-id or invitation-id collision', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`

  for (const mode of ['derived', 'inv-id'] as const) {
    sessionStorage.clear()
    resetPeopleState()

    const firstRes = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': `legacy-key-a-${mode}`,
      },
      body: JSON.stringify({
        invitations: [{ email: `alpha-${mode}@example.test`, role: 'org_member' }],
      }),
    })
    const invA = (await firstRes.json()).results[0].invitation as {
      id: string
      membership_id: string
      email: string
    }
    expect(
      (
        await fetch(base + `/invitations/${invA.id}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(204)

    const derivedA = reconcileLegacyInvitations(COMMUNITY_ORGANISATION_ID, {
      members: [],
      invitations: [
        {
          id: invA.id,
          organisation_id: COMMUNITY_ORGANISATION_ID,
          membership_id: null,
          email: invA.email,
          role: 'org_member',
          state: 'pending',
          sent_count: 1,
          created_at: '2024-01-01T00:00:00.000Z',
          last_sent_at: '2024-01-01T00:00:00.000Z',
          expires_at: '2024-02-01T00:00:00.000Z',
        },
      ],
      versions: {},
      replays: {},
    }).invitations[0]!.membership_id!

    const secondRes = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': `legacy-key-b-${mode}`,
      },
      body: JSON.stringify({
        invitations: [{ email: `beta-${mode}@example.test`, role: 'org_member' }],
      }),
    })
    const invB = (await secondRes.json()).results[0].invitation as {
      id: string
      membership_id: string
    }
    expect(
      (
        await fetch(base + `${org}/memberships/${invB.membership_id}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)

    const collisionId = mode === 'derived' ? derivedA : invA.id
    const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
      members: { id: string }[]
      replays: Record<
        string,
        { response: { results: { invitation: { id: string; membership_id: string | null } }[] } }
      >
    }
    snap.replays[`invite:legacy-key-a-${mode}`]!.response.results[0]!.invitation.membership_id =
      null
    snap.members = snap.members.map((m) =>
      m.id === invB.membership_id ? { ...m, id: collisionId } : m
    )
    snap.replays[`invite:legacy-key-b-${mode}`]!.response.results[0]!.invitation.membership_id =
      collisionId
    sessionStorage.setItem(storageKey, JSON.stringify(snap))

    resetPeopleState()
    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    let tempMemId: string
    try {
      const outageRetry = await fetch(base + `${org}/invitations`, {
        method: 'POST',
        headers: {
          ...token('community'),
          'Content-Type': 'application/json',
          'Idempotency-Key': `legacy-key-a-${mode}`,
        },
        body: JSON.stringify({ invitations: [{ email: invA.email, role: 'org_member' }] }),
      })
      tempMemId = (await outageRetry.json()).results[0].invitation.membership_id as string
      expect(
        (
          await fetch(base + `${org}/memberships/${tempMemId}`, {
            method: 'DELETE',
            headers: token('community'),
          })
        ).status
      ).toBe(200)
    } finally {
      getSpy.mockRestore()
      setSpy.mockRestore()
    }

    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(404)
  }
})

it('does not let a revoked legacy receipt claim another null-link legacy receipt derived tombstone via email', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const email = 'shared-legacy-derived@example.test'
  sessionStorage.clear()
  resetPeopleState()

  const firstRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'legacy-derived-a',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const invA = (await firstRes.json()).results[0].invitation as {
    id: string
    membership_id: string
  }
  expect(
    (
      await fetch(base + `/invitations/${invA.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const secondRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'legacy-derived-b',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const invB = (await secondRes.json()).results[0].invitation as {
    id: string
    membership_id: string
  }
  const derivedB = reconcileLegacyInvitations(COMMUNITY_ORGANISATION_ID, {
    members: [],
    invitations: [
      {
        id: invB.id,
        organisation_id: COMMUNITY_ORGANISATION_ID,
        membership_id: null,
        email,
        role: 'org_member',
        state: 'pending',
        sent_count: 1,
        created_at: '2024-01-01T00:00:00.000Z',
        last_sent_at: '2024-01-01T00:00:00.000Z',
        expires_at: '2024-02-01T00:00:00.000Z',
      },
    ],
    versions: {},
    replays: {},
  }).invitations[0]!.membership_id!
  expect(
    (
      await fetch(base + `${org}/memberships/${invB.membership_id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)

  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: { id: string }[]
    replays: Record<
      string,
      { response: { results: { invitation: { id: string; membership_id: string | null } }[] } }
    >
  }
  snap.replays['invite:legacy-derived-a']!.response.results[0]!.invitation.membership_id = null
  snap.replays['invite:legacy-derived-b']!.response.results[0]!.invitation.membership_id = null
  snap.members = snap.members.map((m) => (m.id === invB.membership_id ? { ...m, id: derivedB } : m))
  sessionStorage.setItem(storageKey, JSON.stringify(snap))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const outageRetry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'legacy-derived-a',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    tempMemId = (await outageRetry.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
})

it('preserves queued PATCH and conditional DELETE across populated non-default snapshot followed by quota outage and storage clear', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`

  sessionStorage.clear()
  resetPeopleState()
  const roster = (await get(`${org}/memberships`)) as { data: { id: string; role: string }[] }
  const target = roster.data.find((m) => m.role === 'org_member')!
  const initDetail = await fetch(base + `${org}/memberships/${target.id}`, {
    headers: token('community'),
  })
  const promoRes = await fetch(base + `${org}/memberships/${target.id}`, {
    method: 'PATCH',
    headers: {
      ...token('community'),
      'Content-Type': 'application/merge-patch+json',
      'If-Match': initDetail.headers.get('ETag')!,
    },
    body: JSON.stringify({ role: 'org_admin' }),
  })
  expect(promoRes.status).toBe(200)
  const adminEtag = promoRes.headers.get('ETag')!

  const setSpyPatch = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceeded', 'QuotaExceededError')
  })
  try {
    expect(
      (
        await fetch(base + `${org}/memberships/${target.id}`, {
          method: 'PATCH',
          headers: {
            ...token('community'),
            'Content-Type': 'application/merge-patch+json',
            'If-Match': adminEtag,
          },
          body: JSON.stringify({ role: 'org_billing' }),
        })
      ).status
    ).toBe(200)
  } finally {
    setSpyPatch.mockRestore()
  }
  sessionStorage.clear()
  expect(await get(`${org}/memberships/${target.id}`)).toMatchObject({
    id: target.id,
    role: 'org_billing',
  })

  sessionStorage.clear()
  resetPeopleState()
  const detail2 = await fetch(base + `${org}/memberships/${target.id}`, {
    headers: token('community'),
  })
  const promo2 = await fetch(base + `${org}/memberships/${target.id}`, {
    method: 'PATCH',
    headers: {
      ...token('community'),
      'Content-Type': 'application/merge-patch+json',
      'If-Match': detail2.headers.get('ETag')!,
    },
    body: JSON.stringify({ role: 'org_admin' }),
  })
  expect(promo2.status).toBe(200)

  const setSpyDel = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('QuotaExceeded', 'QuotaExceededError')
  })
  try {
    expect(
      (
        await fetch(base + `${org}/memberships/${target.id}`, {
          method: 'DELETE',
          headers: {
            ...token('community'),
            'If-Match': promo2.headers.get('ETag')!,
          },
        })
      ).status
    ).toBe(200)
  } finally {
    setSpyDel.mockRestore()
  }
  sessionStorage.clear()
  expect(
    (await fetch(base + `${org}/memberships/${target.id}`, { headers: token('community') })).status
  ).toBe(404)
})

it('uses fresh clock timestamps on healthy storage clear after both journal recovery and ordinary initial write', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  vi.useFakeTimers({ toFake: ['Date'] })
  try {
    const jan1 = Date.UTC(2025, 0, 1, 0, 0, 0)
    const jan2 = Date.UTC(2025, 0, 2, 0, 0, 0)

    sessionStorage.clear()
    resetPeopleState()
    vi.setSystemTime(jan2)
    const baselineJan2 = ((await get(`${org}/memberships`)) as { data: { created_at: string }[] })
      .data[0]!.created_at

    sessionStorage.clear()
    resetPeopleState()
    vi.setSystemTime(jan1)
    const seededJan1 = (await get(`${org}/memberships`)) as {
      data: { created_at: string }[]
    }
    const baselineJan1 = seededJan1.data[0]!.created_at
    expect(baselineJan2).not.toBe(baselineJan1)
    const snapshotJan1 = {
      members: seededJan1.data,
      invitations: [],
      versions: {},
      replays: {},
    }

    sessionStorage.clear()
    resetPeopleState()
    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    try {
      expect(
        (
          await fetch(base + `${org}/invitations`, {
            method: 'POST',
            headers: {
              ...token('community'),
              'Content-Type': 'application/json',
              'Idempotency-Key': 'jan1-outage-recover',
            },
            body: JSON.stringify({
              invitations: [{ email: 'jan1-rec@example.test', role: 'org_member' }],
            }),
          })
        ).status
      ).toBe(201)
    } finally {
      getSpy.mockRestore()
    }

    sessionStorage.setItem(storageKey, JSON.stringify(snapshotJan1))
    expect(await get(`${org}/memberships/count?state=invited`)).toMatchObject({ count: 1 })

    sessionStorage.clear()
    vi.setSystemTime(jan2)
    const jan2RosterA = (await get(`${org}/memberships`)) as { data: { created_at: string }[] }
    expect(jan2RosterA.data[0]!.created_at).toBe(baselineJan2)

    sessionStorage.clear()
    resetPeopleState()
    vi.setSystemTime(jan1)
    expect(
      (
        await fetch(base + `${org}/invitations`, {
          method: 'POST',
          headers: {
            ...token('community'),
            'Content-Type': 'application/json',
            'Idempotency-Key': 'jan1-ordinary-write',
          },
          body: JSON.stringify({
            invitations: [{ email: 'jan1-ord@example.test', role: 'org_member' }],
          }),
        })
      ).status
    ).toBe(201)

    sessionStorage.clear()
    vi.setSystemTime(jan2)
    const jan2RosterB = (await get(`${org}/memberships`)) as { data: { created_at: string }[] }
    expect(jan2RosterB.data[0]!.created_at).toBe(baselineJan2)
  } finally {
    vi.useRealTimers()
  }
})

it('disambiguates legacy invitation derived membership_id when that UUID is occupied by an active member', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  const email = 'invited-collision@example.test'
  const seededPost = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'legacy-coll-key',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const createdInv = (await seededPost.json()).results[0].invitation as {
    id: string
    membership_id: string
  }
  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown> & { id: string }>
    invitations: Array<Record<string, unknown> & { id: string; membership_id: string | null }>
    versions: Record<string, number>
    replays: Record<
      string,
      {
        signature: string
        response: {
          results: {
            email: string
            outcome: string
            invitation: Record<string, unknown> & { id: string; membership_id: string | null }
          }[]
        }
      }
    >
  }
  const legacyInv = snap.invitations.find((inv) => inv.id === createdInv.id)!
  const derivedCollisionId = reconcileLegacyInvitations(COMMUNITY_ORGANISATION_ID, {
    members: [],
    invitations: [{ ...legacyInv, membership_id: null } as never],
    versions: {},
    replays: {},
  }).invitations[0]!.membership_id!

  const activeMember = {
    id: derivedCollisionId,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    person_id: 'person-unrelated-active',
    identity_id: 'identity-unrelated-active',
    email: 'unrelated-active@example.test',
    display_name: 'Unrelated Active',
    role: 'org_member' as const,
    state: 'active' as const,
    source: 'invitation' as const,
    account_kind: 'hosted' as const,
    mfa_enrolled: false,
    last_seen_at: null,
    created_at: '2024-01-01T00:00:00.000Z',
    updated_at: '2024-01-01T00:00:00.000Z',
  }
  snap.members = snap.members.filter((m) => m.id !== createdInv.membership_id)
  snap.members.push(activeMember)
  snap.invitations = snap.invitations.map((inv) =>
    inv.id === createdInv.id ? { ...inv, membership_id: null } : inv
  )
  snap.replays['invite:legacy-coll-key']!.response.results[0]!.invitation.membership_id = null

  const reconciled = reconcileLegacyInvitations(
    COMMUNITY_ORGANISATION_ID,
    snap as unknown as Parameters<typeof reconcileLegacyInvitations>[1]
  )
  expect(new Set(reconciled.members.map((m) => m.id)).size).toBe(reconciled.members.length)
  expect(reconciled.invitations[0]!.membership_id).not.toBe(derivedCollisionId)

  sessionStorage.setItem(storageKey, JSON.stringify(snap))
  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'legacy-coll-key',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  const del = await fetch(base + `${org}/memberships/${tempMemId}`, {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(del.status).toBe(200)
  expect(((await del.json()) as { id: string }).id).not.toBe(derivedCollisionId)
  expect(await get(`${org}/memberships/${derivedCollisionId}`)).toMatchObject({
    id: derivedCollisionId,
    state: 'active',
    email: 'unrelated-active@example.test',
  })
})

it('treats standalone resend receipts as claiming removed tombstones against revoked legacy email fallbacks', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const email = 'resend-claimed-tombstone@example.test'
  sessionStorage.clear()
  resetPeopleState()

  const firstRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'legacy-resend-a',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const invA = (await firstRes.json()).results[0].invitation as { id: string }
  expect(
    (
      await fetch(base + `/invitations/${invA.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const secondRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'legacy-resend-b',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const invB = (await secondRes.json()).results[0].invitation as {
    id: string
    membership_id: string
  }
  expect(
    (
      await fetch(base + `/invitations/${invB.id}/actions/resend`, {
        method: 'POST',
        headers: { ...token('community'), 'Idempotency-Key': 'resend-b-key' },
      })
    ).status
  ).toBe(200)
  expect(
    (
      await fetch(base + `${org}/memberships/${invB.membership_id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)

  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    replays: Record<
      string,
      { response: { results?: { invitation: { membership_id: string | null } }[] } }
    >
  }
  snap.replays['invite:legacy-resend-a']!.response.results![0]!.invitation.membership_id = null
  delete snap.replays['invite:legacy-resend-b']
  sessionStorage.setItem(storageKey, JSON.stringify(snap))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const outageRetry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'legacy-resend-a',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    tempMemId = (await outageRetry.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
})

it('retains committed temp aliases when a failed read precedes an empty-storage clear', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  const seededRes = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'alias-retain-key',
    },
    body: JSON.stringify({
      invitations: [{ email: 'alias-retain@example.test', role: 'org_member' }],
    }),
  })
  const canonicalInv = (await seededRes.json()).results[0].invitation as {
    id: string
    membership_id: string
  }
  const populatedSnap = sessionStorage.getItem(storageKey)!

  sessionStorage.clear()
  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const outageRetry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'alias-retain-key',
      },
      body: JSON.stringify({
        invitations: [{ email: 'alias-retain@example.test', role: 'org_member' }],
      }),
    })
    tempMemId = (await outageRetry.json()).results[0].invitation.membership_id as string
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  sessionStorage.setItem(storageKey, populatedSnap)
  expect(
    (await fetch(base + `${org}/memberships/${tempMemId}`, { headers: token('community') })).status
  ).toBe(200)

  const readFailSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    expect(
      (await fetch(base + `${org}/memberships/${tempMemId}`, { headers: token('community') }))
        .status
    ).toBe(200)
  } finally {
    readFailSpy.mockRestore()
  }

  sessionStorage.clear()
  expect(
    (await fetch(base + `${org}/memberships/${tempMemId}`, { headers: token('community') })).status
  ).toBe(200)
  expect(
    (
      await fetch(base + `${org}/memberships/${canonicalInv.membership_id}`, {
        headers: token('community'),
      })
    ).status
  ).toBe(200)
  expect((await get(`${org}/invitations`)).data).toMatchObject([{ id: canonicalInv.id }])
})

it('preserves persisted created_at when replaying queued DELETE after quota recovery failure and clear', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  vi.useFakeTimers({ toFake: ['Date'] })
  try {
    vi.setSystemTime(Date.UTC(2024, 0, 1, 0, 0, 0))
    sessionStorage.clear()
    resetPeopleState()
    const roster = (await get(`${org}/memberships`)) as {
      data: Array<{ id: string; role: string } & Record<string, unknown>>
    }
    const target = roster.data.find((m) => m.role !== 'org_owner')!
    const persistedCreatedAt = '2024-01-01T00:00:00.000Z'
    const snap2024 = {
      members: roster.data.map((m) =>
        m.id === target.id ? { ...m, created_at: persistedCreatedAt } : m
      ),
      invitations: [],
      versions: {},
      replays: {},
    }

    vi.setSystemTime(Date.UTC(2025, 0, 1, 0, 0, 0))
    sessionStorage.clear()
    resetPeopleState()
    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('QuotaExceeded', 'QuotaExceededError')
    })
    let coldCreatedAt: string
    try {
      const coldDel = await fetch(base + `${org}/memberships/${target.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
      expect(coldDel.status).toBe(200)
      coldCreatedAt = ((await coldDel.json()) as { created_at: string }).created_at
    } finally {
      getSpy.mockRestore()
      setSpy.mockRestore()
    }
    expect(coldCreatedAt).not.toBe(persistedCreatedAt)

    sessionStorage.setItem(storageKey, JSON.stringify(snap2024))
    const setSpy2 = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('QuotaExceeded', 'QuotaExceededError')
    })
    let recoveredQuotaCreatedAt: string
    try {
      const quotaDel = await fetch(base + `${org}/memberships/${target.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
      expect(quotaDel.status).toBe(200)
      recoveredQuotaCreatedAt = ((await quotaDel.json()) as { created_at: string }).created_at
    } finally {
      setSpy2.mockRestore()
    }
    expect(recoveredQuotaCreatedAt).toBe(persistedCreatedAt)

    sessionStorage.clear()
    const finalDel = await fetch(base + `${org}/memberships/${target.id}`, {
      method: 'DELETE',
      headers: token('community'),
    })
    expect(finalDel.status).toBe(200)
    expect(((await finalDel.json()) as { created_at: string }).created_at).toBe(persistedCreatedAt)

    const persistedAfter = JSON.parse(sessionStorage.getItem(storageKey)!) as {
      members: { id: string; created_at: string; state: string }[]
    }
    expect(persistedAfter.members.find((m) => m.id === target.id)).toMatchObject({
      state: 'removed',
      created_at: persistedCreatedAt,
    })
  } finally {
    vi.useRealTimers()
  }
})

it('does not assign an already-claimed invited membership to an unlinked legacy pending invitation sharing its id', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  const createB = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'claim-share-b',
    },
    body: JSON.stringify({
      invitations: [{ email: 'beta-claim@example.test', role: 'org_member' }],
    }),
  })
  const invB = (await createB.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown>>
    invitations: Array<Record<string, unknown>>
    versions: Record<string, number>
    replays: Record<string, unknown>
  }
  const legacyInvA = {
    id: invB.membership_id,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    membership_id: null,
    email: 'alpha-claim@example.test',
    role: 'org_member',
    state: 'pending',
    sent_count: 1,
    created_at: '2024-01-01T00:00:00.000Z',
    last_sent_at: '2024-01-01T00:00:00.000Z',
    expires_at: '2024-02-01T00:00:00.000Z',
  }
  snap.invitations.unshift(legacyInvA)

  const reconciled = reconcileLegacyInvitations(
    COMMUNITY_ORGANISATION_ID,
    snap as unknown as Parameters<typeof reconcileLegacyInvitations>[1]
  )
  const recA = reconciled.invitations.find((inv) => inv.id === invB.membership_id)!
  const recB = reconciled.invitations.find((inv) => inv.id === invB.id)!
  expect(recA.membership_id).toBeTruthy()
  expect(recA.membership_id).not.toBe(invB.membership_id)
  expect(recB.membership_id).toBe(invB.membership_id)

  sessionStorage.setItem(storageKey, JSON.stringify(snap))
  resetPeopleState()
  expect(
    (
      await fetch(base + `${org}/memberships/${recA.membership_id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)
  expect((await get(`${org}/invitations`)).data).toMatchObject([
    { id: invB.id, membership_id: invB.membership_id },
  ])
})

it('does not let an old standalone resend receipt alias onto a membership derived for a later pending invitation', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'resend-old-a',
    },
    body: JSON.stringify({
      invitations: [{ email: 'alpha-old@example.test', role: 'org_member' }],
    }),
  })
  const invA = (await createA.json()).results[0].invitation as { id: string }
  expect(
    (
      await fetch(base + `/invitations/${invA.id}/actions/resend`, {
        method: 'POST',
        headers: { ...token('community'), 'Idempotency-Key': 'resend-old-key' },
      })
    ).status
  ).toBe(200)
  expect(
    (
      await fetch(base + `/invitations/${invA.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const laterBId = '11111111-1111-4111-8111-111111111199'
  const laterB = {
    id: laterBId,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    membership_id: null as string | null,
    email: 'later-b@example.test',
    role: 'org_member' as const,
    state: 'pending' as const,
    sent_count: 1,
    created_at: '2024-02-01T00:00:00.000Z',
    last_sent_at: '2024-02-01T00:00:00.000Z',
    expires_at: '2024-03-01T00:00:00.000Z',
  }
  const derivedB = reconcileLegacyInvitations(COMMUNITY_ORGANISATION_ID, {
    members: [],
    invitations: [laterB as never],
    versions: {},
    replays: {},
  }).invitations[0]!.membership_id!

  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    invitations: Array<Record<string, unknown>>
    replays: Record<
      string,
      {
        response: {
          results?: { invitation: { membership_id: string | null } }[]
          membership_id?: string | null
        }
      }
    >
  }
  snap.replays['invite:resend-old-a']!.response.results![0]!.invitation.membership_id = null
  snap.replays[`resend:${invA.id}:resend-old-key`]!.response.membership_id = derivedB
  snap.invitations.push(laterB)
  sessionStorage.setItem(storageKey, JSON.stringify(snap))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'resend-old-a',
      },
      body: JSON.stringify({
        invitations: [{ email: 'alpha-old@example.test', role: 'org_member' }],
      }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
  expect((await get(`${org}/invitations`)).data).toMatchObject([{ id: laterBId }])
})

it('does not let a revoked legacy receipt claim another key ordinary-UUID removed tombstone by email when both creation links are null', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const email = 'ambig-same-email@example.test'
  sessionStorage.clear()
  resetPeopleState()

  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'ambig-a',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const invA = (await createA.json()).results[0].invitation as { id: string }
  expect(
    (
      await fetch(base + `/invitations/${invA.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const createB = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'ambig-b',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const invB = (await createB.json()).results[0].invitation as { membership_id: string }
  expect(
    (
      await fetch(base + `${org}/memberships/${invB.membership_id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)

  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    replays: Record<
      string,
      { response: { results: { invitation: { membership_id: string | null } }[] } }
    >
  }
  snap.replays['invite:ambig-a']!.response.results[0]!.invitation.membership_id = null
  snap.replays['invite:ambig-b']!.response.results[0]!.invitation.membership_id = null
  sessionStorage.setItem(storageKey, JSON.stringify(snap))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'ambig-a',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
})

it('backfills standalone resend receipts during reconciliation and resolves recovery solely via a standalone resend receipt', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const email = 'sole-resend@example.test'
  sessionStorage.clear()
  resetPeopleState()

  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'sole-a',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const invA = (await createA.json()).results[0].invitation as {
    id: string
    membership_id: string
  }
  expect(
    (
      await fetch(base + `/invitations/${invA.id}/actions/resend`, {
        method: 'POST',
        headers: { ...token('community'), 'Idempotency-Key': 'resend-sole-a' },
      })
    ).status
  ).toBe(200)

  const preTombstoneSnap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    replays: Record<string, { response: { membership_id?: string | null } }>
  }
  const resendKey = `resend:${invA.id}:resend-sole-a`
  preTombstoneSnap.replays[resendKey]!.response.membership_id = null
  const backfilled = reconcileLegacyInvitations(
    COMMUNITY_ORGANISATION_ID,
    preTombstoneSnap as unknown as Parameters<typeof reconcileLegacyInvitations>[1]
  )
  expect(preTombstoneSnap.replays[resendKey]!.response.membership_id).toBeNull()
  expect(
    (backfilled.replays[resendKey]!.response as { membership_id: string | null }).membership_id
  ).toBe(invA.membership_id)

  expect(
    (
      await fetch(base + `${org}/memberships/${invA.membership_id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)
  const createB = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'sole-b',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const invB = (await createB.json()).results[0].invitation as { id: string }
  expect(
    (
      await fetch(base + `/invitations/${invB.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    replays: Record<
      string,
      { response: { results?: { invitation: { membership_id: string | null } }[] } }
    >
  }
  snap.replays['invite:sole-a']!.response.results![0]!.invitation.membership_id = null
  sessionStorage.setItem(storageKey, JSON.stringify(snap))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'sole-a',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  const del = await fetch(base + `${org}/memberships/${tempMemId}`, {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(del.status).toBe(200)
  expect(((await del.json()) as { id: string }).id).toBe(invA.membership_id)
})

it('does not let synthesized legacy membership IDs consume another pending invitation explicit reservation', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  const invA = {
    id: '22222222-2222-4222-8222-222222222201',
    organisation_id: COMMUNITY_ORGANISATION_ID,
    membership_id: null as string | null,
    email: 'legacy-first-a@example.test',
    role: 'org_member' as const,
    state: 'pending' as const,
    sent_count: 1,
    created_at: '2024-01-01T00:00:00.000Z',
    last_sent_at: '2024-01-01T00:00:00.000Z',
    expires_at: '2024-02-01T00:00:00.000Z',
  }
  const derivedA = reconcileLegacyInvitations(COMMUNITY_ORGANISATION_ID, {
    members: [],
    invitations: [invA as never],
    versions: {},
    replays: {},
  }).invitations[0]!.membership_id!

  const invB = {
    id: '22222222-2222-4222-8222-222222222202',
    organisation_id: COMMUNITY_ORGANISATION_ID,
    membership_id: derivedA,
    email: 'legacy-second-b@example.test',
    role: 'org_member' as const,
    state: 'pending' as const,
    sent_count: 1,
    created_at: '2024-01-02T00:00:00.000Z',
    last_sent_at: '2024-01-02T00:00:00.000Z',
    expires_at: '2024-02-02T00:00:00.000Z',
  }
  const snap = {
    members: [],
    invitations: [invA, invB],
    versions: {},
    replays: {},
  }
  const reconciled = reconcileLegacyInvitations(
    COMMUNITY_ORGANISATION_ID,
    snap as unknown as Parameters<typeof reconcileLegacyInvitations>[1]
  )
  const recA = reconciled.invitations.find((inv) => inv.id === invA.id)!
  const recB = reconciled.invitations.find((inv) => inv.id === invB.id)!
  expect(recA.membership_id).toBeTruthy()
  expect(recA.membership_id).not.toBe(derivedA)
  expect(recB.membership_id).toBe(derivedA)

  sessionStorage.setItem(storageKey, JSON.stringify(snap))
  resetPeopleState()
  expect(
    (
      await fetch(base + `${org}/memberships/${recA.membership_id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)
  expect((await get(`${org}/invitations`)).data).toMatchObject([
    { id: invB.id, membership_id: derivedA },
  ])
})

it('refuses standalone resend alias commitment when target membership is absent or person-owned', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  // Part 1: Target membership is absent at recovery time, then B arrives later with that derived ID.
  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'absent-resend-a',
    },
    body: JSON.stringify({ invitations: [{ email: 'absent-a@example.test', role: 'org_member' }] }),
  })
  const invA = (await createA.json()).results[0].invitation as {
    id: string
    membership_id: string
  }
  expect(
    (
      await fetch(base + `/invitations/${invA.id}/actions/resend`, {
        method: 'POST',
        headers: { ...token('community'), 'Idempotency-Key': 'absent-resend-key' },
      })
    ).status
  ).toBe(200)
  expect(
    (
      await fetch(base + `/invitations/${invA.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const laterB = {
    id: '33333333-3333-4333-8333-333333333301',
    organisation_id: COMMUNITY_ORGANISATION_ID,
    membership_id: null as string | null,
    email: 'arrives-later-b@example.test',
    role: 'org_member' as const,
    state: 'pending' as const,
    sent_count: 1,
    created_at: '2024-02-01T00:00:00.000Z',
    last_sent_at: '2024-02-01T00:00:00.000Z',
    expires_at: '2024-03-01T00:00:00.000Z',
  }
  const derivedB = reconcileLegacyInvitations(COMMUNITY_ORGANISATION_ID, {
    members: [],
    invitations: [laterB as never],
    versions: {},
    replays: {},
  }).invitations[0]!.membership_id!

  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    invitations: Array<Record<string, unknown>>
    members: Array<{ id: string } & Record<string, unknown>>
    replays: Record<
      string,
      {
        response: {
          results?: { invitation: { membership_id: string | null } }[]
          membership_id?: string | null
        }
      }
    >
  }
  snap.replays['invite:absent-resend-a']!.response.results![0]!.invitation.membership_id = null
  snap.replays[`resend:${invA.id}:absent-resend-key`]!.response.membership_id = derivedB
  sessionStorage.setItem(storageKey, JSON.stringify(snap))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'absent-resend-a',
      },
      body: JSON.stringify({
        invitations: [{ email: 'absent-a@example.test', role: 'org_member' }],
      }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)

  const nextSnap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    invitations: Array<Record<string, unknown>>
  }
  nextSnap.invitations.push(laterB)
  sessionStorage.setItem(storageKey, JSON.stringify(nextSnap))

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
  expect((await get(`${org}/invitations`)).data).toMatchObject([{ id: laterB.id }])

  // Part 2: Standalone resend target is owned by an active real person.
  sessionStorage.clear()
  resetPeopleState()
  const roster = (await get(`${org}/memberships`)) as { data: { id: string }[] }
  const activePersonMemId = roster.data[0]!.id
  const createP = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'person-resend-p',
    },
    body: JSON.stringify({ invitations: [{ email: 'person-p@example.test', role: 'org_member' }] }),
  })
  const invP = (await createP.json()).results[0].invitation as { id: string }
  expect(
    (
      await fetch(base + `/invitations/${invP.id}/actions/resend`, {
        method: 'POST',
        headers: { ...token('community'), 'Idempotency-Key': 'person-resend-key' },
      })
    ).status
  ).toBe(200)
  expect(
    (
      await fetch(base + `/invitations/${invP.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const snapP = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    replays: Record<
      string,
      {
        response: {
          results?: { invitation: { membership_id: string | null } }[]
          membership_id?: string | null
        }
      }
    >
  }
  snapP.replays['invite:person-resend-p']!.response.results![0]!.invitation.membership_id = null
  snapP.replays[`resend:${invP.id}:person-resend-key`]!.response.membership_id = activePersonMemId
  sessionStorage.setItem(storageKey, JSON.stringify(snapP))

  resetPeopleState()
  const getSpy2 = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy2 = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemIdP: string
  try {
    const retryP = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'person-resend-p',
      },
      body: JSON.stringify({
        invitations: [{ email: 'person-p@example.test', role: 'org_member' }],
      }),
    })
    tempMemIdP = (await retryP.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemIdP}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy2.mockRestore()
    setSpy2.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemIdP}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
  expect(await get(`${org}/memberships/${activePersonMemId}`)).toMatchObject({
    id: activePersonMemId,
    state: 'active',
  })

  // Part 3: Standalone resend target is a removed tombstone owned by a real person (person_id !== null).
  sessionStorage.clear()
  resetPeopleState()
  const roster3 = (await get(`${org}/memberships`)) as { data: { id: string; role: string }[] }
  const removedPersonMemId = roster3.data.find((m) => m.role !== 'org_owner')!.id
  expect(
    (
      await fetch(base + `${org}/memberships/${removedPersonMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)
  const createRP = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'removed-person-resend',
    },
    body: JSON.stringify({
      invitations: [{ email: 'removed-person-rp@example.test', role: 'org_member' }],
    }),
  })
  const invRP = (await createRP.json()).results[0].invitation as { id: string }
  expect(
    (
      await fetch(base + `/invitations/${invRP.id}/actions/resend`, {
        method: 'POST',
        headers: { ...token('community'), 'Idempotency-Key': 'removed-person-resend-key' },
      })
    ).status
  ).toBe(200)
  expect(
    (
      await fetch(base + `/invitations/${invRP.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const snapRP = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    replays: Record<
      string,
      {
        response: {
          results?: { invitation: { membership_id: string | null } }[]
          membership_id?: string | null
        }
      }
    >
  }
  snapRP.replays['invite:removed-person-resend']!.response.results![0]!.invitation.membership_id =
    null
  snapRP.replays[`resend:${invRP.id}:removed-person-resend-key`]!.response.membership_id =
    removedPersonMemId
  sessionStorage.setItem(storageKey, JSON.stringify(snapRP))

  resetPeopleState()
  const getSpy3 = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy3 = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemIdRP: string
  try {
    const retryRP = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'removed-person-resend',
      },
      body: JSON.stringify({
        invitations: [{ email: 'removed-person-rp@example.test', role: 'org_member' }],
      }),
    })
    tempMemIdRP = (await retryRP.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemIdRP}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy3.mockRestore()
    setSpy3.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemIdRP}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
})

it('refuses ambiguous email fallback when two removed personless memberships share the same email', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const sharedEmail = 'ambiguous-two-tombstones@example.test'
  sessionStorage.clear()
  resetPeopleState()

  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'two-tomb-a',
    },
    body: JSON.stringify({ invitations: [{ email: sharedEmail, role: 'org_member' }] }),
  })
  const invA = (await createA.json()).results[0].invitation as {
    id: string
    membership_id: string
  }
  expect(
    (
      await fetch(base + `${org}/memberships/${invA.membership_id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)

  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<{ id: string } & Record<string, unknown>>
    replays: Record<
      string,
      { response: { results: { invitation: { membership_id: string | null } }[] } }
    >
  }
  const actualTomb = structuredClone(snap.members.find((m) => m.id === invA.membership_id)!)
  const unrelatedTomb = {
    ...structuredClone(actualTomb),
    id: '44444444-4444-4444-8444-444444444401',
  }
  snap.members = snap.members.filter((m) => m.id !== invA.membership_id)
  snap.members.push(unrelatedTomb, actualTomb)
  snap.replays['invite:two-tomb-a']!.response.results[0]!.invitation.membership_id = null
  sessionStorage.setItem(storageKey, JSON.stringify(snap))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'two-tomb-a',
      },
      body: JSON.stringify({ invitations: [{ email: sharedEmail, role: 'org_member' }] }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
})

it('prefers exact email match over invitation-id collision when reconciling two unlinked pending invitations', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  const invAId = '55555555-5555-4555-8555-555555555501'
  const invBId = '55555555-5555-4555-8555-555555555502'
  const rowAId = '55555555-5555-4555-8555-555555555511'
  const rowBId = invAId

  const makeInvitedMember = (id: string, email: string) => ({
    id,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    person_id: null,
    identity_id: null,
    email,
    display_name: null,
    role: 'org_member' as const,
    state: 'invited' as const,
    source: 'invitation' as const,
    account_kind: 'hosted' as const,
    mfa_enrolled: false,
    last_seen_at: null,
    created_at: '2024-01-01T00:00:00.000Z',
    updated_at: '2024-01-01T00:00:00.000Z',
  })
  const makeUnlinkedInv = (id: string, email: string) => ({
    id,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    membership_id: null as string | null,
    email,
    role: 'org_member' as const,
    state: 'pending' as const,
    sent_count: 1,
    created_at: '2024-01-01T00:00:00.000Z',
    last_sent_at: '2024-01-01T00:00:00.000Z',
    expires_at: '2024-02-01T00:00:00.000Z',
  })

  const snap = {
    members: [
      makeInvitedMember(rowBId, 'beta-email-first@example.test'),
      makeInvitedMember(rowAId, 'alpha-email-first@example.test'),
    ],
    invitations: [
      makeUnlinkedInv(invAId, 'alpha-email-first@example.test'),
      makeUnlinkedInv(invBId, 'beta-email-first@example.test'),
    ],
    versions: {},
    replays: {},
  }
  const reconciled = reconcileLegacyInvitations(
    COMMUNITY_ORGANISATION_ID,
    snap as unknown as Parameters<typeof reconcileLegacyInvitations>[1]
  )
  expect(reconciled.members).toHaveLength(2)
  expect(reconciled.invitations.find((inv) => inv.id === invAId)!.membership_id).toBe(rowAId)
  expect(reconciled.invitations.find((inv) => inv.id === invBId)!.membership_id).toBe(rowBId)

  sessionStorage.setItem(storageKey, JSON.stringify(snap))
  resetPeopleState()
  expect(
    (
      await fetch(base + `${org}/memberships/${rowAId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)
  expect(await get(`${org}/memberships/${rowBId}`)).toMatchObject({
    id: rowBId,
    email: 'beta-email-first@example.test',
    state: 'invited',
  })
  expect((await get(`${org}/invitations`)).data).toMatchObject([
    { id: invBId, membership_id: rowBId },
  ])

  const competingEmptyEmailSnap = {
    members: [
      { ...makeInvitedMember(invAId, 'placeholder@example.test'), email: null },
      makeInvitedMember(rowAId, 'alpha-email-first@example.test'),
    ],
    invitations: [makeUnlinkedInv(invAId, 'alpha-email-first@example.test')],
    versions: {},
    replays: {},
  }
  const competingReconciled = reconcileLegacyInvitations(
    COMMUNITY_ORGANISATION_ID,
    competingEmptyEmailSnap as unknown as Parameters<typeof reconcileLegacyInvitations>[1]
  )
  expect(competingReconciled.invitations[0]!.membership_id).toBe(rowAId)
})

it('does not fall through to an unrelated same-email tombstone when an explicit standalone resend link is absent', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  const email = 'explicit-resend-blocks-email-fallback@example.test'
  sessionStorage.clear()
  resetPeopleState()

  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'explicit-resend-x',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const invA = (await createA.json()).results[0].invitation as {
    id: string
    membership_id: string
  }
  expect(
    (
      await fetch(base + `/invitations/${invA.id}/actions/resend`, {
        method: 'POST',
        headers: { ...token('community'), 'Idempotency-Key': 'explicit-resend-x-key' },
      })
    ).status
  ).toBe(200)
  expect(
    (
      await fetch(base + `/invitations/${invA.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown>>
    replays: Record<
      string,
      {
        response: {
          results?: { invitation: { membership_id: string | null } }[]
          membership_id?: string | null
        }
      }
    >
  }
  const absentX = '66666666-6666-4666-8666-666666666601'
  const unrelatedY = '66666666-6666-4666-8666-666666666602'
  snap.replays['invite:explicit-resend-x']!.response.results![0]!.invitation.membership_id = null
  snap.replays[`resend:${invA.id}:explicit-resend-x-key`]!.response.membership_id = absentX
  snap.members.push({
    id: unrelatedY,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    person_id: null,
    identity_id: null,
    email,
    display_name: null,
    role: 'org_admin',
    state: 'removed',
    source: 'invitation',
    account_kind: 'hosted',
    mfa_enrolled: false,
    last_seen_at: null,
    created_at: '2023-06-01T00:00:00.000Z',
    updated_at: '2023-06-02T00:00:00.000Z',
  })
  sessionStorage.setItem(storageKey, JSON.stringify(snap))

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'explicit-resend-x',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
})

it('blocks each heuristic fallback individually when a matching standalone resend receipt has null or omitted membership_id', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`

  for (const mode of ['null', 'omitted'] as const) {
    for (const tombstoneKind of ['email', 'derived', 'invId'] as const) {
      const email = `null-resend-${mode}-${tombstoneKind}@example.test`
      sessionStorage.clear()
      resetPeopleState()

      const createA = await fetch(base + `${org}/invitations`, {
        method: 'POST',
        headers: {
          ...token('community'),
          'Content-Type': 'application/json',
          'Idempotency-Key': `null-resend-${mode}-${tombstoneKind}`,
        },
        body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
      })
      const invA = (await createA.json()).results[0].invitation as { id: string }
      const resendKey = `resend:${invA.id}:null-resend-key-${mode}-${tombstoneKind}`
      expect(
        (
          await fetch(base + `/invitations/${invA.id}/actions/resend`, {
            method: 'POST',
            headers: {
              ...token('community'),
              'Idempotency-Key': `null-resend-key-${mode}-${tombstoneKind}`,
            },
          })
        ).status
      ).toBe(200)
      expect(
        (
          await fetch(base + `/invitations/${invA.id}`, {
            method: 'DELETE',
            headers: token('community'),
          })
        ).status
      ).toBe(204)

      const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
        members: Array<Record<string, unknown>>
        replays: Record<
          string,
          {
            response: {
              results?: { invitation: { membership_id: string | null } }[]
              membership_id?: string | null
            }
          }
        >
      }
      snap.replays[
        `invite:null-resend-${mode}-${tombstoneKind}`
      ]!.response.results![0]!.invitation.membership_id = null
      const resendReceipt = snap.replays[resendKey]!.response
      if (mode === 'null') resendReceipt.membership_id = null
      else delete resendReceipt.membership_id
      const derivedA = reconcileLegacyInvitations(COMMUNITY_ORGANISATION_ID, {
        members: [],
        invitations: [
          {
            id: invA.id,
            organisation_id: COMMUNITY_ORGANISATION_ID,
            membership_id: null,
            email,
            role: 'org_member',
            state: 'pending',
            sent_count: 1,
            created_at: '2023-06-01T00:00:00.000Z',
            last_sent_at: '2023-06-01T00:00:00.000Z',
            expires_at: '2023-07-01T00:00:00.000Z',
          },
        ],
        versions: {},
        replays: {},
      }).invitations[0]!.membership_id!
      const baseTomb = {
        organisation_id: COMMUNITY_ORGANISATION_ID,
        person_id: null,
        identity_id: null,
        display_name: null,
        role: 'org_member',
        state: 'removed',
        source: 'invitation',
        account_kind: 'hosted',
        mfa_enrolled: false,
        last_seen_at: null,
        created_at: '2023-06-01T00:00:00.000Z',
        updated_at: '2023-06-02T00:00:00.000Z',
      }
      const singleTombstone =
        tombstoneKind === 'email'
          ? {
              ...baseTomb,
              id: `77777777-7777-4777-8777-77777777770${mode === 'null' ? '1' : '2'}`,
              email,
            }
          : tombstoneKind === 'derived'
            ? { ...baseTomb, id: derivedA, email: `other-derived-${mode}@example.test` }
            : { ...baseTomb, id: invA.id, email: `other-invid-${mode}@example.test` }
      snap.members.push(singleTombstone)

      for (const keepResendReceipt of [true, false]) {
        const variantSnap = structuredClone(snap)
        if (!keepResendReceipt) delete variantSnap.replays[resendKey]
        sessionStorage.setItem(storageKey, JSON.stringify(variantSnap))
        resetPeopleState()

        const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
          throw new DOMException('Blocked', 'SecurityError')
        })
        const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
          throw new DOMException('Blocked', 'SecurityError')
        })
        let tempMemId: string
        try {
          const retry = await fetch(base + `${org}/invitations`, {
            method: 'POST',
            headers: {
              ...token('community'),
              'Content-Type': 'application/json',
              'Idempotency-Key': `null-resend-${mode}-${tombstoneKind}`,
            },
            body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
          })
          tempMemId = (await retry.json()).results[0].invitation.membership_id as string
          expect(
            (
              await fetch(base + `${org}/memberships/${tempMemId}`, {
                method: 'DELETE',
                headers: token('community'),
              })
            ).status
          ).toBe(200)
        } finally {
          getSpy.mockRestore()
          setSpy.mockRestore()
        }

        const postDelete = await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
        expect(postDelete.status).toBe(keepResendReceipt ? 404 : 200)
      }
    }
  }
})

it('preserves pre-reconciliation implicit derived and invitation-id claims when checking standalone resend targets after collision-suffixed migration', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`

  for (const targetKind of ['derived', 'invitationId'] as const) {
    sessionStorage.clear()
    resetPeopleState()

    const createA = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': `pre-rec-claim-a-${targetKind}`,
      },
      body: JSON.stringify({
        invitations: [{ email: `pre-rec-a-${targetKind}@example.test`, role: 'org_member' }],
      }),
    })
    const invA = (await createA.json()).results[0].invitation as { id: string }
    expect(
      (
        await fetch(base + `/invitations/${invA.id}/actions/resend`, {
          method: 'POST',
          headers: {
            ...token('community'),
            'Idempotency-Key': `pre-rec-resend-a-${targetKind}`,
          },
        })
      ).status
    ).toBe(200)
    expect(
      (
        await fetch(base + `/invitations/${invA.id}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(204)

    const unlinkedB = {
      id:
        targetKind === 'derived'
          ? '88888888-8888-4888-8888-888888888801'
          : '88888888-8888-4888-8888-888888888802',
      organisation_id: COMMUNITY_ORGANISATION_ID,
      membership_id: null as string | null,
      email: `pre-rec-b-${targetKind}@example.test`,
      role: 'org_member' as const,
      state: 'pending' as const,
      sent_count: 1,
      created_at: '2024-02-01T00:00:00.000Z',
      last_sent_at: '2024-02-01T00:00:00.000Z',
      expires_at: '2024-03-01T00:00:00.000Z',
    }
    const originalDerivedB = reconcileLegacyInvitations(COMMUNITY_ORGANISATION_ID, {
      members: [],
      invitations: [unlinkedB as never],
      versions: {},
      replays: {},
    }).invitations[0]!.membership_id!

    const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
      members: Array<Record<string, unknown>>
      invitations: Array<Record<string, unknown>>
      replays: Record<
        string,
        {
          response: {
            results?: { invitation: { membership_id: string | null } }[]
            membership_id?: string | null
          }
        }
      >
    }
    snap.replays[
      `invite:pre-rec-claim-a-${targetKind}`
    ]!.response.results![0]!.invitation.membership_id = null
    snap.replays[`resend:${invA.id}:pre-rec-resend-a-${targetKind}`]!.response.membership_id =
      targetKind === 'derived' ? originalDerivedB : unlinkedB.id
    const baseTomb = {
      organisation_id: COMMUNITY_ORGANISATION_ID,
      person_id: null,
      identity_id: null,
      display_name: null,
      role: 'org_member',
      state: 'removed',
      source: 'invitation',
      account_kind: 'hosted',
      mfa_enrolled: false,
      last_seen_at: null,
      created_at: '2023-05-01T00:00:00.000Z',
      updated_at: '2023-05-02T00:00:00.000Z',
    }
    snap.members.push({
      ...baseTomb,
      id: originalDerivedB,
      email: 'occupied-derived-tomb@example.test',
    })
    if (targetKind === 'invitationId') {
      snap.members.push({
        ...baseTomb,
        id: unlinkedB.id,
        email: 'occupied-invid-tomb@example.test',
      })
    }
    snap.invitations.push(unlinkedB)
    const initialSnapRaw = JSON.stringify(snap)

    for (const persistResendBeforeOutage of [false, true]) {
      sessionStorage.setItem(storageKey, initialSnapRaw)
      resetPeopleState()
      if (persistResendBeforeOutage) {
        expect(
          (
            await fetch(base + `/invitations/${unlinkedB.id}/actions/resend`, {
              method: 'POST',
              headers: {
                ...token('community'),
                'Idempotency-Key': `pre-rec-resend-b-save-${targetKind}`,
              },
            })
          ).status
        ).toBe(200)
        resetPeopleState()
      }
      const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
        throw new DOMException('Blocked', 'SecurityError')
      })
      const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
        throw new DOMException('Blocked', 'SecurityError')
      })
      let tempMemId: string
      try {
        const retry = await fetch(base + `${org}/invitations`, {
          method: 'POST',
          headers: {
            ...token('community'),
            'Content-Type': 'application/json',
            'Idempotency-Key': `pre-rec-claim-a-${targetKind}`,
          },
          body: JSON.stringify({
            invitations: [{ email: `pre-rec-a-${targetKind}@example.test`, role: 'org_member' }],
          }),
        })
        tempMemId = (await retry.json()).results[0].invitation.membership_id as string
        expect(
          (
            await fetch(base + `${org}/memberships/${tempMemId}`, {
              method: 'DELETE',
              headers: token('community'),
            })
          ).status
        ).toBe(200)
      } finally {
        getSpy.mockRestore()
        setSpy.mockRestore()
      }

      expect(
        (
          await fetch(base + `${org}/memberships/${tempMemId}`, {
            method: 'DELETE',
            headers: token('community'),
          })
        ).status
      ).toBe(404)
    }
  }
})

it('revalidates committed legacy membership aliases when a newly loaded snapshot transfers or collides on the target ID', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`

  for (const retainTombstone of [false, true]) {
    sessionStorage.clear()
    resetPeopleState()

    const unlinkedB = {
      id: retainTombstone
        ? '99999999-9999-4999-8999-999999999902'
        : '99999999-9999-4999-8999-999999999901',
      organisation_id: COMMUNITY_ORGANISATION_ID,
      membership_id: null as string | null,
      email: `revalidate-b-${retainTombstone ? 'retained' : 'replaced'}@example.test`,
      role: 'org_member' as const,
      state: 'pending' as const,
      sent_count: 1,
      created_at: '2024-03-01T00:00:00.000Z',
      last_sent_at: '2024-03-01T00:00:00.000Z',
      expires_at: '2024-04-01T00:00:00.000Z',
    }
    const targetId = reconcileLegacyInvitations(COMMUNITY_ORGANISATION_ID, {
      members: [],
      invitations: [unlinkedB as never],
      versions: {},
      replays: {},
    }).invitations[0]!.membership_id!

    const emailA = `revalidate-a-${retainTombstone ? 'retained' : 'replaced'}@example.test`
    const inviteKeyA = `revalidate-a-key-${retainTombstone ? 'retained' : 'replaced'}`
    const resendKeyA = `revalidate-a-resend-${retainTombstone ? 'retained' : 'replaced'}`
    const createA = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': inviteKeyA,
      },
      body: JSON.stringify({ invitations: [{ email: emailA, role: 'org_member' }] }),
    })
    const invA = (await createA.json()).results[0].invitation as { id: string }
    expect(
      (
        await fetch(base + `/invitations/${invA.id}/actions/resend`, {
          method: 'POST',
          headers: { ...token('community'), 'Idempotency-Key': resendKeyA },
        })
      ).status
    ).toBe(200)
    expect(
      (
        await fetch(base + `/invitations/${invA.id}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(204)

    const snap1 = JSON.parse(sessionStorage.getItem(storageKey)!) as {
      members: Array<Record<string, unknown>>
      invitations: Array<Record<string, unknown>>
      replays: Record<
        string,
        {
          response: {
            results?: { invitation: { membership_id: string | null } }[]
            membership_id?: string | null
          }
        }
      >
    }
    snap1.replays[`invite:${inviteKeyA}`]!.response.results![0]!.invitation.membership_id = null
    snap1.replays[`resend:${invA.id}:${resendKeyA}`]!.response.membership_id = targetId
    const tombstone = {
      id: targetId,
      organisation_id: COMMUNITY_ORGANISATION_ID,
      person_id: null,
      identity_id: null,
      email: 'legacy-revalidated-tomb@example.test',
      display_name: null,
      role: 'org_member',
      state: 'removed',
      source: 'invitation',
      account_kind: 'hosted',
      mfa_enrolled: false,
      last_seen_at: null,
      created_at: '2023-05-01T00:00:00.000Z',
      updated_at: '2023-05-02T00:00:00.000Z',
    }
    snap1.members.push(tombstone)
    sessionStorage.setItem(storageKey, JSON.stringify(snap1))
    resetPeopleState()

    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    let tempMemId: string
    try {
      const retry = await fetch(base + `${org}/invitations`, {
        method: 'POST',
        headers: {
          ...token('community'),
          'Content-Type': 'application/json',
          'Idempotency-Key': inviteKeyA,
        },
        body: JSON.stringify({ invitations: [{ email: emailA, role: 'org_member' }] }),
      })
      tempMemId = (await retry.json()).results[0].invitation.membership_id as string
      expect(
        (
          await fetch(base + `${org}/memberships/${tempMemId}`, {
            method: 'DELETE',
            headers: token('community'),
          })
        ).status
      ).toBe(200)
    } finally {
      getSpy.mockRestore()
      setSpy.mockRestore()
    }

    // Recovery commits tempMemId -> targetId while targetId is an unclaimed tombstone.
    const initialDelete = await fetch(base + `${org}/memberships/${tempMemId}`, {
      method: 'DELETE',
      headers: token('community'),
    })
    expect(initialDelete.status).toBe(200)
    expect(((await initialDelete.json()) as { id: string }).id).toBe(targetId)

    // Replace storage with a snapshot where pending B now owns or implicitly claims targetId.
    const snap2 = structuredClone(snap1)
    if (!retainTombstone) {
      snap2.members = snap2.members.filter((m) => m.id !== targetId)
    }
    snap2.invitations.push(unlinkedB)
    sessionStorage.setItem(storageKey, JSON.stringify(snap2))

    expect(
      (
        await fetch(base + `/invitations/${unlinkedB.id}/actions/resend`, {
          method: 'POST',
          headers: {
            ...token('community'),
            'Idempotency-Key': `revalidate-b-resend-${retainTombstone ? 'retained' : 'replaced'}`,
          },
        })
      ).status
    ).toBe(200)

    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(404)

    const invListRes = await fetch(base + `${org}/invitations`, {
      headers: token('community'),
    })
    expect(invListRes.status).toBe(200)
    const invList = (await invListRes.json()) as { data: Array<{ id: string }> }
    expect(invList.data.some((inv) => inv.id === unlinkedB.id)).toBe(true)
  }
})

it('does not revive a rejected legacy alias after quota failure and storage clear during pending-op replay', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  const unlinkedB = {
    id: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa01',
    organisation_id: COMMUNITY_ORGANISATION_ID,
    membership_id: null as string | null,
    email: 'quota-revive-b@example.test',
    role: 'org_member' as const,
    state: 'pending' as const,
    sent_count: 1,
    created_at: '2024-03-01T00:00:00.000Z',
    last_sent_at: '2024-03-01T00:00:00.000Z',
    expires_at: '2024-04-01T00:00:00.000Z',
  }
  const targetId = reconcileLegacyInvitations(COMMUNITY_ORGANISATION_ID, {
    members: [],
    invitations: [unlinkedB as never],
    versions: {},
    replays: {},
  }).invitations[0]!.membership_id!

  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'quota-revive-a',
    },
    body: JSON.stringify({
      invitations: [{ email: 'quota-revive-a@example.test', role: 'org_member' }],
    }),
  })
  const invA = (await createA.json()).results[0].invitation as { id: string }
  expect(
    (
      await fetch(base + `/invitations/${invA.id}/actions/resend`, {
        method: 'POST',
        headers: { ...token('community'), 'Idempotency-Key': 'quota-revive-a-resend' },
      })
    ).status
  ).toBe(200)
  expect(
    (
      await fetch(base + `/invitations/${invA.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const snap1 = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown>>
    invitations: Array<Record<string, unknown>>
    replays: Record<
      string,
      {
        response: {
          results?: { invitation: { membership_id: string | null } }[]
          membership_id?: string | null
        }
      }
    >
  }
  snap1.replays['invite:quota-revive-a']!.response.results![0]!.invitation.membership_id = null
  snap1.replays[`resend:${invA.id}:quota-revive-a-resend`]!.response.membership_id = targetId
  snap1.members.push({
    id: targetId,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    person_id: null,
    identity_id: null,
    email: 'quota-revive-tomb@example.test',
    display_name: null,
    role: 'org_member',
    state: 'removed',
    source: 'invitation',
    account_kind: 'hosted',
    mfa_enrolled: false,
    last_seen_at: null,
    created_at: '2023-05-01T00:00:00.000Z',
    updated_at: '2023-05-02T00:00:00.000Z',
  })
  sessionStorage.setItem(storageKey, JSON.stringify(snap1))
  resetPeopleState()

  let getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'quota-revive-a',
      },
      body: JSON.stringify({
        invitations: [{ email: 'quota-revive-a@example.test', role: 'org_member' }],
      }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  // Commit tempMemId -> targetId on snap1.
  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(200)

  // Replace storage with snap2 where pending B now owns targetId.
  const snap2 = structuredClone(snap1)
  snap2.members = snap2.members.filter((m) => m.id !== targetId)
  snap2.invitations.push(unlinkedB)
  sessionStorage.setItem(storageKey, JSON.stringify(snap2))

  // Queue an unrelated invite during a read outage, then let recovery read snap2 while setItem hits quota.
  getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    expect(
      (
        await fetch(base + `${org}/invitations`, {
          method: 'POST',
          headers: {
            ...token('community'),
            'Content-Type': 'application/json',
            'Idempotency-Key': 'quota-revive-c',
          },
          body: JSON.stringify({
            invitations: [{ email: 'quota-revive-c@example.test', role: 'org_member' }],
          }),
        })
      ).status
    ).toBe(201)
  } finally {
    getSpy.mockRestore()
  }

  setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Quota', 'QuotaExceededError')
  })
  try {
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(404)
  } finally {
    setSpy.mockRestore()
  }

  // Clear storage so the next pending-op replay runs against the retained snap2 pendingBaseSeed.
  sessionStorage.clear()
  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)

  const invListRes = await fetch(base + `${org}/invitations`, { headers: token('community') })
  expect(invListRes.status).toBe(200)
  const invList = (await invListRes.json()) as { data: Array<{ id: string }> }
  expect(invList.data.some((inv) => inv.id === unlinkedB.id)).toBe(true)
})

it('drops a migration-derived pending alias when a later snapshot occupies its derived ID with an active member', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'derived-migrated-a',
    },
    body: JSON.stringify({
      invitations: [{ email: 'derived-migrated-a@example.test', role: 'org_member' }],
    }),
  })
  const invA = (await createA.json()).results[0].invitation as { id: string; membership_id: string }

  const snap1 = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown>>
    invitations: Array<{ id: string; membership_id: string | null }>
    replays: Record<
      string,
      { response: { results?: { invitation: { membership_id: string | null } }[] } }
    >
  }
  snap1.members = snap1.members.filter((m) => m.id !== invA.membership_id)
  snap1.invitations.find((inv) => inv.id === invA.id)!.membership_id = null
  snap1.replays['invite:derived-migrated-a']!.response.results![0]!.invitation.membership_id = null
  const derivedA = reconcileLegacyInvitations(
    COMMUNITY_ORGANISATION_ID,
    snap1 as never
  ).invitations.find((inv) => inv.id === invA.id)!.membership_id!
  sessionStorage.setItem(storageKey, JSON.stringify(snap1))
  resetPeopleState()

  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'derived-migrated-a',
      },
      body: JSON.stringify({
        invitations: [{ email: 'derived-migrated-a@example.test', role: 'org_member' }],
      }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  // Recovery commits tempMemId -> derivedA (migration-derived from null links).
  const initialDetail = await fetch(base + `${org}/memberships/${tempMemId}`, {
    headers: token('community'),
  })
  expect(initialDetail.status).toBe(200)
  expect(((await initialDetail.json()) as { id: string }).id).toBe(derivedA)

  // Replace storage with a snapshot where an active person occupies derivedA so A migrates to a collision-suffixed ID.
  const snap2 = structuredClone(snap1)
  snap2.members.push({
    id: derivedA,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    person_id: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbb01',
    identity_id: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbb02',
    email: 'active-occupant@example.test',
    display_name: 'Active Occupant',
    role: 'org_member',
    state: 'active',
    source: 'oidc',
    account_kind: 'hosted',
    mfa_enrolled: true,
    last_seen_at: '2024-03-01T00:00:00.000Z',
    created_at: '2024-01-01T00:00:00.000Z',
    updated_at: '2024-03-01T00:00:00.000Z',
  })
  sessionStorage.setItem(storageKey, JSON.stringify(snap2))

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)

  const activeCheck = await fetch(base + `${org}/memberships/${derivedA}`, {
    headers: token('community'),
  })
  expect(activeCheck.status).toBe(200)
  expect(((await activeCheck.json()) as { state: string }).state).toBe('active')
})

it('drops an email-inferred legacy alias when a later snapshot populates an explicit different membership_id on the batch creation receipt', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  const email = 'batch-explicit-change@example.test'
  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'batch-explicit-change-a',
    },
    body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
  })
  const invA = (await createA.json()).results[0].invitation as { id: string }
  expect(
    (
      await fetch(base + `/invitations/${invA.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const tombstoneId = 'cccccccc-cccc-4ccc-8ccc-cccccccccc01'
  const explicitMissingId = 'cccccccc-cccc-4ccc-8ccc-cccccccccc99'
  const snap1 = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown>>
    replays: Record<
      string,
      { response: { results?: { invitation: { membership_id: string | null } }[] } }
    >
  }
  snap1.replays['invite:batch-explicit-change-a']!.response.results![0]!.invitation.membership_id =
    null
  snap1.members.push({
    id: tombstoneId,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    person_id: null,
    identity_id: null,
    email,
    display_name: null,
    role: 'org_member',
    state: 'removed',
    source: 'invitation',
    account_kind: 'hosted',
    mfa_enrolled: false,
    last_seen_at: null,
    created_at: '2023-05-01T00:00:00.000Z',
    updated_at: '2023-05-02T00:00:00.000Z',
  })
  sessionStorage.setItem(storageKey, JSON.stringify(snap1))
  resetPeopleState()

  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'batch-explicit-change-a',
      },
      body: JSON.stringify({ invitations: [{ email, role: 'org_member' }] }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  // Commit email-fallback alias tempMemId -> tombstoneId.
  const initialDelete = await fetch(base + `${org}/memberships/${tempMemId}`, {
    method: 'DELETE',
    headers: token('community'),
  })
  expect(initialDelete.status).toBe(200)
  expect(((await initialDelete.json()) as { id: string }).id).toBe(tombstoneId)

  // Replace storage with a snapshot giving A's batch creation receipt an explicit different membership_id absent from the roster.
  const snap2 = structuredClone(snap1)
  snap2.replays['invite:batch-explicit-change-a']!.response.results![0]!.invitation.membership_id =
    explicitMissingId
  sessionStorage.setItem(storageKey, JSON.stringify(snap2))

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)
})

it('rejects a backfilled or null-receipt legacy alias after revocation when an active person occupies the derived ID', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`

  for (const keepBackfilledReceipt of [true, false]) {
    sessionStorage.clear()
    resetPeopleState()

    const inviteKey = `revoked-derived-active-${keepBackfilledReceipt ? 'backfilled' : 'null'}`
    const emailA = `revoked-derived-a-${keepBackfilledReceipt ? 'backfilled' : 'null'}@example.test`
    const createA = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': inviteKey,
      },
      body: JSON.stringify({ invitations: [{ email: emailA, role: 'org_member' }] }),
    })
    const invA = (await createA.json()).results[0].invitation as {
      id: string
      membership_id: string
    }

    const snap1 = JSON.parse(sessionStorage.getItem(storageKey)!) as {
      members: Array<Record<string, unknown>>
      invitations: Array<{ id: string; membership_id: string | null }>
      replays: Record<
        string,
        { response: { results?: { invitation: { membership_id: string | null } }[] } }
      >
    }
    snap1.members = snap1.members.filter((m) => m.id !== invA.membership_id)
    snap1.invitations.find((inv) => inv.id === invA.id)!.membership_id = null
    snap1.replays[`invite:${inviteKey}`]!.response.results![0]!.invitation.membership_id = null
    const derivedA = reconcileLegacyInvitations(
      COMMUNITY_ORGANISATION_ID,
      snap1 as never
    ).invitations.find((inv) => inv.id === invA.id)!.membership_id!
    sessionStorage.setItem(storageKey, JSON.stringify(snap1))
    resetPeopleState()

    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    let tempMemId: string
    try {
      const retry = await fetch(base + `${org}/invitations`, {
        method: 'POST',
        headers: {
          ...token('community'),
          'Content-Type': 'application/json',
          'Idempotency-Key': inviteKey,
        },
        body: JSON.stringify({ invitations: [{ email: emailA, role: 'org_member' }] }),
      })
      tempMemId = (await retry.json()).results[0].invitation.membership_id as string
    } finally {
      getSpy.mockRestore()
      setSpy.mockRestore()
    }

    // Recovery backfills A's receipt with derivedA and commits tempMemId -> derivedA.
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          headers: token('community'),
        })
      ).status
    ).toBe(200)

    // Revoking A removes the invited membership while preserving the receipt.
    expect(
      (
        await fetch(base + `/invitations/${invA.id}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(204)

    const snap2 = JSON.parse(sessionStorage.getItem(storageKey)!) as {
      members: Array<Record<string, unknown>>
      invitations: Array<{ id: string; membership_id: string | null }>
      replays: Record<
        string,
        { response: { results?: { invitation: { membership_id: string | null } }[] } }
      >
    }
    if (!keepBackfilledReceipt) {
      snap2.replays[`invite:${inviteKey}`]!.response.results![0]!.invitation.membership_id = null
    }
    snap2.members.push({
      id: derivedA,
      organisation_id: COMMUNITY_ORGANISATION_ID,
      person_id: 'dddddddd-dddd-4ddd-8ddd-dddddddddd01',
      identity_id: 'dddddddd-dddd-4ddd-8ddd-dddddddddd02',
      email: 'different-active-person@example.test',
      display_name: 'Different Active Person',
      role: 'org_member',
      state: 'active',
      source: 'oidc',
      account_kind: 'hosted',
      mfa_enrolled: true,
      last_seen_at: '2024-03-01T00:00:00.000Z',
      created_at: '2024-01-01T00:00:00.000Z',
      updated_at: '2024-03-01T00:00:00.000Z',
    })
    sessionStorage.setItem(storageKey, JSON.stringify(snap2))

    expect(
      (
        await fetch(base + `${org}/memberships/${derivedA}`, {
          headers: token('community'),
        })
      ).status
    ).toBe(200)

    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(404)

    expect(
      (
        await fetch(base + `${org}/memberships/${derivedA}`, {
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  }
})

it('drops a committed alias when a later snapshot introduces a competing live invitation owning the same membership_id', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'competing-live-a',
    },
    body: JSON.stringify({
      invitations: [{ email: 'competing-live-a@example.test', role: 'org_member' }],
    }),
  })
  const invA = (await createA.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  const snap1 = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown>>
    invitations: Array<Record<string, unknown>>
    replays: Record<
      string,
      { response: { results?: { invitation: { membership_id: string | null } }[] } }
    >
  }
  snap1.members = snap1.members.filter((m) => m.id !== invA.membership_id)
  ;(
    snap1.invitations.find((inv) => inv.id === invA.id) as { membership_id: string | null }
  ).membership_id = null
  snap1.replays['invite:competing-live-a']!.response.results![0]!.invitation.membership_id = null
  const derivedA = reconcileLegacyInvitations(
    COMMUNITY_ORGANISATION_ID,
    snap1 as never
  ).invitations.find((inv) => inv.id === invA.id)!.membership_id!
  sessionStorage.setItem(storageKey, JSON.stringify(snap1))
  resetPeopleState()

  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'competing-live-a',
      },
      body: JSON.stringify({
        invitations: [{ email: 'competing-live-a@example.test', role: 'org_member' }],
      }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        headers: token('community'),
      })
    ).status
  ).toBe(200)

  const snap2 = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown>>
    invitations: Array<Record<string, unknown>>
    replays: Record<string, unknown>
  }
  const invB = {
    id: 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeee01',
    organisation_id: COMMUNITY_ORGANISATION_ID,
    email: 'competing-live-b@example.test',
    role: 'org_member',
    state: 'pending',
    realm: 'community',
    invited_by: 'self',
    expires_at: '2025-01-01T00:00:00.000Z',
    accepted_at: null,
    membership_id: derivedA,
    sent_count: 1,
    last_sent_at: '2024-03-01T00:00:00.000Z',
    created_at: '2024-03-01T00:00:00.000Z',
  }
  snap2.invitations.push(invB)
  snap2.replays['invite:competing-live-b'] = {
    signature: JSON.stringify({ invitations: [{ email: invB.email, role: 'org_member' }] }),
    response: {
      created: 1,
      skipped: 0,
      failed: 0,
      results: [{ email: invB.email, outcome: 'created', invitation: structuredClone(invB) }],
    },
  }
  sessionStorage.setItem(storageKey, JSON.stringify(snap2))

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)

  const invListRes = await fetch(base + `${org}/invitations`, { headers: token('community') })
  expect(invListRes.status).toBe(200)
  const invList = (await invListRes.json()) as { data: Array<{ id: string }> }
  expect(invList.data.some((inv) => inv.id === invB.id)).toBe(true)
})

it('validates newly reconstructed aliases during cold-outage replay before applying a queued DELETE to a competing owner', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'cold-reconstruct-a',
    },
    body: JSON.stringify({
      invitations: [{ email: 'cold-reconstruct-a@example.test', role: 'org_member' }],
    }),
  })
  const invA = (await createA.json()).results[0].invitation as {
    id: string
    membership_id: string
  }
  const sharedId = invA.membership_id
  expect(
    (
      await fetch(base + `/invitations/${invA.id}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(204)

  const snap = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown>>
    invitations: Array<Record<string, unknown>>
    replays: Record<string, unknown>
  }
  const invB = {
    id: 'ffffffff-ffff-4fff-8fff-ffffffffff01',
    organisation_id: COMMUNITY_ORGANISATION_ID,
    email: 'cold-reconstruct-b@example.test',
    role: 'org_member',
    state: 'pending',
    realm: 'community',
    invited_by: 'self',
    expires_at: '2025-01-01T00:00:00.000Z',
    accepted_at: null,
    membership_id: sharedId,
    sent_count: 1,
    last_sent_at: '2024-03-01T00:00:00.000Z',
    created_at: '2024-03-01T00:00:00.000Z',
  }
  snap.invitations.push(invB)
  snap.members.push({
    id: sharedId,
    organisation_id: COMMUNITY_ORGANISATION_ID,
    person_id: null,
    identity_id: null,
    email: invB.email,
    display_name: null,
    role: 'org_member',
    state: 'invited',
    source: 'invitation',
    account_kind: 'hosted',
    mfa_enrolled: false,
    last_seen_at: null,
    created_at: '2024-03-01T00:00:00.000Z',
    updated_at: '2024-03-01T00:00:00.000Z',
  })
  snap.replays['invite:cold-reconstruct-b'] = {
    signature: JSON.stringify({ invitations: [{ email: invB.email, role: 'org_member' }] }),
    response: {
      created: 1,
      skipped: 0,
      failed: 0,
      results: [{ email: invB.email, outcome: 'created', invitation: structuredClone(invB) }],
    },
  }
  sessionStorage.setItem(storageKey, JSON.stringify(snap))

  // Reset all in-memory aliases, then queue a same-key retry of A followed by DELETE during a cold read outage.
  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'cold-reconstruct-a',
      },
      body: JSON.stringify({
        invitations: [{ email: 'cold-reconstruct-a@example.test', role: 'org_member' }],
      }),
    })
    const tempMemId = (await retry.json()).results[0].invitation.membership_id as string
    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          method: 'DELETE',
          headers: token('community'),
        })
      ).status
    ).toBe(200)
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  // Trigger recovery GET: B must remain in the invitation list and its canonical membership must stay 200.
  const invListRes = await fetch(base + `${org}/invitations`, { headers: token('community') })
  expect(invListRes.status).toBe(200)
  const invList = (await invListRes.json()) as { data: Array<{ id: string }> }
  expect(invList.data.some((inv) => inv.id === invB.id)).toBe(true)

  const memDetailRes = await fetch(base + `${org}/memberships/${sharedId}`, {
    headers: token('community'),
  })
  expect(memDetailRes.status).toBe(200)
})

it('rejects a live-owner alias when the target invited membership has a null email', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`
  sessionStorage.clear()
  resetPeopleState()

  const emailA = 'null-email-target-a@example.test'
  const createA = await fetch(base + `${org}/invitations`, {
    method: 'POST',
    headers: {
      ...token('community'),
      'Content-Type': 'application/json',
      'Idempotency-Key': 'null-email-target-a',
    },
    body: JSON.stringify({ invitations: [{ email: emailA, role: 'org_member' }] }),
  })
  const invA = (await createA.json()).results[0].invitation as {
    id: string
    membership_id: string
  }

  resetPeopleState()
  const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Blocked', 'SecurityError')
  })
  let tempMemId: string
  try {
    const retry = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': 'null-email-target-a',
      },
      body: JSON.stringify({ invitations: [{ email: emailA, role: 'org_member' }] }),
    })
    tempMemId = (await retry.json()).results[0].invitation.membership_id as string
  } finally {
    getSpy.mockRestore()
    setSpy.mockRestore()
  }

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        headers: token('community'),
      })
    ).status
  ).toBe(200)

  const snap2 = JSON.parse(sessionStorage.getItem(storageKey)!) as {
    members: Array<Record<string, unknown>>
  }
  snap2.members = snap2.members.map((m) =>
    m.id === invA.membership_id ? { ...m, email: null } : m
  )
  sessionStorage.setItem(storageKey, JSON.stringify(snap2))

  expect(
    (
      await fetch(base + `${org}/memberships/${tempMemId}`, {
        method: 'DELETE',
        headers: token('community'),
      })
    ).status
  ).toBe(404)

  expect(
    (
      await fetch(base + `${org}/memberships/${invA.membership_id}`, {
        headers: token('community'),
      })
    ).status
  ).toBe(200)
})

it('treats a stored revoked invitation as non-live when validating aliases against invited and removed rows', async () => {
  const org = `/organisations/${COMMUNITY_ORGANISATION_ID}`
  const storageKey = `kodera.demo.people.${COMMUNITY_ORGANISATION_ID}`

  for (const rowState of ['invited', 'removed'] as const) {
    sessionStorage.clear()
    resetPeopleState()

    const inviteKey = `stored-revoked-${rowState}`
    const emailA = `stored-revoked-${rowState}@example.test`
    const createA = await fetch(base + `${org}/invitations`, {
      method: 'POST',
      headers: {
        ...token('community'),
        'Content-Type': 'application/json',
        'Idempotency-Key': inviteKey,
      },
      body: JSON.stringify({ invitations: [{ email: emailA, role: 'org_member' }] }),
    })
    const invA = (await createA.json()).results[0].invitation as {
      id: string
      membership_id: string
    }

    resetPeopleState()
    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('Blocked', 'SecurityError')
    })
    let tempMemId: string
    try {
      const retry = await fetch(base + `${org}/invitations`, {
        method: 'POST',
        headers: {
          ...token('community'),
          'Content-Type': 'application/json',
          'Idempotency-Key': inviteKey,
        },
        body: JSON.stringify({ invitations: [{ email: emailA, role: 'org_member' }] }),
      })
      tempMemId = (await retry.json()).results[0].invitation.membership_id as string
    } finally {
      getSpy.mockRestore()
      setSpy.mockRestore()
    }

    expect(
      (
        await fetch(base + `${org}/memberships/${tempMemId}`, {
          headers: token('community'),
        })
      ).status
    ).toBe(200)

    const snap2 = JSON.parse(sessionStorage.getItem(storageKey)!) as {
      members: Array<Record<string, unknown>>
      invitations: Array<Record<string, unknown>>
    }
    snap2.invitations = snap2.invitations.map((inv) =>
      inv.id === invA.id ? { ...inv, state: 'revoked' } : inv
    )
    snap2.members = snap2.members.map((m) =>
      m.id === invA.membership_id ? { ...m, state: rowState, person_id: null } : m
    )
    sessionStorage.setItem(storageKey, JSON.stringify(snap2))

    const delRes = await fetch(base + `${org}/memberships/${tempMemId}`, {
      method: 'DELETE',
      headers: token('community'),
    })
    if (rowState === 'invited') {
      expect(delRes.status).toBe(404)
      expect(
        (
          await fetch(base + `${org}/memberships/${invA.membership_id}`, {
            headers: token('community'),
          })
        ).status
      ).toBe(200)
    } else {
      expect(delRes.status).toBe(200)
      expect(((await delRes.json()) as { id: string }).id).toBe(invA.membership_id)
    }
  }
})
