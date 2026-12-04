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
class ConsumerHandoffError extends Error {
  constructor() {
    super('Room epoch handoff consumer refused.')
  }
}

/**
 * The trusted room host supplies the same roomId used to construct the native actor.
 * Call publish only after confirmed/accepted commits; close before revocation, rollback,
 * restore, or host retirement. Neither this handle nor the native actor crosses a port.
 */
export function createRoomEpochHandoff(
  room: Room,
  roomId: string,
  scopeKey: string,
  onClose: () => void = () => {}
) {
  text(roomId)
  text(scopeKey)
  let closed = false
  let publishing = false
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
    hello: boolean
    helloTimer: ReturnType<typeof setTimeout>
    installed: Promise<void>
    resolveInitial: () => void
    rejectInitial: (error: Error) => void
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
  const retire = (consumer: Consumer, failed = false) => {
    if (!consumers.has(consumer)) return
    consumers.delete(consumer)
    clearTimeout(consumer.helloTimer)
    clearTimeout(consumer.pending?.timer)
    // Normal retirement withdraws this consumer from any installation barrier.
    if (failed) {
      consumer.pending?.reject()
      consumer.rejectInitial(new ConsumerHandoffError())
      try {
        consumer.port.postMessage({ kind: 'revoke' })
      } catch {
        /* Port already lost. */
      }
    } else {
      consumer.pending?.resolve()
      consumer.resolveInitial()
    }
    consumer.pending = undefined
    consumer.port.onmessage = null
    consumer.port.onmessageerror = null
    consumer.port.close()
  }
  const close = () => {
    if (closed) return
    closed = true
    for (const consumer of consumers) {
      consumer.rejectInitial(new Error('Room epoch handoff closed.'))
      consumer.pending?.reject()
      try {
        consumer.port.postMessage({ kind: 'revoke' })
      } catch {
        /* Retirement remains final. */
      }
      retire(consumer)
    }
    onClose()
  }
  async function send(consumer: Consumer, initial: boolean, memberRemoved: boolean): Promise<void> {
    let delivery = false
    let exported: Uint8Array | undefined
    let secret: Uint8Array<ArrayBuffer> | undefined
    try {
      need(!closed && !consumer.pending && room.epoch() === epoch)
      exported = room.exportSecret(ROOM_EXPORT_LABELS[consumer.purpose])
      secret = ownedBytes(exported, 32, 32)
      // Wipe the WASM-to-JS output before transferring our exactly sized allocation.
      exported.fill(0)
      need(room.epoch() === epoch && !closed)
      delivery = true
      const installed = new Promise<void>((resolve, reject) => {
        consumer.pending = {
          epoch,
          resolve,
          reject: () =>
            reject(closed ? new Error('Room epoch handoff closed.') : new ConsumerHandoffError()),
          timer: setTimeout(() => retire(consumer, true), 10000),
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
      if (delivery && !closed) {
        retire(consumer, true)
        throw new ConsumerHandoffError()
      }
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
      need(!closed && !publishing && consumers.size < 32 && room.epoch() === epoch)
      const value = fields(
        input,
        purpose === 'collab'
          ? ['scopeKey', 'documentId', 'epoch', 'senderClientId']
          : ['roomId', 'epoch', 'participantIdentity']
      )
      integer(value.epoch)
      need(value.epoch === epoch)
      if (purpose === 'collab') {
        need(value.scopeKey === scopeKey)
        text(value.scopeKey)
        text(value.documentId)
        integer(value.senderClientId)
      } else {
        need(value.roomId === roomId)
        text(value.participantIdentity)
      }
      channel = new MessageChannel()
      let resolveInitial!: () => void, rejectInitial!: (error: Error) => void
      const installed = new Promise<void>((resolve, reject) => {
        resolveInitial = resolve
        rejectInitial = reject
      })
      void installed.catch(() => undefined)
      const consumer: Consumer = {
        port: channel.port1,
        purpose,
        hello: false,
        helloTimer: setTimeout(() => retire(consumer, true), 30000),
        installed,
        resolveInitial,
        rejectInitial,
        context: Object.freeze({ ...value }) as unknown as Context,
      }
      consumers.add(consumer)
      consumer.port.onmessage = (event: MessageEvent<unknown>) => {
        try {
          if (!consumers.has(consumer)) return
          const kind = (event.data as { kind?: unknown })?.kind
          if (kind === 'closed') {
            fields(event.data, ['kind'])
            retire(consumer)
            return
          }
          if (kind === 'hello') {
            fields(event.data, ['kind'])
            need(!consumer.hello)
            // A cold worker cannot install its original context after native advancement.
            // Withdraw only this consumer; the host will publish to the remaining workers.
            need(room.epoch() === epoch)
            clearTimeout(consumer.helloTimer)
            consumer.hello = true
            void send(consumer, true, false).then(resolveInitial, rejectInitial)
            return
          }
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
          retire(consumer, true)
        }
      }
      consumer.port.onmessageerror = () => retire(consumer, true)
      consumer.port.start()
      return channel.port2
    } catch {
      channel?.port2.close()
      throw new Error('Room epoch handoff refused.')
    }
  }
  return Object.freeze({
    attachCollab: (context: ConfidentialCollabContext) => attach('collab', context),
    attachMedia: (context: ConfidentialMediaContext) => attach('media', context),
    async ready(): Promise<void> {
      // Re-snapshot after every await: consumers can attach while earlier ones start.
      while (true) {
        const snapshot = [...consumers]
        await Promise.all(snapshot.map((consumer) => consumer.installed))
        if (closed) throw new Error('Room epoch handoff closed.')
        if (
          [...consumers].every(
            (consumer) => snapshot.includes(consumer) && consumer.hello && !consumer.pending
          )
        )
          return
      }
    },
    async publish(memberRemoved: boolean): Promise<void> {
      if (closed || typeof memberRemoved !== 'boolean') {
        throw new Error('Room epoch handoff refused.')
      }
      if (publishing) throw new Error('Room epoch handoff publication in progress.')
      let nextEpoch: number
      try {
        nextEpoch = room.epoch()
        integer(nextEpoch)
      } catch {
        close()
        throw new Error('Room epoch handoff closed.')
      }
      // An early call is local misuse, but lagging consumers cannot veto a native commit.
      if (
        nextEpoch === epoch &&
        [...consumers].some((consumer) => !consumer.hello || consumer.pending)
      )
        throw new Error('Room epoch handoff consumers not ready.')
      publishing = true
      try {
        need(nextEpoch > epoch)
        for (const consumer of consumers) {
          if (!consumer.hello || consumer.pending) retire(consumer, true)
        }
        epoch = nextEpoch
        const deliveries = await Promise.allSettled(
          [...consumers].map((consumer) => send(consumer, false, memberRemoved))
        )
        need(!closed && room.epoch() === epoch)
        if (deliveries.some((result) => result.status === 'rejected'))
          throw new ConsumerHandoffError()
      } catch (error) {
        if (error instanceof ConsumerHandoffError && !closed) throw error
        close()
      } finally {
        publishing = false
      }
      if (closed) throw new Error('Room epoch handoff closed.')
    },
    isActive: () => !closed,
    close,
  })
}
