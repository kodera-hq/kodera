import * as decoding from 'lib0/decoding'
import * as encoding from 'lib0/encoding'
import * as sync from 'y-protocols/sync'
import * as Y from 'yjs'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { CollabSessionController, type WebSocketLike } from './collabSession'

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
})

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

const delays = [500, 1000, 2000, 4000, 8000, 8000]
async function exhaust(value: ReturnType<typeof fixture>) {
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
  value.sockets.at(-1)!.open()
  value.sockets.at(-1)!.close(1013)
  expect(value.controller.getSnapshot()).toMatchObject({
    status: 'offline-buffered',
    reconnectAttempt: 6,
  })
  await vi.advanceTimersByTimeAsync(60_000)
  expect(value.fetchSession).toHaveBeenCalledTimes(initialFetches + 6)
}

describe('admission and reconnect budgets', () => {
  it.each([false, true])(
    'backs off upgrades closed with 1013 before admission and stops after six retries (confidential=%s)',
    async (confidential) => {
      vi.useFakeTimers()
      const value = fixture(undefined, confidential)
      await value.controller.connect()
      await exhaust(value)
    }
  )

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
    await exhaust(value)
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
    await exhaust(value)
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
      await exhaust(value)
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
