import * as decoding from 'lib0/decoding'
import * as encoding from 'lib0/encoding'
import * as sync from 'y-protocols/sync'
import * as Y from 'yjs'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiProblem, NetworkError } from '@/api/client'
import {
  CollabSessionController,
  computeSlowReconnectDelayMs,
  type WebSocketLike,
} from './collabSession'

class AdmissionSocket implements WebSocketLike {
  binaryType: BinaryType = 'arraybuffer'
  readyState = 0
  onopen: WebSocketLike['onopen'] = null
  onmessage: WebSocketLike['onmessage'] = null
  onclose: WebSocketLike['onclose'] = null
  onerror: WebSocketLike['onerror'] = null
  send = vi.fn()
  open() {
    this.readyState = 1
    this.onopen?.(new Event('open'))
  }
  receive(data: string | Uint8Array) {
    this.onmessage?.({ data } as MessageEvent)
  }
  close(code = 1000) {
    this.readyState = 3
    this.onclose?.({ code } as CloseEvent)
  }
}

const sessions: CollabSessionController[] = []
afterEach(() => {
  for (const controller of sessions.splice(0)) controller.destroy()
  vi.useRealTimers()
  vi.restoreAllMocks()
})

function ticketProblem(status: number): ApiProblem {
  return new ApiProblem({ type: null, status, title: 'Refused' })
}

function fixture(ydoc?: Y.Doc, confidential = false, role: 'viewer' | 'editor' = 'viewer') {
  if (confidential && ydoc === undefined) {
    ydoc = new Y.Doc()
    ydoc.clientID = 123
  }
  const sockets: AdmissionSocket[] = []
  const fetchSession = vi.fn(async () => ({
    wsUrl: 'wss://relay.invalid/documents/collab',
    token: 'ticket',
    expiresAt: '',
    role,
  }))
  const controller = new CollabSessionController({
    scopeKey: 'workspace',
    documentId: 'page',
    user: { id: 'member', name: 'Member' },
    enableOfflineBuffer: false,
    ...(confidential
      ? {
          confidential: {
            required: true as const,
            epoch: 7,
            cipher: {
              scopeKey: 'workspace',
              documentId: 'page',
              epoch: 7,
              senderClientId: 123,
              isActive: () => true,
              close: vi.fn(),
              seal: async () => new Uint8Array([75, 68, 69, 49, 1]),
              open: async () => {
                throw new Error('Invalid envelope')
              },
            },
          },
        }
      : {}),
    ...(ydoc ? { ydoc } : {}),
    fetchSession,
    webSocketFactory: () => {
      const socket = new AdmissionSocket()
      sockets.push(socket)
      return socket
    },
  })
  sessions.push(controller)
  return { controller, sockets, fetchSession }
}

function serverFrame(kind: number) {
  const doc = new Y.Doc()
  const encoder = encoding.createEncoder()
  encoding.writeVarUint(encoder, 0)
  if (kind === sync.messageYjsSyncStep1) {
    sync.writeSyncStep1(encoder, doc)
  } else {
    encoding.writeVarUint(encoder, kind)
    encoding.writeVarUint8Array(encoder, Y.encodeStateAsUpdate(doc))
  }
  doc.destroy()
  return encoding.toUint8Array(encoder)
}

/** The `online` listeners the sessions of a test hold on `window`. */
function trackOnlineListeners() {
  const held = new Set<unknown>()
  const add = window.addEventListener.bind(window)
  const remove = window.removeEventListener.bind(window)
  vi.spyOn(window, 'addEventListener').mockImplementation(
    (type: string, listener: EventListenerOrEventListenerObject) => {
      if (type === 'online') held.add(listener)
      add(type, listener)
    }
  )
  vi.spyOn(window, 'removeEventListener').mockImplementation(
    (type: string, listener: EventListenerOrEventListenerObject) => {
      if (type === 'online') held.delete(listener)
      remove(type, listener)
    }
  )
  return held
}

