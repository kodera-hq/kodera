// @vitest-environment node
import { afterEach, describe, expect, it, vi } from 'vitest'
import { createRoomEpochHandoff, ROOM_EXPORT_LABELS } from './collab-crypto-handoff.worker'
import { createConfidentialCollabCipherFromPort } from './collab-crypto-client'
import { createCollabCryptoSession, createCollabCryptoSessionPort } from './collab-crypto.worker'
import {
  createMediaCryptoSessionPort,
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
})
function fixture() {
  let epoch = 7
  const outputs: Uint8Array[] = []
  const exportSecret = vi.fn((label: string) => {
    const output = new Uint8Array(32).fill(epoch + (label === ROOM_EXPORT_LABELS.collab ? 10 : 20))
    outputs.push(output)
    return output
  })
  const handoff = createRoomEpochHandoff({ epoch: () => epoch, exportSecret }, media.roomId)
  cleanups.push(handoff.close)
  return {
    handoff,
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
      'Room epoch handoff closed.'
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
    ).toThrow('Room epoch handoff closed.')
    expect(second.exportSecret).not.toHaveBeenCalled()
  })

  it('requires exact acknowledgements and revokes a room when a consumer retires', async () => {
    const f = fixture()
    const port = f.handoff.attachMedia(media)
    cleanups.push(() => port.close())
    port.onmessage = (event) => {
      const message = event.data as { secret?: Uint8Array }
      message.secret?.fill(0)
      port.postMessage({ kind: 'epoch-installed', epoch: 8 })
    }
    port.start()
    await expect(f.handoff.ready()).rejects.toThrow('Room epoch handoff closed.')
    const g = fixture()
    const client = collabClient(g.handoff, 11)
    await g.handoff.ready()
    client.close()
    await vi.waitFor(() => expect(g.handoff.isActive()).toBe(false))
  })

  it('fails closed on unknown frame epochs instead of requesting additional secrets', async () => {
    const f = fixture()
    const client = collabClient(f.handoff, 11)
    await f.handoff.ready()
    const future = createCollabCryptoSession(
      { ...collab, epoch: 8, senderClientId: 22 },
      new Uint8Array(32).fill(17)
    )
    cleanups.push(future.close)
    await expect(client.open(await future.seal(body()))).rejects.toThrow(
      'Confidential collaboration closed.'
    )
    await vi.waitFor(() => expect(f.handoff.isActive()).toBe(false))
    expect(f.exportSecret).toHaveBeenCalledTimes(1)
  })

  it('times out missing installation acknowledgements without another export', async () => {
    vi.useFakeTimers()
    try {
      const f = fixture()
      const port = f.handoff.attachMedia(media)
      cleanups.push(() => port.close())
      const ready = expect(f.handoff.ready()).rejects.toThrow('Room epoch handoff closed.')
      await vi.advanceTimersByTimeAsync(10000)
      await ready
      expect(f.handoff.isActive()).toBe(false)
      expect(f.exportSecret).toHaveBeenCalledTimes(1)
    } finally {
      vi.useRealTimers()
    }
  })

  it('erases an export if transfer fails and does not leak native buffer contents', () => {
    const f = fixture()
    vi.spyOn(MessagePort.prototype, 'postMessage').mockImplementation(() => {
      throw new Error('transfer-sentinel')
    })
    expect(() => f.handoff.attachCollab(collab)).toThrow('Room epoch handoff closed.')
    expect(f.outputs).toHaveLength(1)
    expect(f.outputs[0]!.every((byte) => byte === 0)).toBe(true)
  })
})
