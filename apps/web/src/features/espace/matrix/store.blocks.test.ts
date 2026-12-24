// The blocked people in the store, against the real matrix-js-sdk and a fake homeserver that answers
// /sync once.

import { afterEach, describe, expect, it, vi } from 'vitest'
import { openEspaceVault, type EspaceVaultPrincipal } from './encryptedCache'
import { createEspaceStore, type BlockedSenders, type EspaceStore } from './store'
import { createTestVaultIndexedDb } from './testVaultIdb'
import type { MessageView } from './timeline'

const HS = 'https://matrix.acme.kodera.test'
const ROOM = '!general:matrix.acme.kodera.test'
const ME = '@me:matrix.acme.kodera.test'
const ALICE = '@alice:matrix.acme.kodera.test'
const BOB = '@bob:matrix.acme.kodera.test'
const ALICE_MEMBER = '22222222-2222-4222-8222-222222222222'

const json = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

let ts = Date.UTC(2026, 11, 2, 9, 0)
const event = (id: string, sender: string, type: string, content: Record<string, unknown>) => ({
  event_id: id,
  type,
  sender,
  origin_server_ts: ts++,
  content,
})
const message = (id: string, sender: string, relation?: Record<string, unknown>) =>
  event(id, sender, 'm.room.message', {
    msgtype: 'm.text',
    body: id,
    ...(relation === undefined ? {} : { 'm.relates_to': relation }),
  })
const joined = (user: string) => ({
  ...event(`$join-${user}`, user, 'm.room.member', { membership: 'join' }),
  state_key: user,
})

const TIMELINE = [
  message('$me', ME),
  message('$alice', ALICE),
  message('$bob', BOB),
  message('$alice-reply', ALICE, { rel_type: 'm.thread', event_id: '$bob' }),
  message('$bob-reply', BOB, { rel_type: 'm.thread', event_id: '$bob' }),
  event('$alice-reaction', ALICE, 'm.reaction', {
    'm.relates_to': { rel_type: 'm.annotation', event_id: '$bob', key: '👍' },
  }),
]

const ALICE_DM = '!dm-alice:matrix.acme.kodera.test'
const ALICE_ROOM = '!room-alice:matrix.acme.kodera.test'
const BOB_DM = '!dm-bob:matrix.acme.kodera.test'
const invitation = (from: string, content: Record<string, unknown>, name?: string) => ({
  invite_state: {
    events: [
      {
        type: 'm.room.member',
        sender: from,
        state_key: ME,
        content: { membership: 'invite', ...content },
      },
      {
        type: 'm.room.member',
        sender: from,
        state_key: from,
        content: { membership: 'join' },
      },
      ...(name === undefined
        ? []
        : [{ type: 'm.room.name', sender: from, state_key: '', content: { name } }]),
    ],
  },
})

function homeserver(timeline: readonly unknown[]) {
  let synced = 0
  return vi.fn<typeof fetch>(async (input, init) => {
    const url = new URL(String(input instanceof Request ? input.url : input))
    const path = decodeURIComponent(url.pathname)
    const method = init?.method ?? 'GET'
    if (path === '/_matrix/client/versions') return json(200, { versions: ['v1.11'] })
    if (path === '/_matrix/client/v3/capabilities') return json(200, { capabilities: {} })
    if (path === '/_matrix/client/v3/pushrules/') return json(200, { global: {} })
    if (method === 'POST' && path === `/_matrix/client/v3/user/${ME}/filter`)
      return json(200, { filter_id: 'f' })
    if (method === 'GET' && path === `/_matrix/client/v3/profile/${ME}`) return json(200, {})
    if (path === '/_matrix/client/v3/sync') {
      if (++synced === 1) {
        const create = event('$create', ME, 'm.room.create', { creator: ME, room_version: '10' })
        return json(200, {
          next_batch: 's1',
          account_data: { events: [{ type: 'm.direct', content: { [ALICE]: [ROOM] } }] },
          rooms: {
            join: {
              [ROOM]: {
                state: {
                  events: [{ ...create, state_key: '' }, joined(ME), joined(ALICE), joined(BOB)],
                },
                timeline: { events: timeline, limited: false, prev_batch: 'p1' },
                unread_notifications: { notification_count: 3, highlight_count: 0 },
              },
            },
            invite: {
              [ALICE_DM]: invitation(ALICE, { is_direct: true }),
              [ALICE_ROOM]: invitation(ALICE, { is_direct: false }, 'Project'),
              [BOB_DM]: invitation(BOB, { is_direct: true }),
            },
          },
        })
      }
      // Later polls wait until the store stops.
      return new Promise<Response>((_resolve, reject) => {
        const abort = () => reject(new DOMException('stopped', 'AbortError'))
        if (init?.signal?.aborted) abort()
        init?.signal?.addEventListener('abort', abort, { once: true })
      })
    }
    throw new Error(`Unexpected request: ${method} ${path}`)
  })
}