/** Lets the slow wait pass: never under 15 seconds, never over 30. */
async function passSlowWait(value: ReturnType<typeof fixture>) {
  const fetches = value.fetchSession.mock.calls.length
  await vi.advanceTimersByTimeAsync(14_999)
  expect(value.fetchSession).toHaveBeenCalledTimes(fetches)
  await vi.advanceTimersByTimeAsync(15_001)
  expect(value.fetchSession).toHaveBeenCalledTimes(fetches + 1)
}

const delays = [500, 1000, 2000, 4000, 8000, 8000]
/** An outage longer than the six fast tries: they are all spent, then the slow ones go on. */
async function outlastFastRetries(value: ReturnType<typeof fixture>) {
  const initialFetches = value.fetchSession.mock.calls.length
  for (const [index, delay] of delays.entries()) {
    const socket = value.sockets.at(-1)!
    if (socket.readyState !== 1) {
      socket.open()
      expect(value.controller.getSnapshot().status).not.toBe('synced')
    }
    socket.close(1013)
    expect(value.controller.getSnapshot().reconnectAttempt).toBe(index + 1)
    await vi.advanceTimersByTimeAsync(delay - 1)
    expect(value.fetchSession).toHaveBeenCalledTimes(initialFetches + index)
    await vi.advanceTimersByTimeAsync(1)
    expect(value.fetchSession).toHaveBeenCalledTimes(initialFetches + index + 1)
  }
  for (let slowRetry = 0; slowRetry < 3; slowRetry++) {
    value.sockets.at(-1)!.open()
    value.sockets.at(-1)!.close(1013)
    expect(value.controller.getSnapshot()).toMatchObject({
      status: 'offline-buffered',
      reconnectAttempt: delays.length + slowRetry + 1,
    })
    await passSlowWait(value)
  }
}

