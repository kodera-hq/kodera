// @vitest-environment node
import { afterEach, describe, expect, it, vi } from 'vitest'
import { createRoomEpochHandoff, ROOM_EXPORT_LABELS } from './collab-crypto-handoff.worker'
import {
  createConfidentialCollabCipher,
  createConfidentialCollabCipherFromPort,
} from './collab-crypto-client'
import { createConfidentialMediaSession } from './media-crypto-client'
import {
  createCollabCryptoSession,
  createCollabCryptoSessionPort,
  hostCollabCryptoSession,
} from './collab-crypto.worker'
import {
  createMediaCryptoSessionPort,
  hostMediaCryptoSession,
  createSFrameMediaSession,
  decodeSFrameHeader,
} from './media-crypto.worker'

const collab = { scopeKey: 'workspace-test', documentId: 'page-test', epoch: 7, senderClientId: 11 }
const media = { roomId: 'room-test', epoch: 7, participantIdentity: 'participant-one' }
const body = () => new Uint8Array([0, 2, 55, 66])
const cleanups: (() => void)[] = []
afterEach(() => {
  for (const close of cleanups.splice(0).reverse()) close()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})
function fixture() {
  let epoch = 7
  const outputs: Uint8Array[] = []
  const exportSecret = vi.fn((label: string) => {
    const output = new Uint8Array(32).fill(epoch + (label === ROOM_EXPORT_LABELS.collab ? 10 : 20))
    outputs.push(output)
    return output
  })
  const onClose = vi.fn()
  const handoff = createRoomEpochHandoff(
    { epoch: () => epoch, exportSecret },
    media.roomId,
    collab.scopeKey,
    onClose
  )
  cleanups.push(handoff.close)
  return {
    handoff,
    onClose,
    outputs,
    exportSecret,
    setEpoch: (next: number) => {
      epoch = next
    },
  }
}
function collabClient(handoff: ReturnType<typeof createRoomEpochHandoff>, senderClientId: number) {
  const context = { ...collab, senderClientId }
  const client = createConfidentialCollabCipherFromPort(
    context,
    createCollabCryptoSessionPort(context, handoff.attachCollab(context))
  )
  cleanups.push(client.close)
  return client
}

function attachDelayed(
  handoff: ReturnType<typeof createRoomEpochHandoff>,
  purpose: 'collab' | 'media'
) {
  const port = purpose === 'collab' ? handoff.attachCollab(collab) : handoff.attachMedia(media)
  cleanups.push(() => port.close())
  return port
}
function startDelayedHost(purpose: 'collab' | 'media', port: MessagePort) {
  const channel = new MessageChannel()
  const events: unknown[] = []
  channel.port1.onmessage = (event) => events.push(event.data)
  channel.port1.start()
  const close =
    purpose === 'collab'
      ? hostCollabCryptoSession(channel.port2, port, collab)
      : hostMediaCryptoSession(channel.port2, port, media).close
  cleanups.push(close, () => channel.port1.close())
  return events
}