let store: EspaceStore | undefined
afterEach(() => store?.stop())

async function started(
  blocked?: BlockedSenders,
  timeline: readonly unknown[] = TIMELINE
): Promise<EspaceStore> {
  store = createEspaceStore(
    { baseUrl: HS, userId: ME, deviceId: 'DEV', accessToken: 'token' },
    homeserver(timeline),
    { vault: null, blocked }
  )
  await store.start()
  await vi.waitFor(() => {
    expect(store!.getSnapshot().status).toBe('live')
    expect(store!.getTimeline(ROOM).length).toBeGreaterThan(0)
  })
  return store
}

const blocking = (
  matrixIds: string[],
  membershipIds: string[] = [],
  senders: [string, string][] = []
): BlockedSenders => ({
  matrixIds: new Set(matrixIds),
  membershipIds: new Set(membershipIds),
  senderToMembership: new Map(senders),
})
const shown = (s: EspaceStore) => s.getTimeline(ROOM).map((message) => message.eventId)
const replies = (s: EspaceStore) => s.getThread(ROOM, '$bob').map((message) => message.eventId)
const reactions = (s: EspaceStore) =>
  s.getTimeline(ROOM).find((message) => message.eventId === '$bob')?.reactions

describe('the people the member blocked', () => {
  it('disappear at once with their replies and reactions, and come back when unblocked', async () => {
    const s = await started()
    expect(shown(s)).toEqual(['$me', '$alice', '$bob'])
    expect(replies(s)).toEqual(['$alice-reply', '$bob-reply'])
    expect(reactions(s)).toHaveLength(1)

    const redraw = vi.fn()
    s.subscribe(redraw)
    const before = s.getSnapshot()
    s.setWorkspaceContext({ blocked: blocking([ALICE]) })
    await vi.waitFor(() => expect(shown(s)).toEqual(['$me', '$bob']))
    expect(replies(s)).toEqual(['$bob-reply'])
    expect(reactions(s)).toEqual([])
    expect(redraw).toHaveBeenCalled()
    expect(s.getSnapshot()).not.toBe(before)

    s.setWorkspaceContext({ blocked: blocking([]) })
    await vi.waitFor(() => expect(shown(s)).toEqual(['$me', '$alice', '$bob']))
    expect(replies(s)).toEqual(['$alice-reply', '$bob-reply'])
    expect(reactions(s)).toHaveLength(1)
  })

  it('are never shown when they are known before the first sync', async () => {
    expect(shown(await started(blocking([ALICE])))).toEqual(['$me', '$bob'])
  })

  it('are found by their membership when Core knows no Matrix account for them', async () => {
    const s = await started(blocking([], [ALICE_MEMBER]))
    expect(shown(s)).toEqual(['$me', '$alice', '$bob'])
    expect([...s.getSenders(ROOM)]).toEqual(expect.arrayContaining([ALICE, BOB]))
    s.setWorkspaceContext({ blocked: blocking([], [ALICE_MEMBER], [[ALICE, ALICE_MEMBER]]) })
    await vi.waitFor(() => expect(shown(s)).toEqual(['$me', '$bob']))
    // They stay among the room's senders, so the membership can still be found again.
    expect(s.getSenders(ROOM).has(ALICE)).toBe(true)
  })

  it('never include the member', async () => {
    const list = blocking([ME, ALICE], [ALICE_MEMBER], [[ME, ALICE_MEMBER]])
    expect(shown(await started(list))).toEqual(['$me', '$bob'])
  })

  it('leave nothing unread in the direct conversation held with them', async () => {
    const s = await started()
    expect(s.getDirects()).toMatchObject([{ roomId: ROOM, unread: 3 }])
    s.setWorkspaceContext({ blocked: blocking([ALICE]) })
    await vi.waitFor(() => expect(s.getDirects()).toMatchObject([{ roomId: ROOM, unread: 0 }]))
  })

  it('cannot invite the member to talk, until they are unblocked', async () => {
    const s = await started()
    const invited = () =>
      s
        .getSnapshot()
        .invites.map((invite) => invite.roomId)
        .sort()
    expect(invited()).toEqual([ALICE_DM, BOB_DM, ALICE_ROOM])
    s.setWorkspaceContext({ blocked: blocking([ALICE]) })
    // An invitation to a room of several people is not theirs alone.
    await vi.waitFor(() => expect(invited()).toEqual([BOB_DM, ALICE_ROOM]))
    s.setWorkspaceContext({ blocked: blocking([], [ALICE_MEMBER], [[ALICE, ALICE_MEMBER]]) })
    await Promise.resolve()
    expect(invited()).toEqual([BOB_DM, ALICE_ROOM])
    s.setWorkspaceContext({ blocked: blocking([]) })
    await vi.waitFor(() => expect(invited()).toEqual([ALICE_DM, BOB_DM, ALICE_ROOM]))
  })

  it.each(['stopped', 'signed-out'] as const)(
    'are forgotten by a %s store, which still shows nothing of theirs',
    async (status) => {
      const s = await started(blocking([ALICE], [ALICE_MEMBER], [[ALICE, ALICE_MEMBER]]))
      s.stop(status)
      // Nobody of the list is left among what the store reads.
      expect([...s.getSenders(ROOM)]).not.toContain(ALICE)
      expect(s.getDirects()).toMatchObject([{ roomId: ROOM, unread: 0 }])
      expect(s.getSnapshot().invites.map((invite) => invite.roomId)).not.toContain(ALICE_DM)
      // A list given late, by a view on its way out, is not kept either.
      s.setWorkspaceContext({ blocked: blocking([BOB]) })
      await Promise.resolve()
      expect(shown(s)).toEqual(['$me', '$bob'])
      expect(replies(s)).toEqual(['$bob-reply'])
    }
  )

  it.each(['stopped', 'signed-out'] as const)(
    'leave nothing in a %s store when they were blocked in the same turn',
    async (status) => {
      const s = await started()
      const invited = () =>
        s
          .getSnapshot()
          .invites.map((invite) => invite.roomId)
          .sort()
      // Everything is read once, so all the store remembers still holds what Alice wrote.
      expect(shown(s)).toContain('$alice')
      expect(replies(s)).toContain('$alice-reply')
      expect(reactions(s)).toHaveLength(1)
      expect(s.getDirects()).toMatchObject([{ roomId: ROOM, unread: 3 }])
      expect(invited()).toContain(ALICE_DM)

      s.setWorkspaceContext({ blocked: blocking([ALICE]) })
      s.stop(status)
      const expectNothingOfAlice = () => {
        expect(shown(s)).toEqual(['$me', '$bob'])
        expect(replies(s)).toEqual(['$bob-reply'])
        expect(reactions(s)).toEqual([])
        expect(s.getSenders(ROOM).has(ALICE)).toBe(false)
        expect(s.getDirects()).toMatchObject([{ roomId: ROOM, unread: 0 }])
        expect(invited()).toEqual([BOB_DM, ALICE_ROOM])
        expect(s.getSnapshot().status).toBe(status)
      }
      expectNothingOfAlice()
      // The rebuild the block had asked for comes after the stop, and changes nothing.
      await Promise.resolve()
      expectNothingOfAlice()
    }
  )

  it('are not quoted by the replies and the edited replies of others', async () => {
    const reply = { 'm.relates_to': { 'm.in_reply_to': { event_id: '$alice' } } }
    const text = (body: string) => ({ msgtype: 'm.text', body })
    const quote = `> <${ALICE}> hidden words\n> second line\n\n`
    const s = await started(blocking([ALICE]), [
      message('$alice', ALICE),
      event('$reply', BOB, 'm.room.message', { ...text(`${quote}answer`), ...reply }),
      event('$edited', BOB, 'm.room.message', { ...text(`${quote}first`), ...reply }),
      event('$edit', BOB, 'm.room.message', {
        ...text(`* ${quote}second`),
        'm.new_content': text(`* ${quote}second`),
        'm.relates_to': { rel_type: 'm.replace', event_id: '$edited' },
      }),
      event('$quote', BOB, 'm.room.message', text('> my own quote\n\nand more')),
    ])
    expect(s.getTimeline(ROOM).map(({ eventId, body }) => [eventId, body])).toEqual([
      ['$reply', 'answer'],
      ['$edited', 'second'],
      ['$quote', '> my own quote\n\nand more'],
    ])
    expect(JSON.stringify(s.getTimeline(ROOM))).not.toMatch(/hidden words|second line/)
  })

  it('are not those of the next session', async () => {
    const first = await started(blocking([ALICE]))
    expect(shown(first)).toEqual(['$me', '$bob'])
    first.stop('signed-out')
    expect(shown(await started())).toEqual(['$me', '$alice', '$bob'])
  })

  it('change nothing on screen when the same list is given again', async () => {
    const s = await started(blocking([ALICE]))
    const before = s.getSnapshot()
    s.setWorkspaceContext({ blocked: blocking([ALICE]) })
    s.setWorkspaceContext({ membershipActive: true })
    await Promise.resolve()
    expect(s.getSnapshot()).toBe(before)
    expect(shown(s)).toEqual(['$me', '$bob'])
  })

  it.each(['stopped', 'signed-out'] as const)(
    'sanitizes encrypted cold-start cached replies, reactions and poll votes before first sync and after stop(%s)',
    async (status) => {
      const idb = createTestVaultIndexedDb()
      const principal: EspaceVaultPrincipal = {
        ownerId: ME,
        organisationId: 'org-atelier-01',
        membershipId: 'mem-me-01',
        deviceId: 'DEV',
      }
      const cachedMessages: MessageView[] = [
        {
          key: '$alice-cached',
          eventId: '$alice-cached',
          sender: ALICE,
          body: 'Blocked cached message',
          ts: 1_700_000_000_001,
          edited: false,
          redacted: false,
          delivery: 'sent',
          replyTo: null,
          reactions: [],
        },
        {
          key: '$bob-reply-cached',
          eventId: '$bob-reply-cached',
          sender: BOB,
          body: `> <${ALICE}> secret cached words\n\nVisible answer`,
          ts: 1_700_000_000_002,
          edited: false,
          redacted: false,
          delivery: 'sent',
          replyTo: '$alice-cached',
          reactions: [{ key: '👍', count: 1, mine: false }],
          poll: {
            question: 'Lunch?',
            options: ['Soup', 'Salad'],
            allowMultiple: false,
            anonymous: false,
          },
          pollResponses: { [ALICE]: [0], [BOB]: [1] },
        },
      ]
      const seedVault = await openEspaceVault(principal, { idb, delayMs: 0 })
      seedVault.scheduleRoomSave(
        ROOM,
        'ordinary',
        cachedMessages,
        {
          roomId: ROOM,
          name: 'General',
          alias: '#kodera-ch-ch-general:atelier.kodera.test',
          verifiedBoundary: 'ordinary',
          kind: 'text',
          unread: 1,
          mentions: 0,
        },
        ['ch-general']
      )
      seedVault.scheduleSidebarSave(
        [
          {
            roomId: ROOM,
            name: 'General',
            alias: '#kodera-ch-ch-general:atelier.kodera.test',
            verifiedBoundary: 'ordinary',
            kind: 'text',
            unread: 1,
            mentions: 0,
          },
        ],
        [['ch-general', ROOM]]
      )
      await seedVault.close()

      // Hold /sync open so only the encrypted cold-start cache is loaded.
      const pendingSync = vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(typeof input === 'string' ? input : input.toString())
        if (url.pathname.endsWith('/sync')) {
          return new Promise<Response>((_resolve, reject) => {
            const abort = () => reject(new DOMException('stopped', 'AbortError'))
            if (init?.signal?.aborted) abort()
            init?.signal?.addEventListener('abort', abort, { once: true })
          })
        }
        return Promise.resolve(json(200, {}))
      })

      store = createEspaceStore(
        { baseUrl: HS, userId: ME, deviceId: 'DEV', accessToken: 'token' },
        pendingSync,
        {
          cache: null,
          vaultIdb: idb,
          principal,
          activeChannelId: 'ch-general',
        }
      )
      void store.start()
      await vi.waitFor(() => {
        expect(store!.getTimeline(ROOM).map((m) => m.eventId)).toEqual([
          '$alice-cached',
          '$bob-reply-cached',
        ])
      })

      // Block Alice and stop in the same turn before any /sync completes.
      store.setWorkspaceContext({ blocked: blocking([ALICE]) })
      store.stop(status)

      const timeline = store.getTimeline(ROOM)
      if (status === 'signed-out') {
        expect(timeline).toEqual([])
      } else {
        expect(timeline.map((m) => m.eventId)).toEqual(['$bob-reply-cached'])
        expect(timeline[0]?.body).toBe('Visible answer')
        expect(timeline[0]?.reactions).toEqual([])
        expect(timeline[0]?.pollResponses).toEqual({ [BOB]: [1] })
      }
      expect(JSON.stringify(timeline)).not.toMatch(/secret cached words|Blocked cached message/)
    }
  )
})