describe('admission and reconnect budgets', () => {
  it.each([false, true])(
    'backs off upgrades closed with 1013 before admission and slows down after six retries (confidential=%s)',
    async (confidential) => {
      vi.useFakeTimers()
      const value = fixture(undefined, confidential)
      await value.controller.connect()
      await outlastFastRetries(value)
    }
  )

  it('waits at most 30 seconds between slow retries, jittered between half and all of it', () => {
    expect(computeSlowReconnectDelayMs(6, 500, () => 0)).toBe(15_000)
    expect(computeSlowReconnectDelayMs(6, 500, () => 1)).toBe(30_000)
    expect(computeSlowReconnectDelayMs(1_000, 500, () => 0.5)).toBe(22_500)
  })

  it.each([1001, 1005, 1006, 1011, 1012, 1013])(
    'syncs again, without reopening the document, after more than six closes with %i',
    async (code) => {
      vi.useFakeTimers()
      const { controller, sockets } = fixture(undefined, false, 'editor')
      await controller.connect()
      sockets[0]!.open()
      sockets[0]!.receive(serverFrame(sync.messageYjsSyncStep2))
      for (let outage = 0; outage < 10; outage++) {
        sockets.at(-1)!.close(code)
        await vi.advanceTimersByTimeAsync(30_000)
        expect(sockets).toHaveLength(outage + 2)
      }
      controller.ydoc.getText('body').insert(0, 'Typed during the outage')
      const socket = sockets.at(-1)!
      socket.open()
      socket.receive(serverFrame(sync.messageYjsSyncStep2))
      expect(controller.getSnapshot()).toMatchObject({ status: 'synced', reconnectAttempt: 0 })
      socket.send.mockClear()
      socket.receive(serverFrame(sync.messageYjsSyncStep1))
      const reply = decoding.createDecoder(socket.send.mock.calls[0]![0] as Uint8Array)
      decoding.readVarUint(reply)
      expect(decoding.readVarUint(reply)).toBe(sync.messageYjsSyncStep2)
      const server = new Y.Doc()
      Y.applyUpdate(server, decoding.readVarUint8Array(reply))
      expect(server.getText('body').toString()).toBe('Typed during the outage')
      server.destroy()
    }
  )

  it.each([
    { confidential: false, failure: 'an unreachable network', error: new NetworkError(undefined) },
    { confidential: true, failure: 'an unreachable network', error: new NetworkError(undefined) },
    { confidential: false, failure: 'a 503', error: ticketProblem(503) },
    { confidential: true, failure: 'a 503', error: ticketProblem(503) },
  ])(
    'connects again after more than six ticket requests met $failure (confidential=$confidential)',
    async ({ confidential, error }) => {
      vi.useFakeTimers()
      const { controller, sockets, fetchSession } = fixture(undefined, confidential)
      await controller.connect()
      sockets[0]!.open()
      fetchSession.mockRejectedValue(error)
      sockets[0]!.close(1006)
      await vi.advanceTimersByTimeAsync(5 * 60_000)
      expect(fetchSession.mock.calls.length).toBeGreaterThan(8)
      expect(controller.getSnapshot().status).toBe('offline-buffered')
      expect(sockets).toHaveLength(1)
      fetchSession.mockReset()
      fetchSession.mockResolvedValue({
        wsUrl: 'wss://relay.invalid/documents/collab',
        token: 'ticket',
        expiresAt: '',
        role: 'viewer',
      })
      await vi.advanceTimersByTimeAsync(30_000)
      expect(sockets).toHaveLength(2)
    }
  )

  it('still quarantines a confidential session whose ticket is refused', async () => {
    const { controller, fetchSession } = fixture(undefined, true)
    fetchSession.mockRejectedValue(ticketProblem(401))
    await controller.connect()
    expect(controller.getSnapshot().status).toBe('forbidden')
  })

  it.each([1002, 1003, 1007, 1008, 1009])(
    'stops for good after six retries of a refusal closed with %i, even when back online',
    async (code) => {
      vi.useFakeTimers()
      const listeners = trackOnlineListeners()
      const baseline = vi.getTimerCount()
      const { controller, sockets, fetchSession } = fixture()
      await controller.connect()
      for (const delay of delays) {
        sockets.at(-1)!.open()
        sockets.at(-1)!.close(code)
        await vi.advanceTimersByTimeAsync(delay)
      }
      expect(fetchSession).toHaveBeenCalledTimes(7)
      sockets.at(-1)!.open()
      sockets.at(-1)!.close(code)
      expect(controller.getSnapshot()).toMatchObject({
        status: 'offline-buffered',
        reconnectAttempt: 6,
      })
      expect(listeners.size).toBe(0)
      expect(vi.getTimerCount()).toBe(baseline + 1) // The awareness heartbeat alone.
      window.dispatchEvent(new Event('online'))
      await vi.advanceTimersByTimeAsync(10 * 60_000)
      expect(fetchSession).toHaveBeenCalledTimes(7)
    }
  )

  it('stops for good after six retries of a refused ticket', async () => {
    vi.useFakeTimers()
    const { controller, fetchSession } = fixture()
    fetchSession.mockRejectedValue(ticketProblem(401))
    await controller.connect()
    await vi.advanceTimersByTimeAsync(10 * 60_000)
    window.dispatchEvent(new Event('online'))
    await vi.advanceTimersByTimeAsync(10 * 60_000)
    expect(fetchSession).toHaveBeenCalledTimes(7)
    expect(controller.getSnapshot().status).toBe('offline-buffered')
  })

  it('does not count a long outage against the retries of a policy close', async () => {
    vi.useFakeTimers()
    const { controller, sockets } = fixture()
    await controller.connect()
    const closeAndWait = async (code: number) => {
      sockets.at(-1)!.open()
      sockets.at(-1)!.close(code)
      await vi.advanceTimersByTimeAsync(30_000)
    }
    for (let outage = 0; outage < 8; outage++) await closeAndWait(1013)
    expect(sockets).toHaveLength(9)
    for (let refusal = 0; refusal < 6; refusal++) await closeAndWait(1008)
    expect(sockets).toHaveLength(15)
    await closeAndWait(1008)
    await vi.advanceTimersByTimeAsync(10 * 60_000)
    expect(sockets).toHaveLength(15)
  })

  it('exhausts six retries when the relay repeatedly refuses the buffered SyncStep2', async () => {
    vi.useFakeTimers()
    const { controller, sockets, fetchSession } = fixture(undefined, false, 'editor')
    const diagram = new Y.XmlElement('diagramBlock')
    diagram.setAttribute('source', 'x'.repeat(513))
    controller.ydoc.getXmlFragment('content').push([diagram])
    await controller.connect()
    for (let attempt = 0; attempt <= delays.length; attempt++) {
      const socket = sockets.at(-1)!
      socket.open()
      socket.receive(serverFrame(sync.messageYjsSyncStep2))
      expect(controller.getSnapshot().reconnectAttempt).toBe(attempt)
      socket.send.mockClear()
      socket.receive(serverFrame(sync.messageYjsSyncStep1))
      expect(socket.send).toHaveBeenCalledTimes(1)
      const reply = decoding.createDecoder(socket.send.mock.calls[0]![0] as Uint8Array)
      expect(decoding.readVarUint(reply)).toBe(0)
      expect(decoding.readVarUint(reply)).toBe(sync.messageYjsSyncStep2)
      expect(Y.decodeUpdate(decoding.readVarUint8Array(reply)).structs.length).toBeGreaterThan(0)
      if (attempt > 0) {
        // A concurrent update before the relay judges our edit cannot acknowledge the diff.
        socket.receive(serverFrame(sync.messageYjsUpdate))
        expect(controller.getSnapshot().reconnectAttempt).toBe(attempt)
      }
      socket.close(1008)
      const delay = delays[attempt]
      if (delay !== undefined) {
        await vi.advanceTimersByTimeAsync(delay - 1)
        expect(fetchSession).toHaveBeenCalledTimes(attempt + 1)
        await vi.advanceTimersByTimeAsync(1)
        expect(fetchSession).toHaveBeenCalledTimes(attempt + 2)
      }
    }
    expect(controller.getSnapshot()).toMatchObject({
      status: 'offline-buffered',
      reconnectAttempt: 6,
    })
    await vi.advanceTimersByTimeAsync(60_000)
    expect(fetchSession).toHaveBeenCalledTimes(7)
  })

  it.each([sync.messageYjsSyncStep1, sync.messageYjsUpdate])(
    'restores the policy retry budget on a healthy server sync frame of kind %i',
    async (kind) => {
      vi.useFakeTimers()
      const { controller, sockets } = fixture(undefined, false, 'editor')
      await controller.connect()
      sockets[0]!.open()
      sockets[0]!.close(1008)
      await vi.advanceTimersByTimeAsync(500)
      if (kind === sync.messageYjsUpdate) controller.ydoc.getText('body').insert(0, 'Local edit')
      const socket = sockets[1]!
      socket.open()
      socket.receive(serverFrame(sync.messageYjsSyncStep2))
      expect(controller.getSnapshot().reconnectAttempt).toBe(1)
      socket.send.mockClear()
      socket.receive(serverFrame(sync.messageYjsSyncStep1))
      if (kind === sync.messageYjsUpdate) {
        const reply = decoding.createDecoder(socket.send.mock.calls[0]![0] as Uint8Array)
        decoding.readVarUint(reply)
        expect(decoding.readVarUint(reply)).toBe(sync.messageYjsSyncStep2)
        const echo = encoding.createEncoder()
        encoding.writeVarUint(echo, 0)
        sync.writeUpdate(echo, decoding.readVarUint8Array(reply))
        socket.receive(encoding.toUint8Array(echo))
      } else {
        expect(socket.send).not.toHaveBeenCalled()
      }
      expect(controller.getSnapshot()).toMatchObject({ status: 'synced', reconnectAttempt: 0 })
    }
  )

  it('restores the confidential retry budget on admission without document content', async () => {
    vi.useFakeTimers()
    const value = fixture(undefined, true)
    await value.controller.connect()
    for (const [index, delay] of [500, 1000, 2000].entries()) {
      value.sockets.at(-1)!.open()
      value.sockets.at(-1)!.close(index === 0 ? 1008 : 1013)
      await vi.advanceTimersByTimeAsync(delay)
    }
    const socket = value.sockets.at(-1)!
    socket.open()
    socket.receive(JSON.stringify({ type: 'admitted', confidential: true, epoch: 8 }))
    expect(value.controller.getSnapshot().reconnectAttempt).toBe(3)
    socket.receive(JSON.stringify({ type: 'admitted', confidential: true, epoch: 7 }))
    expect(value.controller.getSnapshot()).toMatchObject({ status: 'synced', reconnectAttempt: 0 })
    await outlastFastRetries(value)
  })

  it('restores the plaintext viewer retry budget after a 1008 close without SyncStep1', async () => {
    vi.useFakeTimers()
    const value = fixture(undefined, false, 'viewer')
    await value.controller.connect()
    value.sockets[0]!.open()
    value.sockets[0]!.close(1008)
    await vi.advanceTimersByTimeAsync(500)
    const socket = value.sockets[1]!
    socket.open()
    socket.receive(serverFrame(sync.messageYjsSyncStep2))
    expect(value.controller.getSnapshot()).toMatchObject({ status: 'synced', reconnectAttempt: 0 })
    await outlastFastRetries(value)
  })

  it.each([sync.messageYjsSyncStep2, sync.messageYjsUpdate])(
    'restores all six retries only after a valid server frame of sync kind %i',
    async (kind) => {
      vi.useFakeTimers()
      const value = fixture()
      await value.controller.connect()
      for (const delay of [500, 1000, 2000]) {
        value.sockets.at(-1)!.open()
        value.sockets.at(-1)!.close(1013)
        await vi.advanceTimersByTimeAsync(delay)
      }
      const socket = value.sockets.at(-1)!
      socket.open()
      socket.receive(new Uint8Array([0, kind, 100])) // Truncated update cannot reset the budget.
      socket.receive(JSON.stringify({ type: 'admitted', confidential: true, epoch: 7 }))
      expect(value.controller.getSnapshot().reconnectAttempt).toBe(3)
      socket.receive(serverFrame(kind))
      expect(value.controller.getSnapshot()).toMatchObject({
        status: 'synced',
        reconnectAttempt: 0,
      })
      socket.close(1013)
      await vi.advanceTimersByTimeAsync(499)
      expect(value.fetchSession).toHaveBeenCalledTimes(4)
      await vi.advanceTimersByTimeAsync(1)
      expect(value.fetchSession).toHaveBeenCalledTimes(5)
      value.sockets.at(-1)!.open()
      value.sockets.at(-1)!.receive(serverFrame(kind))
      await outlastFastRetries(value)
    }
  )
})

