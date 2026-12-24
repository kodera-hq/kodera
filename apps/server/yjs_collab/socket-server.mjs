/** First-frame admission, current-policy emission fences and ephemeral room presence. */
import * as Y from 'yjs'
import { isIP } from 'node:net'
import { WebSocket, WebSocketServer } from 'ws'
import { Awareness, applyAwarenessUpdate, encodeAwarenessUpdate, removeAwarenessStates } from 'y-protocols/awareness'
import { createTransformServer } from './transform-http.mjs'
import { verify, bind, TicketRefused } from './tickets.mjs'
import {
  confidentialFrame,
  ConfidentialRefused,
  frame,
  snapshotFrame,
  storedVectorFrame,
  storedDiff,
  updateFrame,
  ViewerWrite,
} from './protocol.mjs'
import { Refused } from './engine.mjs'
import { LockBusy } from './store.mjs'
import { receive, awarenessFrame } from './presence.mjs'
const MAX_BUFFER = 2 * 1024 * 1024 + 32

function parseIpWords(raw = '') {
  const ip = String(raw).trim().split('%', 1)[0].toLowerCase()
  const ver = isIP(ip)
  if (ver === 4) {
    const octets = ip.split('.').map(n => Number(n))
    return { ver: 4, octets }
  }
  if (ver !== 6) return null
  const canonical = new URL(`http://[${ip}]/`).hostname.slice(1, -1)
  const [left, right = ''] = canonical.split('::')
  const head = left ? left.split(':') : []
  const tail = right ? right.split(':') : []
  const words = canonical.includes('::') ? [...head, ...Array(8 - head.length - tail.length).fill('0'), ...tail] : head
  const nums = words.map(word => parseInt(word, 16))
  if (nums.slice(0, 5).every(n => n === 0) && nums[5] === 65535) {
    return { ver: 4, octets: [nums[6] >> 8, nums[6] & 255, nums[7] >> 8, nums[7] & 255] }
  }
  return { ver: 6, nums }
}

function isInternalProxyPeer(parsed) {
  if (!parsed) return false
  if (parsed.ver === 4) {
    const [a, b] = parsed.octets
    return a === 127 || a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168)
  }
  const nums = parsed.nums
  if (nums.slice(0, 7).every(n => n === 0) && nums[7] === 1) return true
  return (nums[0] & 0xfe00) === 0xfc00
}

export function clientIpKey(address = '') {
  const parsed = parseIpWords(address)
  if (!parsed) return String(address).split('%', 1)[0].toLowerCase()
  if (parsed.ver === 4) return parsed.octets.join('.')
  return parsed.nums.slice(0, 4).map(n => n.toString(16)).join(':') + '::/64'
}

export function resolveUpgradeClientIp(remoteAddress = '', forwardedHeader = undefined) {
  const peer = parseIpWords(remoteAddress)
  if (!peer) return null
  if (!isInternalProxyPeer(peer)) return clientIpKey(remoteAddress)
  const rawForwarded = Array.isArray(forwardedHeader) ? forwardedHeader.join(',') : forwardedHeader
  if (typeof rawForwarded !== 'string' || !rawForwarded.trim()) return null
  const hops = rawForwarded.split(',').slice(-16).reverse()
  for (const hop of hops) {
    const parsedHop = parseIpWords(hop)
    if (!parsedHop) return null
    if (!isInternalProxyPeer(parsedHop)) return clientIpKey(hop)
  }
  return null
}

