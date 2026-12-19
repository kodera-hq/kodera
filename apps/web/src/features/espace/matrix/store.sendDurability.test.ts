// Real matrix-js-sdk integration proofs for send failure ownership, resendEvent txnId reuse,
// and poll relation pending-queue cleanup.

import { afterEach, describe, expect, it, vi } from 'vitest'
import { POLL_END_EVENT } from '../../polls/pollState'
import {
  createEspaceStore,
  getSendErrorClientTxnId,
  isTimelineFailedError,
  type EspaceStore,
} from './store'

const HS = 'https://matrix.acme.kodera.test'
const ROOM = '!general:matrix.acme.kodera.test'
const ME = '@me:matrix.acme.kodera.test'
const ALICE = '@alice:matrix.acme.kodera.test'

const json = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

const stores: EspaceStore[] = []
afterEach(() => {
  for (const store of stores.splice(0)) store.stop()
})

function makeHomeserver(
  onPut: (eventType: string, txnId: string, body: Record<string, unknown>) => Response
) {
  let syncs = 0
  let ts = Date.UTC(2026, 10, 2, 9, 0)
  const state = (
    id: string,
    type: string,
    content: Record<string, unknown>,
    key = '',
    sender = ME
  ) => ({ event_id: id, type, state_key: key, sender, origin_server_ts: ts++, content })

  return vi.fn<typeof fetch>(async (input, init) => {
    const url = new URL(String(input instanceof Request ? input.url : input))
    const path = decodeURIComponent(url.pathname)
    const method = init?.method ?? 'GET'
    if (path === '/_matrix/client/versions') return json(200, { versions: ['v1.11'] })
    if (path === '/_matrix/client/v3/capabilities') return json(200, { capabilities: {} })
    if (path === '/_matrix/client/v3/pushrules/') return json(200, { global: {} })
    if (method === 'POST' && path === `/_matrix/client/v3/user/${ME}/filter`) {
      return json(200, { filter_id: 'f' })
    }
    if (method === 'GET' && path === `/_matrix/client/v3/profile/${ME}`) return json(200, {})
    if (path === '/_matrix/client/v3/sync') {
      if (++syncs === 1) {
        return json(200, {
          next_batch: 's1',
          rooms: {
            join: {
              [ROOM]: {
                state: {
                  events: [
                    state('$create', 'm.room.create', { room_version: '10' }, '', ALICE),
                    state('$join-alice', 'm.room.member', { membership: 'join' }, ALICE, ALICE),
                    state('$join-me', 'm.room.member', { membership: 'join' }, ME, ME),
                    state('$power', 'm.room.power_levels', {
                      users: { [ALICE]: 100 },
                      users_default: 0,
                      events: {},
                    }),
                  ],
                },
                timeline: { events: [], limited: false },
                unread_notifications: { notification_count: 0, highlight_count: 0 },
              },
            },
          },
        })
      }
      return new Promise<Response>((_resolve, reject) => {
        const abort = () => reject(new DOMException('stopped', 'AbortError'))
        if (init?.signal?.aborted) abort()
        init?.signal?.addEventListener('abort', abort, { once: true })
      })
    }
    const putPrefix = `/_matrix/client/v3/rooms/${ROOM}/send/`
    if (method === 'PUT' && path.startsWith(putPrefix)) {
      const rest = path.slice(putPrefix.length)
      const slash = rest.indexOf('/')
      const eventType = rest.slice(0, slash)
      const txnId = rest.slice(slash + 1)
      return onPut(eventType, txnId, JSON.parse(String(init?.body)) as Record<string, unknown>)
    }
    throw new Error(`Unexpected request: ${method} ${path}`)
  })
}

async function startStore(
  onPut: (eventType: string, txnId: string, body: Record<string, unknown>) => Response
) {
  const store = createEspaceStore(
    { baseUrl: HS, userId: ME, deviceId: 'DEV', accessToken: 'at' },
    makeHomeserver(onPut),
    { cache: null }
  )
  stores.push(store)
  void store.start()
  await vi.waitFor(() => expect(store.getSnapshot().rooms.map((r) => r.roomId)).toContain(ROOM), {
    timeout: 4000,
  })
  return store
}

describe('EspaceStore real-SDK send durability and failure ownership', () => {
  it('marks HTTP 413 failures as timeline-owned and resends with the same clientTxnId via resendEvent', async () => {
    const seenTxnIds: string[] = []
    let attempt = 0
    const store = await startStore((_eventType, txnId) => {
      seenTxnIds.push(txnId)
      attempt += 1
      if (attempt === 1) {
        return json(413, { errcode: 'M_TOO_LARGE', error: 'Payload too large' })
      }
      return json(200, { event_id: '$delivered-1' })
    })

    let caught: unknown
    try {
      await store.send(ROOM, 'Hello world', {})
    } catch (error) {
      caught = error
    }

    expect(caught).toBeDefined()
    expect(isTimelineFailedError(caught)).toBe(true)
    const txnId = getSendErrorClientTxnId(caught)
    expect(txnId).toBeDefined()

    // Retrying through store.send with the same clientTxnId must route via resendEvent,
    // never throwing matrix-js-sdk's "addPendingEvent called on an event with known txnId".
    await expect(store.send(ROOM, 'Hello world', { clientTxnId: txnId })).resolves.toBeUndefined()
    expect(seenTxnIds).toEqual([txnId, txnId])
  })

  it('cancels rejected poll-end pending events so subsequent sends are not blocked', async () => {
    const delivered: string[] = []
    const store = await startStore((eventType, _txnId, body) => {
      if (eventType === POLL_END_EVENT) {
        return json(400, { errcode: 'M_UNKNOWN', error: 'Poll close refused' })
      }
      delivered.push(String(body.body ?? ''))
      return json(200, { event_id: `$msg-${delivered.length}` })
    })

    await expect(
      store.sendEvent(ROOM, POLL_END_EVENT, {
        'm.relates_to': { rel_type: 'm.reference', event_id: '$poll-1' },
      })
    ).rejects.toThrow()

    await expect(store.send(ROOM, 'Follow-up message', {})).resolves.toBeUndefined()
    expect(delivered).toEqual(['Follow-up message'])
  })

  it('allocates a fresh SDK txnId when retrying after store.cancel() so cancelled txnIds never loop', async () => {
    const seenTxnIds: string[] = []
    let attempt = 0
    const store = await startStore((_eventType, txnId) => {
      seenTxnIds.push(txnId)
      attempt += 1
      if (attempt === 1) {
        return json(400, { errcode: 'M_UNKNOWN', error: 'Transient poll rejection' })
      }
      return json(200, { event_id: '$poll-delivered' })
    })

    let caught: unknown
    try {
      await store.send(ROOM, 'Poll fallback', {})
    } catch (error) {
      caught = error
    }
    const cancelledTxnId = getSendErrorClientTxnId(caught)
    expect(cancelledTxnId).toBeDefined()

    // Cancel the failed pending event (as /poll rollback does); matrix-js-sdk still keeps
    // cancelledTxnId in Room.txnToEvent, so retrying must mint a fresh SDK txnId instead of throwing.
    store.cancel(ROOM, cancelledTxnId!)
    await expect(
      store.send(ROOM, 'Poll fallback', { clientTxnId: cancelledTxnId })
    ).resolves.toBeUndefined()
    expect(seenTxnIds).toHaveLength(2)
    expect(seenTxnIds[0]).toBe(cancelledTxnId)
    expect(seenTxnIds[1]).not.toBe(cancelledTxnId)
  })
})
