// Private room-host composition. Never import into a document execution context.
import type { ConfidentialCollabContext } from './collab-crypto-client'
import type { ConfidentialMediaContext } from './media-crypto-client'
import { fields, integer, need, ownedBytes, text } from './crypto-session.worker-core'

export const ROOM_EXPORT_LABELS = Object.freeze({
  collab: 'kodera-docs-collab-v1',
  media: 'kodera-livekit-media-v1',
})
interface Room {
  epoch(): number
  exportSecret(domain: (typeof ROOM_EXPORT_LABELS)[keyof typeof ROOM_EXPORT_LABELS]): Uint8Array
}
type Context = ConfidentialCollabContext | ConfidentialMediaContext

/**
 * The trusted room host supplies the same roomId used to construct the native actor.
 * Call publish only after confirmed/accepted commits; close before revocation, rollback,
 * restore, or host retirement. Neither this handle nor the native actor crosses a port.
 */
export function createRoomEpochHandoff(room: Room, roomId: string) {
  text(roomId)
  let closed = false
  let epoch: number
  try {
    epoch = room.epoch()
    integer(epoch)
  } catch {
    throw new Error('Room epoch handoff closed.')
  }
  interface Consumer {
    port: MessagePort
    purpose: 'collab' | 'media'
    context: Context
    installed: Promise<void>
    pending?:
      | {
          epoch: number
          resolve: () => void
          reject: () => void
          timer: ReturnType<typeof setTimeout>
        }
      | undefined
  }
  const consumers = new Set<Consumer>()
  const close = () => {
    if (closed) return
    closed = true
    for (const consumer of consumers) {
      clearTimeout(consumer.pending?.timer)
      consumer.pending?.reject()
      consumer.pending = undefined
      try {
        consumer.port.postMessage({ kind: 'revoke' })
      } catch {
        /* Retirement remains final. */
      }
      consumer.port.close()
    }
    consumers.clear()
  }
  function send(consumer: Consumer, initial: boolean, memberRemoved: boolean): Promise<void> {
    let exported: Uint8Array | undefined
    let secret: Uint8Array<ArrayBuffer> | undefined
    try {
      need(!closed && !consumer.pending && room.epoch() === epoch)
      exported = room.exportSecret(ROOM_EXPORT_LABELS[consumer.purpose])
      secret = ownedBytes(exported, 32, 32)
      // Wipe the WASM-to-JS output before transferring our exactly sized allocation.
      exported.fill(0)
      need(room.epoch() === epoch && !closed)
      const installed = new Promise<void>((resolve, reject) => {
        consumer.pending = {
          epoch,
          resolve,
          reject: () => reject(new Error('Room epoch handoff closed.')),
          timer: setTimeout(close, 10000),
        }
      })
      // Attaching is synchronous; keep startup refusal handled until the host awaits publish.
      void installed.catch(() => undefined)
      consumer.installed = installed
      consumer.port.postMessage(
        {
          kind: initial ? 'epoch-key' : 'rotate-epoch-key',
          context: { ...consumer.context, epoch },
          secret,
          ...(initial && consumer.purpose === 'media' ? { protocol: 'sframe-v1' } : {}),
          ...(!initial ? { memberRemoved } : {}),
        },
        [secret.buffer]
      )
      return installed
    } catch {
      close()
      throw new Error('Room epoch handoff closed.')
    } finally {
      if (exported?.byteLength) exported.fill(0)
      if (secret?.byteLength) secret.fill(0)
    }
  }
  function attach(purpose: Consumer['purpose'], input: unknown): MessagePort {
    let channel: MessageChannel | undefined
    try {
      need(!closed && consumers.size < 32 && room.epoch() === epoch)
      const value = fields(
        input,
        purpose === 'collab'
          ? ['scopeKey', 'documentId', 'epoch', 'senderClientId']
          : ['roomId', 'epoch', 'participantIdentity']
      )
      integer(value.epoch)
      need(value.epoch === epoch)
      if (purpose === 'collab') {
        text(value.scopeKey)
        text(value.documentId)
        integer(value.senderClientId)
      } else {
        need(value.roomId === roomId)
        text(value.participantIdentity)
      }
      channel = new MessageChannel()
      const consumer: Consumer = {
        port: channel.port1,
        purpose,
        installed: Promise.resolve(),
        context: Object.freeze({ ...value }) as unknown as Context,
      }
      consumers.add(consumer)
      consumer.port.onmessage = (event: MessageEvent<unknown>) => {
        try {
          const reply = fields(event.data, ['kind', 'epoch'])
          need(
            !closed &&
              consumer.pending &&
              reply.kind === 'epoch-installed' &&
              reply.epoch === consumer.pending.epoch
          )
          clearTimeout(consumer.pending.timer)
          consumer.pending.resolve()
          consumer.pending = undefined
        } catch {
          close()
        }
      }
      consumer.port.onmessageerror = close
      consumer.port.start()
      send(consumer, true, false)
      return channel.port2
    } catch {
      channel?.port2.close()
      close()
      throw new Error('Room epoch handoff closed.')
    }
  }
  return Object.freeze({
    attachCollab: (context: ConfidentialCollabContext) => attach('collab', context),
    attachMedia: (context: ConfidentialMediaContext) => attach('media', context),
    ready: () =>
      Promise.all([...consumers].map((consumer) => consumer.installed)).then(() => {
        if (closed) throw new Error('Room epoch handoff closed.')
      }),
    async publish(memberRemoved: boolean): Promise<void> {
      try {
        need(!closed && typeof memberRemoved === 'boolean')
        // Drain initial/previous installation before exporting another epoch.
        need([...consumers].every((consumer) => !consumer.pending))
        const nextEpoch = room.epoch()
        integer(nextEpoch)
        need(nextEpoch > epoch)
        epoch = nextEpoch
        await Promise.all([...consumers].map((consumer) => send(consumer, false, memberRemoved)))
        need(!closed && room.epoch() === epoch)
      } catch {
        close()
        throw new Error('Room epoch handoff closed.')
      }
    },
    isActive: () => !closed,
    close,
  })
}