describe('the browser coming back online', () => {
  it('reconnects at once from a slow wait, then retries quickly if the network is not ready', async () => {
    vi.useFakeTimers()
    const listeners = trackOnlineListeners()
    const { controller, sockets, fetchSession } = fixture()
    await controller.connect()
    for (let outage = 0; outage < 8; outage++) {
      sockets.at(-1)!.close(1006)
      await vi.advanceTimersByTimeAsync(30_000)
    }
    sockets.at(-1)!.close(1006)
    expect(listeners.size).toBe(1)
    expect(fetchSession).toHaveBeenCalledTimes(9)

    window.dispatchEvent(new Event('online'))
    expect(fetchSession).toHaveBeenCalledTimes(10)
    expect(controller.getSnapshot().status).toBe('reconnecting')
    expect(listeners.size).toBe(0)
    await vi.advanceTimersByTimeAsync(0)
    expect(sockets).toHaveLength(10)

    sockets.at(-1)!.close(1006)
    await vi.advanceTimersByTimeAsync(1_000)
    expect(fetchSession).toHaveBeenCalledTimes(11)
    // The wait each attempt cut short never fires a second one.
    sockets.at(-1)!.open()
    sockets.at(-1)!.receive(serverFrame(sync.messageYjsSyncStep2))
    await vi.advanceTimersByTimeAsync(60_000)
    expect(fetchSession).toHaveBeenCalledTimes(11)
    expect(controller.getSnapshot().status).toBe('synced')
  })

  it('leaves a synced session alone', async () => {
    const { controller, sockets, fetchSession } = fixture()
    await controller.connect()
    sockets[0]!.open()
    sockets[0]!.receive(serverFrame(sync.messageYjsSyncStep2))
    window.dispatchEvent(new Event('online'))
    expect(fetchSession).toHaveBeenCalledTimes(1)
    expect(controller.getSnapshot().status).toBe('synced')
  })

  it('never revives a forbidden session', async () => {
    vi.useFakeTimers()
    const listeners = trackOnlineListeners()
    const { controller, sockets, fetchSession } = fixture()
    await controller.connect()
    sockets[0]!.close(1006)
    await vi.advanceTimersByTimeAsync(500)
    sockets[1]!.close(4403)
    expect(listeners.size).toBe(0)
    window.dispatchEvent(new Event('online'))
    await vi.advanceTimersByTimeAsync(60_000)
    expect(fetchSession).toHaveBeenCalledTimes(2)
    expect(controller.getSnapshot().status).toBe('forbidden')
  })

  it.each([1, 9])(
    'leaves no listener and no timer once destroyed after %i closes',
    async (closes) => {
      vi.useFakeTimers()
      const listeners = trackOnlineListeners()
      const baseline = vi.getTimerCount()
      const { controller, sockets, fetchSession } = fixture()
      await controller.connect()
      for (let close = 1; close < closes; close++) {
        sockets.at(-1)!.close(1013)
        await vi.advanceTimersByTimeAsync(30_000)
      }
      sockets.at(-1)!.close(1013)
      expect(listeners.size).toBe(1)
      controller.destroy()
      expect(listeners.size).toBe(0)
      expect(vi.getTimerCount()).toBe(baseline)
      window.dispatchEvent(new Event('online'))
      await vi.advanceTimersByTimeAsync(60_000)
      expect(fetchSession).toHaveBeenCalledTimes(closes)
    }
  )
})