export function createCollabServer({
  key,
  store,
  origins,
  pollMilliseconds = 1000,
  awarenessAuthCacheMs = 2000,
  // Matches the four pooled database connections: more would only queue behind them.
  pollConcurrency = 4,
  maxConnections = 64,
  maxConnectionsPerOrg = Math.min(32, maxConnections),
  maxUnauthenticated = 24,
  maxUnauthenticatedPerIp = 2,
  maxRooms = 32,
  maxRoomsPerOrg = 16,
}) {
  const server = createTransformServer(key)
  const wss = new WebSocketServer({noServer: true, maxPayload: MAX_BUFFER, perMessageDeflate: false})
  const rooms = new Map(), connections = new Set()
  const unauthenticatedByIp = new Map()
  let unauthenticated = 0, pendingBytes = 0, polling = false
  function releaseAnonymous(socket) {
    if (!socket.anonymous) return
    socket.anonymous = false
    unauthenticated -= 1
    if (socket.clientIp !== null) {
      const count = unauthenticatedByIp.get(socket.clientIp) - 1
      if (count > 0) unauthenticatedByIp.set(socket.clientIp, count)
      else unauthenticatedByIp.delete(socket.clientIp)
    }
  }
  function close(socket, code = 4403, reason) {
    const label = reason ?? (code === 4401 ? 'ticket refused' : code === 1013 ? 'retry later' : 'operation refused')
    if (socket.readyState === WebSocket.OPEN) socket.close(code, label)
    if (!socket.forcedClose) {
      socket.forcedClose = setTimeout(() => socket.terminate(), 1000)
      socket.forcedClose.unref()
    }
  }
  function send(socket, bytes) {
    if (socket.readyState !== WebSocket.OPEN) return
    if (socket.bufferedAmount + bytes.byteLength > MAX_BUFFER) { close(socket, 1013);return }
    socket.send(bytes, {binary: true}, error => { if (error) close(socket, 1013) })
  }
  function failure(socket, error) {
    if (error instanceof TicketRefused) close(socket, error.code)
    else if (error instanceof ConfidentialRefused) close(socket, 4403)
    else if (error instanceof Refused) close(socket, 1008)
    else if (error instanceof LockBusy) close(socket, 1013, 'lock-busy')
    else close(socket, 1013)
  }
  // Not a refusal: the socket closes 1013, so the client backs off and retries with a new ticket.
  function requireOrganisationCapacity(organisation) {
    let admitted = 0
    for (const peer of connections) if (peer.claims?.organisation === organisation) admitted += 1
    if (admitted >= maxConnectionsPerOrg) throw new Error('organisation connection capacity reached')
  }
  async function emitAwareness(socket, work) {
    const now = performance.now()
    if (socket.authorizedAt !== undefined && now - socket.authorizedAt < awarenessAuthCacheMs) {
      return work()
    }
    const result = await store.emit(socket.claims, work)
    socket.authorizedAt = performance.now()
    return result
  }
  function roomFor(document, confidential = false, organisation = null) {
    let room = rooms.get(document)
    if (room) {
      if (room.confidential !== Boolean(confidential)) throw new TicketRefused(4403)
      return room
    }
    if (rooms.size >= maxRooms) throw new Error('room capacity reached')
    if (organisation !== null) {
      let orgRooms = 0
      for (const active of rooms.values()) {
        if (active.organisation === organisation) orgRooms += 1
      }
      if (orgRooms >= maxRoomsPerOrg) throw new Error('organisation room capacity reached')
    }
    if (confidential) {
      room = {
        organisation,
        confidential: true,
        doc: null,
        awareness: null,
        connections: new Set(),
        owners: new Map(),
        senders: new Map(),
        refreshing: false,
      }
      rooms.set(document, room)
      return room
    }
    const doc = new Y.Doc(), awareness = new Awareness(doc)
    awareness._checkInterval?.unref?.()
    awareness.setLocalState(null)
    room = {
      organisation,
      confidential: false,
      doc,
      awareness,
      connections: new Set(),
      owners: new Map(),
      senders: new Map(),
      refreshing: false,
      pendingAwareness: new Set(),
      flushingAwareness: false,
    }
    rooms.set(document, room)
    awareness.on('update', ({added, updated, removed}) => {
      for (const id of added) room.pendingAwareness.add(id)
      for (const id of updated) room.pendingAwareness.add(id)
      for (const id of removed) room.pendingAwareness.add(id)
      if (room.flushingAwareness) return
      room.flushingAwareness = true
      void (async () => {
        try {
          while (room.pendingAwareness.size > 0 && rooms.get(document) === room) {
            const changed = [...room.pendingAwareness]
            room.pendingAwareness.clear()
            const packet = awarenessFrame(encodeAwarenessUpdate(awareness, changed))
            for (const target of [...room.connections]) {
              if (target.readyState !== WebSocket.OPEN) continue
              try { await emitAwareness(target, () => send(target, packet)) } catch (error) { failure(target, error) }
            }
          }
        } finally {
          room.flushingAwareness = false
        }
      })().catch(() => {})
    })
    return room
  }
  function enqueueDelivery(socket, task) {
    const run = socket.deliveryChain.then(async () => {
      if (socket.readyState !== WebSocket.OPEN) return
      await task()
    })
    socket.deliveryChain = run.then(() => undefined, () => undefined)
    return run
  }
  function pushDownlinkHead(socket, seq) {
    const prev =
      socket.downlinkHeads.length > 0
        ? socket.downlinkHeads[socket.downlinkHeads.length - 1]
        : 0
    socket.downlinkHeads.push(Math.max(prev, seq))
  }
  function confidentialMarker(socket) {
    return {
      head: socket.storeHead,
      deliveredHead: socket.deliveredHead,
      snapshotEpoch: socket.deliveredSnapshotEpoch,
      snapshotBase: socket.deliveredSnapshotSeq,
      epochBootstrapped: socket.epochBootstrapped,
    }
  }
  function applyConfidentialDelivery(socket, payload) {
    const envelopes = payload.envelopes ?? []
    const head = payload.head ?? 0
    const base = payload.base ?? 0
    for (const envelope of envelopes) send(socket, envelope)
    const hasSnap = Boolean(payload.snapshotDelivered)
    if (hasSnap) {
      pushDownlinkHead(socket, base)
      socket.deliveredSnapshotEpoch = payload.snapshotEpoch ?? socket.claims?.epoch ?? null
      socket.deliveredSnapshotSeq = payload.snapshotBase ?? base
    }
    if (payload.epochBootstrapped !== undefined) {
      socket.epochBootstrapped = Boolean(payload.epochBootstrapped)
    }
    if (Array.isArray(payload.journalSeqs)) {
      for (const seq of payload.journalSeqs) pushDownlinkHead(socket, seq)
    } else {
      const nonSnapCount = envelopes.length - (hasSnap ? 1 : 0)
      const startSeq = Math.max(1, head - nonSnapCount + 1)
      for (let i = 0; i < nonSnapCount; i += 1) pushDownlinkHead(socket, startSeq + i)
    }
    socket.storeHead = head
    socket.deliveredHead = payload.deliveredHead !== undefined ? payload.deliveredHead : head
    socket.revision = payload.revision
  }
  async function refresh(socket) {
    if (!socket.claims || socket.readyState !== WebSocket.OPEN) return
    try {
      if (socket.claims.confidential) {
        await enqueueDelivery(socket, async () => {
          if (!socket.claims || socket.storeHead === null) return
          await store.deliver(
            socket.claims,
            payload => applyConfidentialDelivery(socket, payload),
            confidentialMarker(socket)
          )
        })
        return
      }
      await store.deliver(socket.claims, ({state, revision}) => {
        send(socket, updateFrame(state));socket.revision = revision
      }, socket.revision)
    } catch (error) {
      failure(socket, error)
    }
  }
  /** Relay one committed plaintext update, or the whole persisted state to a socket that missed an earlier revision. */
  async function relayUpdate(target, packet, revision) {
    if (target.revision >= revision) return
    if (target.revision === revision - 1) {
      await store.emit(target.claims, () => {
        // A concurrent refresh may have delivered this revision while the policy fence was acquired.
        if (target.revision !== revision - 1) return
        send(target, packet);target.revision = revision
      })
      return
    }
    await store.deliver(target.claims, ({state, revision: persisted}) => {
      send(target, updateFrame(state));target.revision = persisted
    }, target.revision)
  }
  async function pollConnections() {
    const pending = [...connections]
    let next = 0
    async function worker() { while (next < pending.length) await refresh(pending[next++]) }
    await Promise.all(Array.from({length: Math.min(pollConcurrency, pending.length)}, worker))
  }
  async function refreshRoom(document) {
    const room = rooms.get(document)
    if (!room || room.refreshing) return
    room.refreshing = true
    try { for (const socket of [...room.connections]) await refresh(socket) }
    finally { room.refreshing = false }
  }
  server.on('upgrade', (request, socket, head) => {
    const clientIp = resolveUpgradeClientIp(socket.remoteAddress, request.headers['x-forwarded-for'])
    if (request.url !== '/documents/collab' || typeof request.headers.origin !== 'string' || !origins.has(request.headers.origin) || connections.size >= maxConnections || unauthenticated >= maxUnauthenticated || (clientIp !== null && (unauthenticatedByIp.get(clientIp) ?? 0) >= maxUnauthenticatedPerIp)) {
      socket.end('HTTP/1.1 403 Forbidden\r\nConnection: close\r\nContent-Length: 0\r\n\r\n')
      return
    }
    try { wss.handleUpgrade(request, socket, head, webSocket => wss.emit('connection', webSocket, clientIp)) }
    catch { socket.destroy() }
  })
  wss.on('connection', (socket, clientIp) => {
    socket.clientIp = clientIp
    if (clientIp !== null) unauthenticatedByIp.set(clientIp, (unauthenticatedByIp.get(clientIp) ?? 0) + 1)
    connections.add(socket);unauthenticated += 1
    socket.claims = null;socket.presenceId = null;socket.revision = null;socket.storeHead = null;socket.deliveredHead = null
    socket.deliveredSnapshotEpoch = null;socket.deliveredSnapshotSeq = null;socket.epochBootstrapped = false
    socket.downlinkHeads = [];socket.deliveryChain = Promise.resolve()
    socket.confidentialSender = null;socket.confidentialSequences = new Map();socket.anonymous = true
    let chain = Promise.resolve(), queued = 0, window = performance.now(), frames = 0, bytes = 0, vectorFrames = 0
    const firstFrame = setTimeout(() => close(socket, 4401), 5000)
    socket.on('error', () => close(socket, 1013))
    socket.on('message', (data, binary) => {
      if (socket.readyState !== WebSocket.OPEN) return
      const now = performance.now()
      if (now - window >= 1000) { window = now;frames = 0;bytes = 0;vectorFrames = 0 }
      frames += 1;bytes += data.byteLength
      if (frames > 60 || bytes > 4 * 1024 * 1024 || queued >= 8 || pendingBytes + data.byteLength > 16 * 1024 * 1024) { close(socket, 1008);return }
      queued += 1;pendingBytes += data.byteLength
      chain = chain.then(async () => {
        if (socket.readyState !== WebSocket.OPEN) return
        if (!socket.claims) {
          if (binary || data.byteLength > 6144) throw new TicketRefused()
          let first
          try { first = JSON.parse(data.toString('utf8')) } catch { throw new TicketRefused() }
          if (!first || typeof first !== 'object' || Array.isArray(first)) throw new TicketRefused()
          const firstKeys = Object.getOwnPropertyNames(first).sort().join()
          let claims
          if (firstKeys === 'token,type' && first.type === 'auth') {
            claims = verify(first.token, key)
          } else if (firstKeys === 'document,organisation,token') {
            claims = verify(first.token, key)
            bind(claims, {organisation: first.organisation, document: first.document, role: claims.role})
          } else {
            throw new TicketRefused()
          }
          // Refuse a full organisation before it spends a ticket or a pooled database connection,
          // then again on admission, where the check and the claim are one synchronous step.
          requireOrganisationCapacity(claims.organisation)
          await enqueueDelivery(socket, () => store.admit(claims, payload => {
            if (socket.readyState !== WebSocket.OPEN) return
            requireOrganisationCapacity(claims.organisation)
            if ([...connections].filter(peer => peer.claims?.identity === claims.identity).length >= 4) {
              throw new Error('connection capacity reached')
            }
            const existingRoom = rooms.get(claims.document)
            if (existingRoom) {
              if (existingRoom.confidential !== Boolean(claims.confidential)) throw new TicketRefused(4403)
              if (existingRoom.connections.size >= 32) throw new Error('connection capacity reached')
            }
            const room = roomFor(claims.document, claims.confidential, claims.organisation)
            socket.claims = claims;socket.revision = payload.revision
            releaseAnonymous(socket);clearTimeout(firstFrame)
            room.connections.add(socket)
            socket.expiry = setTimeout(() => close(socket, 4401), Math.max(1, claims.expires * 1000 - Date.now()))
            if (claims.confidential) {
              applyConfidentialDelivery(socket, payload)
              // Admission must be observable even when there is no current-epoch content.
              const acknowledgement = JSON.stringify({type: 'admitted', confidential: true, epoch: claims.epoch})
              if (socket.readyState === WebSocket.OPEN) {
                socket.send(acknowledgement, {binary: false}, error => { if (error) close(socket, 1013) })
              }
              return
            }
            send(socket, snapshotFrame(payload.state))
            if (claims.role === 'editor') send(socket, storedVectorFrame(payload.state))
            if (room.awareness.getStates().size) send(socket, awarenessFrame(encodeAwarenessUpdate(room.awareness, [...room.awareness.getStates().keys()])))
          }))
          return
        }
        if (socket.claims.confidential) {
          if (!binary) {
            try {
              if (data.byteLength > 2 * 1024 * 1024 + 4096) throw new ConfidentialRefused('compact control frame too large')
              let cmd
              try { cmd = JSON.parse(data.toString('utf8')) } catch { throw new ConfidentialRefused('malformed confidential control frame') }
              if (
                !cmd ||
                typeof cmd !== 'object' ||
                Array.isArray(cmd) ||
                Object.getOwnPropertyNames(cmd).sort().join() !== 'snapshot,type,upToHead' ||
                cmd.type !== 'compact' ||
                typeof cmd.upToHead !== 'number' ||
                !Number.isSafeInteger(cmd.upToHead) ||
                cmd.upToHead < 0 ||
                typeof cmd.snapshot !== 'string' ||
                cmd.snapshot.length === 0
              ) {
                throw new ConfidentialRefused('invalid confidential control frame')
              }
              if (socket.claims.role !== 'editor') throw new ViewerWrite()
              if (socket.deliveredHead === null || cmd.upToHead > socket.deliveredHead) {
                throw new ConfidentialRefused('compaction cursor ahead of socket delivered head')
              }
              const snapshotBytes = new Uint8Array(Buffer.from(cmd.snapshot, 'base64'))
              const parsed = confidentialFrame(snapshotBytes, socket.claims.role, socket.claims.epoch)
              if (parsed.kind !== 3) throw new ConfidentialRefused('compact control requires kind=3 snapshot')
              await enqueueDelivery(socket, async () => {
                const compacted = await store.compact(socket.claims, cmd.upToHead, parsed.envelope, {
                  deliveredHead: socket.deliveredHead,
                })
                if (compacted?.compacted) {
                  socket.deliveredSnapshotEpoch = socket.claims.epoch
                  socket.deliveredSnapshotSeq = compacted.base
                  socket.deliveredHead = Math.max(socket.deliveredHead ?? 0, compacted.base)
                  socket.epochBootstrapped = true
                }
              })
              await refreshRoom(socket.claims.document)
              return
            } catch (error) {
              if (error instanceof ViewerWrite || error instanceof ConfidentialRefused) {
                await store.viewerRefusal(socket.claims)
                close(socket, 4403)
                return
              }
              throw error
            }
          }
          let message
          try {
            message = confidentialFrame(new Uint8Array(data), socket.claims.role, socket.claims.epoch)
            const room = rooms.get(socket.claims.document)
            if (!room || !room.confidential) throw new TicketRefused(4403)
            if (message.kind !== 3) {
              if (socket.confidentialSender === null) {
                const existingOwner = room.senders.get(message.sender)
                if (existingOwner && existingOwner !== socket) {
                  throw new ConfidentialRefused('duplicate confidential sender on active room')
                }
                socket.confidentialSender = message.sender
                room.senders.set(message.sender, socket)
              } else if (message.sender !== socket.confidentialSender) {
                throw new ConfidentialRefused('confidential sender mismatch on socket')
              }
              const prevKindSeq = socket.confidentialSequences.get(message.kind) ?? 0
              if (message.sequence <= prevKindSeq) {
                throw new ConfidentialRefused('confidential sequence must strictly increase')
              }
              socket.confidentialSequences.set(message.kind, message.sequence)
            }
          } catch (error) {
            if (error instanceof ViewerWrite || error instanceof ConfidentialRefused) {
              await store.viewerRefusal(socket.claims)
              close(socket, 4403)
              return
            }
            throw error
          }
          const room = rooms.get(socket.claims.document)
          if (!room) throw new TicketRefused(4403)
          if (message.kind === 3) {
            if (message.sequence < 1 || message.sequence > socket.downlinkHeads.length) {
              await store.viewerRefusal(socket.claims)
              close(socket, 4403)
              return
            }
            const upToHead = socket.downlinkHeads[message.sequence - 1]
            try {
              if (socket.deliveredHead === null || upToHead > socket.deliveredHead) {
                throw new ConfidentialRefused('compaction cursor ahead of socket delivered head')
              }
              await enqueueDelivery(socket, async () => {
                const compacted = await store.compact(socket.claims, upToHead, message.envelope, {
                  deliveredHead: socket.deliveredHead,
                })
                if (compacted?.compacted) {
                  socket.deliveredSnapshotEpoch = socket.claims.epoch
                  socket.deliveredSnapshotSeq = compacted.base
                  socket.deliveredHead = Math.max(socket.deliveredHead ?? 0, compacted.base)
                  socket.epochBootstrapped = true
                }
              })
              await refreshRoom(socket.claims.document)
            } catch (error) {
              if (error instanceof ViewerWrite || error instanceof ConfidentialRefused) {
                await store.viewerRefusal(socket.claims)
                close(socket, 4403)
                return
              }
              throw error
            }
            return
          }
          if (message.kind === 0) {
            const result = await store.update(socket.claims, message.envelope)
            const targets = [socket, ...[...room.connections].filter(peer => peer !== socket)]
            for (const target of targets) {
              if (target.readyState !== WebSocket.OPEN) continue
              const task = enqueueDelivery(target, async () => {
                if (!target.claims || target.storeHead === null || target.storeHead >= result.head) return
                if (target.storeHead === result.head - 1) {
                  await store.emit(target.claims, () => {
                    send(target, result.envelope)
                    pushDownlinkHead(target, result.head)
                    if (target.deliveredHead === target.storeHead) {
                      target.deliveredHead = result.head
                    }
                    target.storeHead = result.head
                    target.revision = result.revision
                  })
                  return
                }
                await store.deliver(
                  target.claims,
                  payload => applyConfidentialDelivery(target, payload),
                  confidentialMarker(target)
                )
              })
              if (target === socket) await task
              else await task.catch(error => failure(target, error))
            }
          } else {
            await store.emit(socket.claims, () => true)
            for (const target of [...room.connections]) {
              if (target === socket || target.readyState !== WebSocket.OPEN) continue
              try {
                await store.emit(target.claims, () => send(target, message.envelope))
              } catch (error) {
                failure(target, error)
              }
            }
          }
          return
        }
        if (!binary) throw new Refused('binary protocol frame required')
        let message
        try { message = frame(new Uint8Array(data), socket.claims.role) }
        catch (error) {
          if (error instanceof ViewerWrite) { await store.viewerRefusal(socket.claims);close(socket, 4403);return }
          throw error
        }
        const room = rooms.get(socket.claims.document)
        if (!room) throw new TicketRefused(4403)
        if (message.kind === 'vector') {
          vectorFrames += 1
          if (vectorFrames > 4) { close(socket, 1008);return }
          await store.deliver(socket.claims, ({state, revision}) => {
            send(socket, snapshotFrame(storedDiff(state, message.body)));socket.revision = revision
          })
        } else if (message.kind === 'update') {
          const result = await store.update(socket.claims, message.body)
          const packet = updateFrame(result.update)
          for (const target of [...room.connections]) {
            if (target.readyState !== WebSocket.OPEN) continue
            try { await relayUpdate(target, packet, result.revision) } catch (error) { failure(target, error) }
          }
        } else if (message.kind === 'awareness') {
          await emitAwareness(socket, () => applyAwarenessUpdate(room.awareness, receive(message.body, socket, room), socket))
        } else {
          await emitAwareness(socket, () => send(socket, awarenessFrame(encodeAwarenessUpdate(room.awareness, [...room.awareness.getStates().keys()]))))
        }
      }).catch(error => failure(socket, error)).finally(() => { queued -= 1;pendingBytes -= data.byteLength })
    })
    socket.on('close', () => {
      clearTimeout(firstFrame);clearTimeout(socket.expiry);clearTimeout(socket.forcedClose)
      connections.delete(socket)
      releaseAnonymous(socket)
      if (!socket.claims) return
      const room = rooms.get(socket.claims.document)
      if (!room) return
      room.connections.delete(socket)
      if (socket.confidentialSender !== null && room.senders.get(socket.confidentialSender) === socket) {
        room.senders.delete(socket.confidentialSender)
      }
      if (!room.confidential && socket.presenceId !== null) {
        room.owners.delete(socket.presenceId)
        removeAwarenessStates(room.awareness, [socket.presenceId], socket)
      }
      if (!room.connections.size) {
        rooms.delete(socket.claims.document)
        room.awareness?.destroy?.()
        room.doc?.destroy?.()
      }
    })
  })
  const poll = setInterval(() => {
    if (polling) return
    polling = true
    void pollConnections().finally(() => { polling = false })
  }, pollMilliseconds)
  poll.unref()
  return {
    server, wss, rooms,
    notify: document => refreshRoom(document),
    async shutdown() {
      clearInterval(poll)
      for (const socket of connections) socket.terminate()
      for (const room of rooms.values()) { room.awareness?.destroy?.();room.doc?.destroy?.() }
      rooms.clear()
      await new Promise(resolve => wss.close(resolve))
      server.closeAllConnections()
      await new Promise(resolve => server.close(resolve))
    },
  }
}