describe('native room epoch handoff', () => {
  it('uses separate exports and transferable allocations, rotates both workers, and exposes only public control', async () => {
    const { handoff, outputs, exportSecret, setEpoch } = fixture()
    const transferred: ArrayBuffer[] = []
    const post = MessagePort.prototype.postMessage
    vi.spyOn(MessagePort.prototype, 'postMessage').mockImplementation(function (
      this: MessagePort,
      ...args: Parameters<MessagePort['postMessage']>
    ) {
      const message = args[0] as { secret?: Uint8Array }
      if (message.secret) transferred.push(message.secret.buffer as ArrayBuffer)
      return Reflect.apply(post, this, args)
    })
    const alice = collabClient(handoff, 11),
      bob = collabClient(handoff, 22)
    const { control, host } = createMediaCryptoSessionPort(media, handoff.attachMedia(media))
    cleanups.push(() => {
      host.close()
      control.close()
    })
    const events: unknown[] = []
    control.onmessage = (event) => events.push(event.data)
    control.start()
    await handoff.ready()
    await vi.waitFor(() => expect(alice.isActive() && bob.isActive()).toBe(true))
    expect(await bob.open(await alice.seal(body()))).toEqual(body())
    expect(exportSecret.mock.calls.map(([label]) => label)).toEqual([
      ROOM_EXPORT_LABELS.collab,
      ROOM_EXPORT_LABELS.collab,
      ROOM_EXPORT_LABELS.media,
    ])
    expect(outputs.every((output) => output.every((byte) => byte === 0))).toBe(true)
    expect(transferred).toHaveLength(3)
    expect(transferred.every((buffer) => buffer.byteLength === 0)).toBe(true)

    const encoded: Uint8Array[] = []
    let input!: ReadableStreamDefaultController<{ data: ArrayBuffer }>
    host.sdkMessage({ kind: 'enable', data: { enabled: true, local: true } })
    host.sdkMessage({
      kind: 'encode',
      data: {
        participantIdentity: media.participantIdentity,
        trackId: 'local-audio',
        readableStream: new ReadableStream({
          start(controller) {
            input = controller
          },
        }),
        writableStream: new WritableStream<{ data: ArrayBuffer }>({
          write(frame) {
            encoded.push(new Uint8Array(frame.data))
          },
        }),
      },
    })
    input.enqueue({ data: body().buffer })
    await vi.waitFor(() => expect(encoded).toHaveLength(1))
    expect(decodeSFrameHeader(encoded[0]!).header.epoch).toBe(7)
    const remote = createSFrameMediaSession(
      { ...media, participantIdentity: 'remote' },
      new Uint8Array(32).fill(27)
    )
    cleanups.push(remote.close)
    expect(await remote.open(encoded[0]!, 'audio', media.participantIdentity)).toEqual(body())

    const late = await alice.seal(body())
    setEpoch(8)
    await handoff.publish(false)
    await vi.waitFor(() => expect(alice.epoch === 8 && bob.epoch === 8).toBe(true))
    expect(await bob.open(late)).toEqual(body())
    expect(await bob.open(await alice.seal(body()))).toEqual(body())
    input.enqueue({ data: body().buffer })
    await vi.waitFor(() => expect(encoded).toHaveLength(2))
    expect(decodeSFrameHeader(encoded[1]!).header.epoch).toBe(8)
    await remote.rotateEpochKey(8, new Uint8Array(32).fill(28))
    expect(await remote.open(encoded[1]!, 'audio', media.participantIdentity)).toEqual(body())
    expect(events).toContainEqual({ kind: 'epoch-rotated', epoch: 8 })
    expect(JSON.stringify(events)).not.toMatch(/secret|epoch-key|participant-one/)
    expect(outputs.every((output) => output.every((byte) => byte === 0))).toBe(true)
    expect(transferred.every((buffer) => buffer.byteLength === 0)).toBe(true)
    // A Pages destroy/quarantine closes only its own port; media and other pages rotate on.
    alice.close()
    setEpoch(9)
    await handoff.publish(false)
    await vi.waitFor(() => expect(bob.epoch).toBe(9))
    const peer = createCollabCryptoSession(
      { ...collab, epoch: 9, senderClientId: 33 },
      new Uint8Array(32).fill(19)
    )
    cleanups.push(peer.close)
    expect(await peer.open(await bob.seal(body()))).toEqual(body())
    input.enqueue({ data: body().buffer })
    await vi.waitFor(() => expect(encoded).toHaveLength(3))
    await remote.rotateEpochKey(9, new Uint8Array(32).fill(29))
    expect(await remote.open(encoded[2]!, 'audio', media.participantIdentity)).toEqual(body())
    expect(handoff.isActive()).toBe(true)
    handoff.close()
    await vi.waitFor(() => expect(alice.isActive() || bob.isActive()).toBe(false))
    await vi.waitFor(() => expect(events).toContainEqual({ kind: 'closed' }))
  })

  it('fails closed on export refusal and sanitizes native errors while revoking installed consumers', async () => {
    const { handoff, exportSecret, setEpoch } = fixture()
    const client = collabClient(handoff, 11)
    await handoff.ready()
    exportSecret.mockImplementation(() => {
      throw new Error('private-native-sentinel')
    })
    setEpoch(8)
    await expect(handoff.publish(true)).rejects.toThrow('Room epoch handoff closed.')
    expect(handoff.isActive()).toBe(false)
    await vi.waitFor(() => expect(client.isActive()).toBe(false))
  })

  it('refuses mismatched rooms, unsafe contexts, rollback and duplicate epochs', async () => {
    const first = fixture()
    expect(() => first.handoff.attachMedia({ ...media, roomId: 'other' })).toThrow(
      'Room epoch handoff refused.'
    )
    expect(first.handoff.isActive()).toBe(true)
    expect(() => first.handoff.attachCollab({ ...collab, scopeKey: 'other' })).toThrow(
      'Room epoch handoff refused.'
    )
    expect(first.exportSecret).not.toHaveBeenCalled()
    for (const epoch of [6, 7]) {
      const f = fixture()
      f.setEpoch(epoch)
      await expect(f.handoff.publish(false)).rejects.toThrow('Room epoch handoff closed.')
      expect(f.handoff.isActive()).toBe(false)
    }
    const second = fixture()
    expect(() =>
      second.handoff.attachCollab({
        ...collab,
        get documentId(): string {
          throw new Error('accessor-sentinel')
        },
      })
    ).toThrow('Room epoch handoff refused.')
    expect(second.exportSecret).not.toHaveBeenCalled()
  })

  it('requires exact acknowledgements but allows a consumer to retire independently', async () => {
    const f = fixture()
    const healthy = collabClient(f.handoff, 11)
    const port = f.handoff.attachMedia(media)
    cleanups.push(() => port.close())
    port.onmessage = (event) => {
      const message = event.data as { secret?: Uint8Array }
      message.secret?.fill(0)
      if (message.secret) port.postMessage({ kind: 'epoch-installed', epoch: 8 })
    }
    port.start()
    port.postMessage({ kind: 'hello' })
    await expect(f.handoff.ready()).rejects.toThrow('Room epoch handoff consumer refused.')
    expect(f.handoff.isActive()).toBe(true)
    expect(await healthy.seal(body())).toBeInstanceOf(Uint8Array)
    const g = fixture()
    const client = collabClient(g.handoff, 11)
    await g.handoff.ready()
    client.close()
    g.setEpoch(8)
    await g.handoff.publish(false)
    expect(g.handoff.isActive()).toBe(true)
  })

  it('drops unknown frame epochs without requesting secrets or retiring any consumer', async () => {
    const f = fixture()
    const client = collabClient(f.handoff, 11)
    await f.handoff.ready()
    const future = createCollabCryptoSession(
      { ...collab, epoch: 8, senderClientId: 22 },
      new Uint8Array(32).fill(18)
    )
    cleanups.push(future.close)
    const early = await future.seal(body())
    await expect(client.open(early)).rejects.toMatchObject({
      name: 'CollabFrameDroppedError',
      code: 'epoch-unavailable',
    })
    expect(client.isActive() && f.handoff.isActive()).toBe(true)
    expect(f.exportSecret).toHaveBeenCalledTimes(1)
    f.setEpoch(8)
    await f.handoff.publish(false)
    expect(await client.open(early)).toEqual(body())
    expect(client.isActive()).toBe(true)
  })

  it('bounds hello separately from the ACK deadline without queuing a secret', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    try {
      const f = fixture()
      const port = f.handoff.attachMedia(media)
      cleanups.push(() => port.close())
      await vi.advanceTimersByTimeAsync(25000)
      expect(f.exportSecret).not.toHaveBeenCalled()
      expect(f.handoff.isActive()).toBe(true)
      const delivered = new Promise<void>((resolve) => {
        port.onmessage = (event) => {
          const message = event.data as { secret?: Uint8Array }
          if (message.secret) {
            message.secret.fill(0)
            resolve()
          }
        }
        port.start()
      })
      port.postMessage({ kind: 'hello' })
      await delivered
      expect(f.exportSecret).toHaveBeenCalledTimes(1)
      const installed = f.handoff.ready()
      let settled = false
      void installed.catch(() => {
        settled = true
      })
      const ready = expect(installed).rejects.toThrow('Room epoch handoff consumer refused.')
      await vi.advanceTimersByTimeAsync(9999)
      expect(settled).toBe(false)
      await vi.advanceTimersByTimeAsync(1)
      await ready
      expect(f.handoff.isActive()).toBe(true)
      expect(f.onClose).not.toHaveBeenCalled()
      f.handoff.close()
      f.handoff.close()
      expect(f.onClose).toHaveBeenCalledTimes(1)
      expect(f.exportSecret).toHaveBeenCalledTimes(1)
    } finally {
      vi.useRealTimers()
    }
  })

  it.each(['collab', 'media'] as const)(
    'retires a silent %s consumer at the hello deadline and unblocks readiness',
    async (purpose) => {
      const f = fixture()
      const healthy = collabClient(f.handoff, 22)
      await f.handoff.ready()
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      try {
        const port = attachDelayed(f.handoff, purpose)
        const ready = expect(f.handoff.ready()).rejects.toThrow(
          'Room epoch handoff consumer refused.'
        )
        await vi.advanceTimersByTimeAsync(29999)
        expect(f.exportSecret).toHaveBeenCalledTimes(1)
        await vi.advanceTimersByTimeAsync(1)
        await ready
        await f.handoff.ready()
        const events = startDelayedHost(purpose, port)
        await vi.waitFor(() => expect(events).toContainEqual({ kind: 'closed' }))
        expect(events).not.toContainEqual({ kind: 'ready' })
        expect(f.exportSecret).toHaveBeenCalledTimes(1)
        f.setEpoch(8)
        await f.handoff.publish(true)
        expect(await healthy.seal(body())).toBeInstanceOf(Uint8Array)
        expect(f.handoff.isActive()).toBe(true)
        expect(f.onClose).not.toHaveBeenCalled()
      } finally {
        vi.useRealTimers()
      }
    }
  )

  it.each(['collab', 'media'] as const)(
    'publishes removal immediately despite a silent %s consumer and revokes its late host',
    async (purpose) => {
      const f = fixture()
      const alice = collabClient(f.handoff, 11),
        bob = collabClient(f.handoff, 22)
      await f.handoff.ready()
      const old = await alice.seal(body())
      const port = attachDelayed(f.handoff, purpose)
      const ready = expect(f.handoff.ready()).rejects.toThrow(
        'Room epoch handoff consumer refused.'
      )
      f.setEpoch(8)
      await f.handoff.publish(true)
      await ready
      await f.handoff.ready()
      await vi.waitFor(() => expect(alice.epoch === 8 && bob.epoch === 8).toBe(true))
      await expect(bob.open(old)).rejects.toMatchObject({ code: 'epoch-unavailable' })
      expect(await bob.open(await alice.seal(body()))).toEqual(body())
      const events = startDelayedHost(purpose, port)
      await vi.waitFor(() => expect(events).toContainEqual({ kind: 'closed' }))
      expect(events).not.toContainEqual({ kind: 'ready' })
      expect(f.exportSecret).toHaveBeenCalledTimes(4)
      expect(f.handoff.isActive()).toBe(true)
    }
  )

  it.each(['collab', 'media'] as const)(
    'isolates a %s hello after native advancement even when the host awaits ready first',
    async (purpose) => {
      const f = fixture()
      const healthy = collabClient(f.handoff, 22)
      await f.handoff.ready()
      const port = attachDelayed(f.handoff, purpose)
      const ready = expect(f.handoff.ready()).rejects.toThrow(
        'Room epoch handoff consumer refused.'
      )
      f.setEpoch(8)
      const events = startDelayedHost(purpose, port)
      await ready
      await vi.waitFor(() => expect(events).toContainEqual({ kind: 'closed' }))
      expect(events).not.toContainEqual({ kind: 'ready' })
      expect(f.exportSecret).toHaveBeenCalledTimes(1)
      expect(healthy.isActive() && f.handoff.isActive()).toBe(true)
      await f.handoff.ready()
      await f.handoff.publish(true)
      await vi.waitFor(() => expect(healthy.epoch).toBe(8))
      expect(await healthy.seal(body())).toBeInstanceOf(Uint8Array)
      expect(f.onClose).not.toHaveBeenCalled()
    }
  )

  it('retires a slow initial installation instead of blocking member removal', async () => {
    const f = fixture()
    const healthy = collabClient(f.handoff, 22)
    await f.handoff.ready()
    const port = f.handoff.attachCollab(collab)
    const post = port.postMessage.bind(port)
    vi.spyOn(port, 'postMessage').mockImplementation((value: unknown) => {
      if ((value as { kind?: string }).kind !== 'epoch-installed') post(value)
    })
    const slow = createConfidentialCollabCipherFromPort(
      collab,
      createCollabCryptoSessionPort(collab, port)
    )
    cleanups.push(slow.close)
    const ready = expect(f.handoff.ready()).rejects.toThrow('Room epoch handoff consumer refused.')
    await vi.waitFor(() => expect(slow.isActive()).toBe(true))
    const old = await slow.seal(body())
    f.setEpoch(8)
    await f.handoff.publish(true)
    await ready
    await vi.waitFor(() => expect(slow.isActive()).toBe(false))
    await expect(slow.seal(body())).rejects.toThrow('Confidential collaboration closed.')
    await expect(healthy.open(old)).rejects.toMatchObject({ code: 'epoch-unavailable' })
    expect(await healthy.seal(body())).toBeInstanceOf(Uint8Array)
    expect(f.handoff.isActive()).toBe(true)
    expect(f.exportSecret).toHaveBeenCalledTimes(3)
  })

  it('erases an export if transfer fails and does not leak native buffer contents', async () => {
    const f = fixture()
    const port = f.handoff.attachCollab(collab)
    cleanups.push(() => port.close())
    const post = MessagePort.prototype.postMessage
    vi.spyOn(MessagePort.prototype, 'postMessage').mockImplementation(function (
      this: MessagePort,
      ...args: Parameters<MessagePort['postMessage']>
    ) {
      if ((args[0] as { secret?: unknown }).secret) throw new Error('transfer-sentinel')
      return Reflect.apply(post, this, args)
    })
    port.postMessage({ kind: 'hello' })
    await expect(f.handoff.ready()).rejects.toThrow('Room epoch handoff consumer refused.')
    expect(f.outputs).toHaveLength(1)
    expect(f.outputs[0]!.every((byte) => byte === 0)).toBe(true)
  })

  it('refuses premature/concurrent publication without revoking consumers and includes late attachments in ready', async () => {
    const f = fixture()
    const port = f.handoff.attachCollab(collab)
    cleanups.push(() => port.close())
    await expect(f.handoff.publish(false)).rejects.toThrow(
      'Room epoch handoff consumers not ready.'
    )
    const ready = f.handoff.ready()
    const other = f.handoff.attachMedia(media)
    cleanups.push(() => other.close())
    let readyDone = false
    void ready.then(() => {
      readyDone = true
    })
    const install = (p: MessagePort) => {
      p.onmessage = (event) => {
        const message = event.data as { secret?: Uint8Array; context: { epoch: number } }
        if (message.secret) {
          message.secret.fill(0)
          p.postMessage({ kind: 'epoch-installed', epoch: message.context.epoch })
        }
      }
      p.start()
      p.postMessage({ kind: 'hello' })
    }
    install(port)
    await vi.waitFor(() => expect(f.exportSecret).toHaveBeenCalledTimes(1))
    expect(readyDone).toBe(false)
    install(other)
    await ready
    f.setEpoch(8)
    const publish = f.handoff.publish(false)
    await expect(f.handoff.publish(false)).rejects.toThrow(
      'Room epoch handoff publication in progress.'
    )
    await publish
    expect(f.handoff.isActive()).toBe(true)
  })

  it('withdraws retiring consumers from an in-flight installation barrier', async () => {
    const f = fixture()
    const client = collabClient(f.handoff, 11)
    const port = f.handoff.attachMedia(media)
    cleanups.push(() => port.close())
    port.onmessage = (event) => {
      const message = event.data as {
        kind: string
        secret?: Uint8Array
        context: { epoch: number }
      }
      message.secret?.fill(0)
      if (message.kind === 'epoch-key') port.postMessage({ kind: 'epoch-installed', epoch: 7 })
      else port.postMessage({ kind: 'closed' })
    }
    port.start()
    port.postMessage({ kind: 'hello' })
    await f.handoff.ready()
    f.setEpoch(8)
    await f.handoff.publish(false)
    expect(f.handoff.isActive()).toBe(true)
    await vi.waitFor(() => expect(client.epoch).toBe(8))
    expect(await client.seal(body())).toBeInstanceOf(Uint8Array)
  })
  it.each([false, true])(
    'drops a seal spanning host rotation (memberRemoved=%s) and keeps serving',
    async (memberRemoved) => {
      const f = fixture()
      const alice = collabClient(f.handoff, 11),
        bob = collabClient(f.handoff, 22)
      await f.handoff.ready()
      let entered!: () => void, release!: () => void
      const started = new Promise<void>((resolve) => {
        entered = resolve
      })
      const blocked = new Promise<void>((resolve) => {
        release = resolve
      })
      const encrypt = crypto.subtle.encrypt.bind(crypto.subtle)
      vi.spyOn(crypto.subtle, 'encrypt').mockImplementationOnce(async (...args) => {
        const output = await encrypt(...args)
        entered()
        await blocked
        return output
      })
      const pending = expect(alice.seal(body())).rejects.toMatchObject({
        name: 'CollabFrameDroppedError',
        code: 'epoch-changed',
      })
      try {
        await started
        f.setEpoch(8)
        await f.handoff.publish(memberRemoved)
      } finally {
        release()
      }
      await pending
      expect(alice.isActive() && bob.isActive() && f.handoff.isActive()).toBe(true)
      expect(await bob.open(await alice.seal(body()))).toEqual(body())
    }
  )

  it.each(['retained', 'removed', 'expired'] as const)(
    'handles a decrypt spanning host rotation: %s',
    async (mode) => {
      let now = 0
      vi.spyOn(performance, 'now').mockImplementation(() => now)
      const f = fixture()
      const alice = collabClient(f.handoff, 11),
        bob = collabClient(f.handoff, 22)
      await f.handoff.ready()
      const sealed = await alice.seal(body())
      let entered!: () => void, release!: () => void, plaintext!: ArrayBuffer
      const started = new Promise<void>((resolve) => {
        entered = resolve
      })
      const blocked = new Promise<void>((resolve) => {
        release = resolve
      })
      const decrypt = crypto.subtle.decrypt.bind(crypto.subtle)
      vi.spyOn(crypto.subtle, 'decrypt').mockImplementationOnce(async (...args) => {
        plaintext = await decrypt(...args)
        entered()
        await blocked
        return plaintext
      })
      const pending = bob.open(sealed)
      const checked =
        mode === 'retained'
          ? expect(pending).resolves.toEqual(body())
          : expect(pending).rejects.toMatchObject({
              name: 'CollabFrameDroppedError',
              code: 'epoch-changed',
            })
      try {
        await started
        f.setEpoch(8)
        await f.handoff.publish(mode === 'removed')
        if (mode === 'expired') now = 2000
      } finally {
        release()
      }
      await checked
      if (mode !== 'retained')
        expect(new Uint8Array(plaintext).every((byte) => byte === 0)).toBe(true)
      expect(alice.isActive() && bob.isActive() && f.handoff.isActive()).toBe(true)
      expect(await bob.open(await alice.seal(body()))).toEqual(body())
    }
  )

  it('drops frames outside the grace window but still closes the offending consumer on current-epoch integrity failure', async () => {
    let now = 0
    vi.spyOn(performance, 'now').mockImplementation(() => now)
    const f = fixture()
    const alice = collabClient(f.handoff, 11),
      bob = collabClient(f.handoff, 22)
    await f.handoff.ready()
    const old = await alice.seal(body())
    f.setEpoch(8)
    await f.handoff.publish(false)
    now = 2000
    await expect(bob.open(old)).rejects.toMatchObject({
      name: 'CollabFrameDroppedError',
      code: 'epoch-unavailable',
    })
    const sealed = await alice.seal(body())
    expect(await bob.open(sealed)).toEqual(body())
    const corrupt = await alice.seal(body())
    corrupt[corrupt.length - 1] = corrupt[corrupt.length - 1]! ^ 1
    await expect(bob.open(corrupt)).rejects.toThrow('Confidential collaboration closed.')
    expect(bob.isActive()).toBe(false)
    expect(alice.isActive() && f.handoff.isActive()).toBe(true)
    f.setEpoch(9)
    await f.handoff.publish(false)
    expect(await alice.seal(body())).toBeInstanceOf(Uint8Array)
  })
  it('lets real client factories notify the producer before terminating their worker', async () => {
    const workers: WorkerHarness[] = []
    class WorkerHarness {
      notified = false
      terminate = vi.fn(() => {
        expect(this.notified).toBe(true)
      })
      constructor(readonly url: URL) {
        workers.push(this)
      }
      addEventListener() {}
      postMessage(message: {
        control: MessagePort
        epochPort: MessagePort
        context: typeof collab & typeof media
      }) {
        const post = message.epochPort.postMessage.bind(message.epochPort)
        vi.spyOn(message.epochPort, 'postMessage').mockImplementation((value: unknown) => {
          if ((value as { kind?: unknown }).kind === 'closed') this.notified = true
          post(value)
        })
        if (this.url.pathname.endsWith('/media-crypto.worker.ts')) {
          const host = hostMediaCryptoSession(message.control, message.epochPort, message.context)
          cleanups.push(host.close)
        } else {
          cleanups.push(
            hostCollabCryptoSession(message.control, message.epochPort, message.context)
          )
        }
      }
    }
    vi.stubGlobal('Worker', WorkerHarness)
    vi.stubGlobal('RTCRtpScriptTransform', function () {})
    const f = fixture()
    const healthy = collabClient(f.handoff, 22)
    const page = await createConfidentialCollabCipher(collab, f.handoff.attachCollab(collab))
    const call = await createConfidentialMediaSession(media, f.handoff.attachMedia(media), {
      protocol: 'sframe-v1',
    })
    cleanups.push(page.close, call.close)
    await f.handoff.ready()
    page.close()
    call.close()
    expect(workers.every((worker) => worker.terminate.mock.calls.length === 0)).toBe(true)
    await vi.waitFor(() =>
      expect(workers.every((worker) => worker.terminate.mock.calls.length === 1)).toBe(true)
    )
    f.setEpoch(8)
    await f.handoff.publish(false)
    expect(f.handoff.isActive() && healthy.isActive()).toBe(true)
    expect(await healthy.seal(body())).toBeInstanceOf(Uint8Array)
  })

  it('isolates a failed rotation transfer and still delivers the epoch to later consumers', async () => {
    const f = fixture()
    const failed = collabClient(f.handoff, 11),
      healthy = collabClient(f.handoff, 22)
    await f.handoff.ready()
    const post = MessagePort.prototype.postMessage
    vi.spyOn(MessagePort.prototype, 'postMessage').mockImplementation(function (
      this: MessagePort,
      ...args: Parameters<MessagePort['postMessage']>
    ) {
      const message = args[0] as { kind: string; context?: { senderClientId?: number } }
      if (message.kind === 'rotate-epoch-key' && message.context?.senderClientId === 11)
        throw new Error('transfer-sentinel')
      return Reflect.apply(post, this, args)
    })
    f.setEpoch(8)
    await expect(f.handoff.publish(false)).rejects.toThrow('Room epoch handoff consumer refused.')
    await vi.waitFor(() => {
      expect(failed.isActive()).toBe(false)
      expect(healthy.epoch).toBe(8)
    })
    expect(f.handoff.isActive()).toBe(true)
    expect(await healthy.seal(body())).toBeInstanceOf(Uint8Array)
    expect(f.outputs.every((output) => output.every((byte) => byte === 0))).toBe(true)
    f.setEpoch(9)
    await f.handoff.publish(false)
    expect(healthy.isActive()).toBe(true)
  })
  it('holds the publication barrier until a silent rotation consumer retires after an earlier failure', async () => {
    const f = fixture()
    const failed = collabClient(f.handoff, 11),
      healthy = collabClient(f.handoff, 22)
    const context = { ...collab, senderClientId: 33 }
    const port = f.handoff.attachCollab(context)
    const slow = createConfidentialCollabCipherFromPort(
      context,
      createCollabCryptoSessionPort(context, port)
    )
    cleanups.push(slow.close)
    await f.handoff.ready()
    const send = MessagePort.prototype.postMessage
    vi.spyOn(MessagePort.prototype, 'postMessage').mockImplementation(function (
      this: MessagePort,
      ...args: Parameters<MessagePort['postMessage']>
    ) {
      const message = args[0] as { kind: string; context?: { senderClientId?: number } }
      if (message.kind === 'rotate-epoch-key' && message.context?.senderClientId === 11)
        throw new Error('transfer-sentinel')
      if (message.kind === 'rotate-epoch-key' && message.context?.senderClientId === 33) return
      return Reflect.apply(send, this, args)
    })
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    try {
      f.setEpoch(8)
      let settled = false
      const publish = f.handoff.publish(true)
      void publish.then(
        () => {
          settled = true
        },
        () => {
          settled = true
        }
      )
      const checked = expect(publish).rejects.toThrow('Room epoch handoff consumer refused.')
      await vi.waitFor(() => expect(healthy.epoch === 8 && slow.epoch === 7).toBe(true))
      expect(settled).toBe(false)
      await expect(f.handoff.publish(true)).rejects.toThrow(
        'Room epoch handoff publication in progress.'
      )
      await vi.advanceTimersByTimeAsync(10000)
      await checked
      await vi.waitFor(() => expect(failed.isActive() || slow.isActive()).toBe(false))
      await expect(slow.seal(body())).rejects.toThrow('Confidential collaboration closed.')
      expect(healthy.isActive() && f.handoff.isActive()).toBe(true)
      f.setEpoch(9)
      await f.handoff.publish(true)
      expect(await healthy.seal(body())).toBeInstanceOf(Uint8Array)
    } finally {
      vi.useRealTimers()
    }
  })

  it('notifies the registry exactly once when native export refusal closes internally', async () => {
    const f = fixture()
    collabClient(f.handoff, 11)
    await f.handoff.ready()
    f.exportSecret.mockImplementation(() => {
      throw new Error('native-sentinel')
    })
    f.setEpoch(8)
    await expect(f.handoff.publish(false)).rejects.toThrow('Room epoch handoff closed.')
    expect(f.onClose).toHaveBeenCalledTimes(1)
    f.handoff.close()
    expect(f.onClose).toHaveBeenCalledTimes(1)
  })
})