describe('controller resource ownership', () => {
  it.each(['owned', 'supplied'] as const)(
    'releases awareness and reconnect timers exactly once with a %s document',
    async (ownership) => {
      vi.useFakeTimers()
      const baseline = vi.getTimerCount()
      const supplied = ownership === 'supplied' ? new Y.Doc() : undefined
      const value = fixture(supplied)
      const docDestroyed = vi.fn()
      const awarenessDestroyed = vi.fn()
      value.controller.ydoc.on('destroy', docDestroyed)
      value.controller.awareness.on('destroy', awarenessDestroyed)
      expect(vi.getTimerCount()).toBe(baseline + 1)
      await value.controller.connect()
      value.sockets[0]!.open()
      value.sockets[0]!.close(1013)
      expect(vi.getTimerCount()).toBe(baseline + 2)
      value.controller.destroy()
      value.controller.destroy()
      expect(awarenessDestroyed).toHaveBeenCalledTimes(1)
      expect(docDestroyed).toHaveBeenCalledTimes(ownership === 'owned' ? 1 : 0)
      expect(value.controller.ydoc.isDestroyed).toBe(ownership === 'owned')
      expect(vi.getTimerCount()).toBe(baseline)
      await vi.advanceTimersByTimeAsync(60_000)
      expect(value.fetchSession).toHaveBeenCalledTimes(1)
      if (supplied) {
        supplied.getText('body').insert(0, 'Still usable')
        expect(supplied.getText('body').toString()).toBe('Still usable')
        supplied.destroy()
      }
    }
  )
})
