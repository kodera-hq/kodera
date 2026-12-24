import test from 'node:test'
import assert from 'node:assert/strict'
import { randomBytes, randomUUID, createHmac } from 'node:crypto'
import { once } from 'node:events'
import * as Y from 'yjs'
import * as decoding from 'lib0/decoding'
import * as encoding from 'lib0/encoding'
import { WebSocket } from 'ws'
import { createCollabServer } from '../socket-server.mjs'
import { load, replace, apply, inspect } from '../engine.mjs'
import { TicketRefused } from '../tickets.mjs'
import { updateFrame, snapshotFrame, parseKde1Header } from '../protocol.mjs'

const pause = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds))
async function until(predicate) {
  const deadline = Date.now() + 2000
  while (!predicate()) { if (Date.now() > deadline) throw new Error('test-owned socket condition timed out');await pause(5) }
}
function token(value, key) {
  const body = Buffer.from(JSON.stringify(value)).toString('base64url')
  return body + '.' + createHmac('sha256', key).update(body).digest('base64url')
}
class MemoryStore {
  constructor() {
    this.document = randomUUID();this.organisation = randomUUID();this.doc = load()
    replace(this.doc, '# Example\n\nInitial text\n')
    this.roles = new Map();this.revision = 1;this.audit = [];this.guards = 0;this.redeemed = new Set()
    this.confidential = false;this.epoch = null;this.envelopes = [];this.base = 0;this.confidentialSnapshot = null
  }
  guard(claims) {
    this.guards += 1
    if (claims.expires <= Math.floor(Date.now() / 1000)) throw new TicketRefused()
    if (claims.document !== this.document || claims.organisation !== this.organisation || this.roles.get(claims.membership) !== claims.role) throw new TicketRefused(4403)
    if (Boolean(claims.confidential) !== this.confidential || (claims.confidential ? claims.epoch : null) !== this.epoch) throw new TicketRefused(4403)
  }
  async deliver(claims, consumer, known = null) {
    this.guard(claims)
    if (this.confidential) {
      const knownHead = known !== null && typeof known === 'object' ? known.head : known
      const knownDeliveredHead = known !== null && typeof known === 'object' ? known.deliveredHead ?? null : null
      const knownSnapEpoch = known !== null && typeof known === 'object' ? known.snapshotEpoch ?? null : null
      const knownSnapBase = known !== null && typeof known === 'object' ? known.snapshotBase ?? null : null
      const knownBootstrapped = known !== null && typeof known === 'object' ? Boolean(known.epochBootstrapped) : false
      const head = this.base + this.envelopes.length
      const snapHeader = this.confidentialSnapshot ? parseKde1Header(new Uint8Array(this.confidentialSnapshot)) : null
      const updHeaders = this.envelopes.map(part => parseKde1Header(new Uint8Array(part)))
      const hasMatchingSnap = snapHeader !== null && snapHeader.epoch === claims.epoch
      const allMatch = updHeaders.every(h => h.epoch === claims.epoch)
      const snapUnseen =
        !knownBootstrapped &&
        hasMatchingSnap &&
        (knownSnapEpoch !== claims.epoch || knownSnapBase !== this.base)
      if (knownHead !== null && head <= knownHead && !snapUnseen) return
      const includeSnap =
        hasMatchingSnap && (knownHead === null || knownHead < this.base || snapUnseen)
      const out = []
      const journalSeqs = []
      if (includeSnap) out.push(this.confidentialSnapshot)
      const start = knownHead === null || knownHead < this.base ? 0 : Math.max(0, knownHead - this.base)
      for (let i = start; i < this.envelopes.length; i += 1) {
        if (updHeaders[i].epoch === claims.epoch) {
          out.push(this.envelopes[i])
          journalSeqs.push(this.base + i + 1)
        }
      }
      const baseDelivered =
        (this.confidentialSnapshot === null && this.base === 0) ||
        hasMatchingSnap ||
        (knownDeliveredHead !== null && knownDeliveredHead >= this.base)
      let deliveredHead = null
      if (baseDelivered) {
        if (knownDeliveredHead !== null && knownHead !== null && knownDeliveredHead < knownHead && knownHead >= this.base) {
          deliveredHead = knownDeliveredHead
        } else {
          let contiguous = knownHead === null || knownHead < this.base ? this.base : (knownDeliveredHead ?? this.base)
          for (let i = start; i < this.envelopes.length; i += 1) {
            if (updHeaders[i].epoch !== claims.epoch) break
            contiguous = this.base + i + 1
          }
          deliveredHead = contiguous
        }
      }
      const epochBootstrapped =
        (knownBootstrapped || ((this.confidentialSnapshot === null && this.base === 0) || includeSnap)) &&
        allMatch
      consumer({
        confidential: true,
        envelopes: out,
        journalSeqs,
        snapshotDelivered: includeSnap,
        snapshotEpoch: hasMatchingSnap ? claims.epoch : null,
        snapshotBase: hasMatchingSnap ? this.base : null,
        epochBootstrapped,
        deliveredHead,
        head,
        base: this.base,
        revision: this.revision,
      })
      return
    }
    if (known !== this.revision) consumer({state: Y.encodeStateAsUpdate(this.doc), revision: this.revision})
  }
  async admit(claims, consumer) {
    this.guard(claims)
    if (this.redeemed.has(claims.nonce)) throw new TicketRefused()
    this.redeemed.add(claims.nonce)
    return this.deliver(claims, consumer)
  }
  async emit(claims, consumer) { this.guard(claims);consumer() }
  async compact(claims, upToHead, snapshotEnvelope, { deliveredHead = null } = {}) {
    this.guard(claims)
    if (!this.confidential || claims.role !== 'editor') throw new TicketRefused(4403)
    const head = this.base + this.envelopes.length
    if (upToHead < this.base || upToHead > head) throw new TicketRefused(4403)
    for (let i = 0; i < upToHead - this.base; i += 1) {
      const hdr = parseKde1Header(new Uint8Array(this.envelopes[i]))
      if (hdr.epoch !== claims.epoch && (deliveredHead === null || deliveredHead < this.base + i + 1)) {
        throw new TicketRefused(4403)
      }
    }
    this.envelopes = this.envelopes.slice(upToHead - this.base)
    this.base = upToHead
    this.confidentialSnapshot = Buffer.from(snapshotEnvelope)
    this.revision += 1
    return {compacted: true, base: this.base, head, revision: this.revision}
  }
  async update(claims, update) {
    this.guard(claims)
    if (claims.role !== 'editor') throw new TicketRefused(4403)
    if (this.confidential) {
      const envelope = Buffer.from(update)
      this.envelopes.push(envelope)
      this.revision += 1
      const head = this.base + this.envelopes.length
      return {confidential: true, envelope, head, base: this.base, revision: this.revision}
    }
    apply(this.doc, update);inspect(this.doc);this.revision += 1
    return {update, revision: this.revision}
  }
  async viewerRefusal(claims) { this.guard(claims);this.audit.push(claims.membership) }
  claims(role, extra = {}) {
    const now = Math.floor(Date.now() / 1000), membership = randomUUID()
    this.roles.set(membership, role)
    return {v: 1, organisation: this.organisation, document: this.document, membership, identity: randomUUID(), issuer: 'https://identity.example.org/realms/community', subject: randomUUID(), role, issued: now, expires: now + 60, nonce: randomUUID(), ...extra}
  }
}
async function fixture(pollMilliseconds = 100000, options = {}) {
  const key = randomBytes(32), store = new MemoryStore()
  const service = createCollabServer({key, store, origins: new Set(['https://community.example.org']), pollMilliseconds, ...options})
  service.server.listen(0, '127.0.0.1');await once(service.server, 'listening')
  const url = 'ws://127.0.0.1:' + service.server.address().port + '/documents/collab'
  return {key, store, service, url, async close() { await service.shutdown();store.doc.destroy() }}
}
async function connect(fixture, claims, request = {}) {
  const socket = new WebSocket(fixture.url, {origin: 'https://community.example.org'})
  const doc = new Y.Doc()
  let synced = false
  socket.on('error', () => {})
  socket.on('message', bytes => {
    const reader = decoding.createDecoder(new Uint8Array(bytes))
    if (decoding.readVarUint(reader) !== 0) return
    const subtype = decoding.readVarUint(reader), body = decoding.readVarUint8Array(reader)
    if (subtype === 0 && claims.role === 'editor') socket.send(snapshotFrame(Y.encodeStateAsUpdate(doc, body)))
    else if (subtype === 1 || subtype === 2) { Y.applyUpdate(doc, body);synced = true }
  })
  await once(socket, 'open')
  socket.send(JSON.stringify({token: token(claims, fixture.key), organisation: claims.organisation, document: claims.document, ...request}))
  return {socket, doc, synced: () => synced}
}
function edit(peer, suffix) {
  const vector = Y.encodeStateVector(peer.doc)
  const text = peer.doc.getXmlFragment('content').get(1).get(0)
  text.insert(text.length, suffix)
  peer.socket.send(updateFrame(Y.encodeStateAsUpdate(peer.doc, vector)))
}

test('two editor sockets converge while a viewer update closes and is audited', async () => {
  const fixtureValue = await fixture()
  const peers = []
  try {
    const first = await connect(fixtureValue, fixtureValue.store.claims('editor'));peers.push(first)
    const second = await connect(fixtureValue, fixtureValue.store.claims('editor'));peers.push(second)
    await until(() => first.synced() && second.synced())
    edit(first, ' First')
    await until(() => inspect(second.doc).markdown.includes('First'))
    edit(second, ' Second')
    await until(() => inspect(first.doc).markdown.includes('Second'))
    assert.equal(inspect(first.doc).markdown, inspect(second.doc).markdown)
    const viewer = await connect(fixtureValue, fixtureValue.store.claims('viewer'));peers.push(viewer)
    await until(viewer.synced)
    const before = inspect(fixtureValue.store.doc).markdown
    const closed = once(viewer.socket, 'close')
    edit(viewer, ' Forbidden')
    assert.equal((await closed)[0], 4403)
    assert.equal(inspect(fixtureValue.store.doc).markdown, before)
    assert.equal(fixtureValue.store.audit.length, 1)
  } finally { for (const peer of peers) peer.doc.destroy();await fixtureValue.close() }
})

test('a reader that missed a REST replacement receives the full state with the next live edit, not only its delta', async () => {
  const value = await fixture()
  const {store, service} = value, peers = [], delivered = []
  const held = claims => [...service.wss.clients].find(peer => peer.claims?.membership === claims.membership)?.revision
  try {
    const readerClaims = store.claims('viewer'), editorClaims = store.claims('editor')
    const reader = await connect(value, readerClaims);peers.push(reader)
    const editor = await connect(value, editorClaims);peers.push(editor)
    // The editor answers its admission with a sync step 2, which commits and relays one revision.
    await until(() => store.revision === 2 && held(readerClaims) === 2 && held(editorClaims) === 2)

    // REST commits a replacement; its notification has not arrived and no poll has run.
    replace(store.doc, '# Example\n\nReplaced elsewhere\n')
    store.revision += 1
    // Only the editor resynchronizes.
    const vector = encoding.createEncoder()
    encoding.writeVarUint(vector, 0);encoding.writeVarUint(vector, 0)
    encoding.writeVarUint8Array(vector, Y.encodeStateVector(editor.doc))
    editor.socket.send(encoding.toUint8Array(vector))
    await until(() => inspect(editor.doc).markdown.includes('Replaced elsewhere'))
    assert.equal(held(readerClaims), 2)
    assert.equal(held(editorClaims), 3)

    const deliver = store.deliver.bind(store)
    store.deliver = async (claims, ...rest) => { delivered.push(claims.membership);return deliver(claims, ...rest) }
    edit(editor, ' Live')
    await until(() => held(readerClaims) === 4)
    await until(() => inspect(reader.doc).markdown.includes('Live'))
    assert.match(inspect(reader.doc).markdown, /Replaced elsewhere Live/)
    assert.doesNotMatch(inspect(reader.doc).markdown, /Initial text/)
    assert.equal(inspect(reader.doc).markdown, inspect(store.doc).markdown)
    assert.deepEqual(delivered, [readerClaims.membership])

    // Contiguous again, so the following edit is relayed without another state load.
    edit(editor, ' Again')
    await until(() => inspect(reader.doc).markdown.includes('Again'))
    assert.equal(held(readerClaims), 5)
    assert.equal(delivered.length, 1)
  } finally { for (const peer of peers) peer.doc.destroy();await value.close() }
})

test('a redeemed ticket cannot admit a second socket, including another service instance', async () => {
  const value = await fixture()
  const other = createCollabServer({key: value.key, store: value.store, origins: new Set(['https://community.example.org'])})
  const peers = []
  try {
    other.server.listen(0, '127.0.0.1');await once(other.server, 'listening')
    const claims = value.store.claims('viewer')
    const first = await connect(value, claims);peers.push(first)
    await until(first.synced)
    const next = await connect({...value, url: 'ws://127.0.0.1:' + other.server.address().port + '/documents/collab'}, claims)
    peers.push(next)
    let closed = null
    next.socket.on('close', code => { closed = code })
    await until(() => next.synced() || closed !== null)
    assert.equal(next.synced(), false, 'replayed ticket disclosed a snapshot')
    assert.equal(closed, 4401)
    assert.equal(other.rooms.size, 0)
    assert.equal(first.socket.readyState, WebSocket.OPEN)
  } finally {
    for (const peer of peers) peer.doc.destroy()
    await other.shutdown();await value.close()
  }
})

test('unauthenticated sockets are capped and expire without receiving a first frame', {timeout: 9000}, async () => {
  const value = await fixture(100000, {maxUnauthenticated: 8, maxUnauthenticatedPerIp: 8})
  const sockets = []
  try {
    for (let index = 0; index < 8; index += 1) {
      const socket = new WebSocket(value.url, {origin: 'https://community.example.org'})
      socket.on('error', () => {});sockets.push(socket)
      await once(socket, 'open')
    }
    const closed = sockets.map(socket => once(socket, 'close'))
    const excess = new WebSocket(value.url, {origin: 'https://community.example.org'})
    excess.on('error', () => {});sockets.push(excess)
    const [, response] = await once(excess, 'unexpected-response')
    assert.equal(response.statusCode, 403);response.resume();excess.terminate()
    assert.ok((await Promise.all(closed)).every(([code]) => code === 4401))
    assert.equal(value.store.guards, 0)
    const recovered = await connect(value, value.store.claims('viewer'))
    try { await until(recovered.synced) } finally { recovered.doc.destroy() }
  } finally { for (const socket of sockets) socket.terminate();await value.close() }
})

test('expired and wrongly bound tickets close before a room is joined', async () => {
  const fixtureValue = await fixture()
  const peers = []
  try {
    const current = fixtureValue.store.claims('viewer')
    const expired = {...current, issued: current.issued - 120, expires: current.issued - 1}
    for (const [claims, requested, code] of [[expired, {}, 4401], [current, {document: randomUUID()}, 4403], [current, {organisation: randomUUID()}, 4403]]) {
      const peer = await connect(fixtureValue, claims, requested);peers.push(peer)
      const result = await once(peer.socket, 'close')
      assert.equal(result[0], code)
      assert.equal(fixtureValue.service.rooms.size, 0)
    }
    assert.equal(fixtureValue.store.guards, 0)
  } finally { for (const peer of peers) peer.doc.destroy();await fixtureValue.close() }
})

test('current policy revocation closes an idle reader without a content update', async () => {
  const fixtureValue = await fixture(20)
  const claims = fixtureValue.store.claims('viewer')
  let peer
  try {
    peer = await connect(fixtureValue, claims)
    await until(peer.synced)
    const closed = once(peer.socket, 'close')
    fixtureValue.store.roles.delete(claims.membership)
    assert.equal((await closed)[0], 4403)
    assert.equal(fixtureValue.store.revision, 1)
  } finally { peer?.doc.destroy();await fixtureValue.close() }
})

test('awareness cannot claim another socket identity and binds user IDs server-side', async () => {
  const fixtureValue = await fixture()
  let peer
  try {
    const claims = fixtureValue.store.claims('viewer')
    peer = await connect(fixtureValue, claims);await until(peer.synced)
    const clientId = peer.doc.clientID
    function presence(id) {
      const body = encoding.createEncoder()
      encoding.writeVarUint(body, 1);encoding.writeVarUint(body, id);encoding.writeVarUint(body, 1)
      encoding.writeVarString(body, JSON.stringify({cursor: null, user: {id: randomUUID()}}))
      const packet = encoding.createEncoder()
      encoding.writeVarUint(packet, 1);encoding.writeVarUint8Array(packet, encoding.toUint8Array(body))
      return encoding.toUint8Array(packet)
    }
    peer.socket.send(presence(clientId))
    const room = fixtureValue.service.rooms.get(claims.document)
    await until(() => room.awareness.getStates().has(clientId))
    assert.equal(room.awareness.getStates().get(clientId).user.id, claims.membership)
    const closed = once(peer.socket, 'close')
    peer.socket.send(presence((clientId + 1) >>> 0))
    assert.equal((await closed)[0], 1008)
  } finally { peer?.doc.destroy();await fixtureValue.close() }
})

test('active connections close at ticket expiry and cannot reuse their room', async () => {
  const fixtureValue = await fixture()
  let peer
  try {
    const value = fixtureValue.store.claims('viewer')
    value.expires = value.issued + 2
    peer = await connect(fixtureValue, value)
    const closed = once(peer.socket, 'close')
    await until(peer.synced)
    assert.equal((await closed)[0], 4401)
    await until(() => fixtureValue.service.rooms.size === 0)
  } finally { peer?.doc.destroy();await fixtureValue.close() }
})

test('unapproved origins and query-string credentials fail before WebSocket admission', async () => {
  const fixtureValue = await fixture()
  try {
    for (const [url, origin] of [[fixtureValue.url, 'https://other.example.org'], [fixtureValue.url + '?token=unsupported', 'https://community.example.org']]) {
      const socket = new WebSocket(url, {origin})
      socket.on('error', () => {})
      const [, response] = await once(socket, 'unexpected-response')
      assert.equal(response.statusCode, 403)
      response.resume();socket.terminate()
    }
    assert.equal(fixtureValue.service.rooms.size, 0)
    assert.equal(fixtureValue.store.guards, 0)
  } finally { await fixtureValue.close() }
})

test('web auth first-frame shape and bounded selection awareness authenticate and strip role spoofing', async () => {
  const fixtureValue = await fixture()
  let socket, badSocket
  const doc = new Y.Doc()
  try {
    const claims = fixtureValue.store.claims('viewer')
    let synced = false
    socket = new WebSocket(fixtureValue.url, {origin: 'https://community.example.org'})
    socket.on('error', () => {})
    socket.on('message', bytes => {
      const reader = decoding.createDecoder(new Uint8Array(bytes))
      if (decoding.readVarUint(reader) !== 0) return
      const subtype = decoding.readVarUint(reader), body = decoding.readVarUint8Array(reader)
      if (subtype === 1 || subtype === 2) { Y.applyUpdate(doc, body); synced = true }
    })
    await once(socket, 'open')
    socket.send(JSON.stringify({type: 'auth', token: token(claims, fixtureValue.key)}))
    await until(() => synced)

    const clientId = doc.clientID
    const body = encoding.createEncoder()
    encoding.writeVarUint(body, 1); encoding.writeVarUint(body, clientId); encoding.writeVarUint(body, 1)
    encoding.writeVarString(body, JSON.stringify({
      user: {id: randomUUID(), name: 'Camille', role: 'editor', cursorSlot: 4},
      selection: {anchor: 2, head: 9},
    }))
    const packet = encoding.createEncoder()
    encoding.writeVarUint(packet, 1); encoding.writeVarUint8Array(packet, encoding.toUint8Array(body))
    socket.send(encoding.toUint8Array(packet))

    const room = fixtureValue.service.rooms.get(claims.document)
    await until(() => room.awareness.getStates().has(clientId))
    const storedState = room.awareness.getStates().get(clientId)
    assert.deepEqual(storedState, {
      cursor: null,
      selection: {anchor: 2, head: 9},
      user: {id: claims.membership, role: 'viewer', name: 'Camille', cursorSlot: 4},
    })

    badSocket = new WebSocket(fixtureValue.url, {origin: 'https://community.example.org'})
    badSocket.on('error', () => {})
    await once(badSocket, 'open')
    const closed = once(badSocket, 'close')
    badSocket.send(JSON.stringify({type: 'wrong', token: token(claims, fixtureValue.key)}))
    assert.equal((await closed)[0], 4401)
  } finally {
    doc.destroy()
    socket?.terminate()
    badSocket?.terminate()
    await fixtureValue.close()
  }
})

test('automatic Pong backlog retains the library default bound on an admitted socket', async () => {
  const value = await fixture()
  let peer, serverSocket, originalPong
  const completions = []
  try {
    peer = await connect(value, value.store.claims('editor'))
    await until(peer.synced)
    assert.equal(value.service.wss.clients.size, 1)
    serverSocket = [...value.service.wss.clients][0]
    assert.equal(serverSocket._maxPendingAutoPongs, 60)
    // Complete a healthy real Ping/Pong before creating a controlled backlog.
    let receivedPong = false
    peer.socket.once('pong', () => { receivedPong = true })
    peer.socket.ping(Buffer.from('public healthy control'))
    await until(() => receivedPong)
    await until(() => serverSocket._pendingAutoPongs === 0)
    originalPong = serverSocket.pong
    // Actual protocol responses still write to the peer. Only completion
    // delivery is held to model backpressure deterministically without a flood.
    serverSocket.pong = function (data, mask, callback) {
      return originalPong.call(this, data, mask, error => {
        completions.push(() => callback(error))
      })
    }
    for (let count = 0; count < 60; count += 1) peer.socket.ping(Buffer.alloc(1))
    await until(() => completions.length === 60)
    assert.equal(serverSocket._pendingAutoPongs, 60)
    assert.equal(peer.socket.readyState, WebSocket.OPEN)
    let closeCode = null
    peer.socket.once('close', code => { closeCode = code })
    peer.socket.ping(Buffer.from('public over-bound control'))
    await until(() => closeCode !== null)
    assert.equal(closeCode, 1006)
    assert.equal(serverSocket._pendingAutoPongs, 60)
    assert.equal(completions.length, 60)
  } finally {
    if (serverSocket && originalPong) serverSocket.pong = originalPong
    for (const complete of completions) complete()
    peer?.doc.destroy()
    await value.close()
  }
})

function makeKde1Frame({ epoch = 5, sender = '101', sequence = 1, kind = 0, ratchet = 0 }) {
  const meta = Buffer.from(JSON.stringify({ epoch, sender, sequence, kind, ratchet }), 'utf8')
  const frame = Buffer.alloc(6 + meta.length + 32)
  frame.set([0x4b, 0x44, 0x45, 0x31], 0)
  frame.writeUInt16BE(meta.length, 4)
  meta.copy(frame, 6)
  frame.fill(0x5c, 6 + meta.length)
  return new Uint8Array(frame)
}

test('confidential rooms replay opaque KDE1 frames without Y.Doc/Awareness and close 4403 + audit on unsealed or viewer writes', async () => {
  const value = await fixture()
  value.store.confidential = true
  value.store.epoch = 5
  const sockets = []
  try {
    const openConfidential = async role => {
      const claims = value.store.claims(role, { confidential: true, epoch: 5 })
      const ws = new WebSocket(value.url, { origin: 'https://community.example.org' })
      ws.on('error', () => {})
      const inbox = []
      ws.on('message', (bytes, binary) => {
        if (binary) inbox.push(new Uint8Array(bytes))
        else assert.deepEqual(JSON.parse(bytes.toString()), {type: 'admitted', confidential: true, epoch: claims.epoch})
      })
      await once(ws, 'open')
      ws.send(JSON.stringify({ type: 'auth', token: token(claims, value.key) }))
      sockets.push(ws)
      return { ws, claims, inbox }
    }

    const editorA = await openConfidential('editor')
    const editorB = await openConfidential('editor')
    await until(() => value.service.rooms.get(value.store.document)?.connections.size === 2)

    const room = value.service.rooms.get(value.store.document)
    assert.equal(room.confidential, true)
    assert.equal(room.doc, null)
    assert.equal(room.awareness, null)

    const env1 = makeKde1Frame({ epoch: 5, sender: '101', sequence: 1, kind: 0 })
    const envStep1 = makeKde1Frame({ epoch: 5, sender: '101', sequence: 1, kind: 2 })
    const envAwareness = makeKde1Frame({ epoch: 5, sender: '101', sequence: 1, kind: 1 })
    editorA.ws.send(env1)
    editorA.ws.send(envStep1)
    editorA.ws.send(envAwareness)
    await until(() => editorB.inbox.length === 3 && editorA.inbox.length === 1)
    assert.deepEqual(editorA.inbox[0], env1) // kind===0 echoed in commit order to author!
    assert.deepEqual(editorB.inbox[0], env1)
    assert.deepEqual(editorB.inbox[1], envStep1)
    assert.deepEqual(editorB.inbox[2], envAwareness)
    // kind===2 SyncStep1 and kind===1 awareness are relayed ephemerally and NEVER persisted!
    assert.equal(value.store.envelopes.length, 1)

    // Triggering notify() / poll refresh after broadcast NEVER double-delivers env1 to editorA or editorB!
    await value.service.notify(value.store.document)
    await pause(30)
    assert.equal(editorA.inbox.length, 1)
    assert.equal(editorB.inbox.length, 3)

    // Editor compaction via kind===3 checkpoint compacts journal and replays snapshot to late joiners.
    const env2 = makeKde1Frame({ epoch: 5, sender: '101', sequence: 2, kind: 0 })
    const cp = makeKde1Frame({ epoch: 5, sender: 'checkpoint', sequence: 1, kind: 3 })
    editorA.ws.send(env2)
    await until(() => editorB.inbox.length === 4 && editorA.inbox.length === 2)
    editorA.ws.send(cp) // compacts downlinkHeads[0] === 1 (leaving env2 in journal)
    await until(() => value.store.base === 1)
    assert.equal(value.store.envelopes.length, 1)

    // Late viewer receives compacted kind===3 snapshot + remaining kind===0 update, can send kind===1 & kind===2,
    // and closes 4403 + audits collab_refused if attempting kind===0 or kind===3 write.
    const viewer = await openConfidential('viewer')
    await until(() => viewer.inbox.length === 2)
    assert.deepEqual(viewer.inbox[0], cp)
    assert.deepEqual(viewer.inbox[1], env2)
    viewer.ws.send(makeKde1Frame({ epoch: 5, sender: '303', sequence: 1, kind: 1 }))
    viewer.ws.send(makeKde1Frame({ epoch: 5, sender: '303', sequence: 1, kind: 2 }))
    await until(() => editorA.inbox.length === 4)
    assert.equal(value.store.envelopes.length, 1)

    const viewerClosed = once(viewer.ws, 'close')
    viewer.ws.send(makeKde1Frame({ epoch: 5, sender: '303', sequence: 1, kind: 0 }))
    assert.equal((await viewerClosed)[0], 4403)
    assert.equal(value.store.audit.includes(viewer.claims.membership), true)

    // Unsealed Yjs frame on confidential socket closes 4403 and audits collab_refused.
    const rogue = await openConfidential('editor')
    await until(() => rogue.inbox.length === 2)
    const rogueClosed = once(rogue.ws, 'close')
    rogue.ws.send(new Uint8Array([0, 0, 1, 0]))
    assert.equal((await rogueClosed)[0], 4403)
    assert.equal(value.store.audit.includes(rogue.claims.membership), true)

    // Duplicate sender spoofing or non-monotonic sequence closes 4403 and audits collab_refused.
    const spoofer = await openConfidential('editor')
    await until(() => spoofer.inbox.length === 2)
    const spooferClosed = once(spoofer.ws, 'close')
    spoofer.ws.send(makeKde1Frame({ epoch: 5, sender: '101', sequence: 1, kind: 1 }))
    assert.equal((await spooferClosed)[0], 4403)
    assert.equal(value.store.audit.includes(spoofer.claims.membership), true)
  } finally {
    for (const ws of sockets) ws.terminate()
    await value.close()
  }
})

test('new-epoch editor is refused when attempting to compact over withheld prior-epoch updates', async () => {
  const value = await fixture()
  value.store.confidential = true
  value.store.epoch = 5
  // Seed two epoch-5 updates in store before epoch rotates to 6.
  value.store.envelopes.push(
    Buffer.from(makeKde1Frame({ epoch: 5, sender: '101', sequence: 1, kind: 0 })),
    Buffer.from(makeKde1Frame({ epoch: 5, sender: '101', sequence: 2, kind: 0 }))
  )
  value.store.epoch = 6
  const sockets = []
  try {
    const claims = value.store.claims('editor', { confidential: true, epoch: 6 })
    const ws = new WebSocket(value.url, { origin: 'https://community.example.org' })
    ws.on('error', () => {})
    const inbox = []
    ws.on('message', (bytes, binary) => {
        if (binary) inbox.push(new Uint8Array(bytes))
        else assert.deepEqual(JSON.parse(bytes.toString()), {type: 'admitted', confidential: true, epoch: claims.epoch})
      })
    await once(ws, 'open')
    ws.send(JSON.stringify({ type: 'auth', token: token(claims, value.key) }))
    sockets.push(ws)
    await until(() => value.service.rooms.get(value.store.document)?.connections.size === 1)
    await pause(25)
    assert.equal(inbox.length, 0) // prior epoch-5 rows withheld!

    // Editor attempts to compact at upToHead = 2 over withheld epoch-5 rows -> refused 4403!
    const closed = once(ws, 'close')
    const cpEpoch6 = makeKde1Frame({ epoch: 6, sender: 'checkpoint', sequence: 1, kind: 3 })
    ws.send(
      JSON.stringify({
        type: 'compact',
        upToHead: 2,
        snapshot: Buffer.from(cpEpoch6).toString('base64'),
      })
    )
    assert.equal((await closed)[0], 4403)
    assert.equal(value.store.envelopes.length, 2)
    assert.equal(value.store.confidentialSnapshot, null)
    assert.equal(value.store.audit.includes(claims.membership), true)
  } finally {
    for (const ws of sockets) ws.terminate()
    await value.close()
  }
})

test('same-epoch editor compacts delivered updates and late joiner receives compacted checkpoint', async () => {
  const value = await fixture()
  value.store.confidential = true
  value.store.epoch = 6
  value.store.envelopes.push(
    Buffer.from(makeKde1Frame({ epoch: 6, sender: '101', sequence: 1, kind: 0 })),
    Buffer.from(makeKde1Frame({ epoch: 6, sender: '101', sequence: 2, kind: 0 }))
  )
  const sockets = []
  try {
    const openAtEpoch6 = async role => {
      const claims = value.store.claims(role, { confidential: true, epoch: 6 })
      const ws = new WebSocket(value.url, { origin: 'https://community.example.org' })
      ws.on('error', () => {})
      const inbox = []
      ws.on('message', (bytes, binary) => {
        if (binary) inbox.push(new Uint8Array(bytes))
        else assert.deepEqual(JSON.parse(bytes.toString()), {type: 'admitted', confidential: true, epoch: claims.epoch})
      })
      await once(ws, 'open')
      ws.send(JSON.stringify({ type: 'auth', token: token(claims, value.key) }))
      sockets.push(ws)
      return { ws, claims, inbox }
    }

    const editor = await openAtEpoch6('editor')
    await until(() => editor.inbox.length === 2)

    const cpEpoch6 = makeKde1Frame({ epoch: 6, sender: 'checkpoint', sequence: 1, kind: 3 })
    editor.ws.send(
      JSON.stringify({
        type: 'compact',
        upToHead: 2,
        snapshot: Buffer.from(cpEpoch6).toString('base64'),
      })
    )
    await until(() => value.store.base === 2 && value.store.envelopes.length === 0)
    const viewer = await openAtEpoch6('viewer')
    await until(() => viewer.inbox.length === 1)
    assert.deepEqual(viewer.inbox[0], cpEpoch6)
    assert.equal(editor.inbox.length, 2)
  } finally {
    for (const ws of sockets) ws.terminate()
    await value.close()
  }
})


for (const snapshotOnly of [false, true]) {
  test(`confidential admission acknowledges ${snapshotOnly ? 'snapshot-only' : 'empty'} viewers on every new ticket`, async () => {
    const value = await fixture()
    value.store.confidential = true
    value.store.epoch = 5
    const snapshot = makeKde1Frame({epoch: 5, sender: 'checkpoint', sequence: 1, kind: 3})
    if (snapshotOnly) {
      value.store.confidentialSnapshot = Buffer.from(snapshot)
      value.store.base = 1
    }
    const sockets = []
    try {
      for (let lifetime = 0; lifetime < 4; lifetime += 1) {
        const claims = value.store.claims('viewer', {confidential: true, epoch: 5})
        const ws = new WebSocket(value.url, {origin: 'https://community.example.org'})
        sockets.push(ws)
        const controls = [], envelopes = []
        ws.on('message', (bytes, binary) => {
          if (binary) envelopes.push(new Uint8Array(bytes))
          else controls.push(JSON.parse(bytes.toString()))
        })
        await once(ws, 'open')
        assert.equal(controls.length, 0)
        ws.send(JSON.stringify({type: 'auth', token: token(claims, value.key)}))
        await until(() => controls.length === 1)
        assert.deepEqual(controls, [{type: 'admitted', confidential: true, epoch: 5}])
        assert.deepEqual(envelopes, snapshotOnly ? [snapshot] : [])
        await value.service.notify(value.store.document)
        assert.equal(controls.length, 1) // Polling never fabricates another admission.
        const closed = once(ws, 'close')
        ws.close()
        await closed
      }
      const refused = new WebSocket(value.url, {origin: 'https://community.example.org'})
      sockets.push(refused)
      const frames = []
      refused.on('message', bytes => frames.push(bytes))
      await once(refused, 'open')
      const closed = once(refused, 'close')
      refused.send(JSON.stringify({type: 'auth', token: 'invalid-ticket'}))
      assert.equal((await closed)[0], 4401)
      assert.equal(frames.length, 0)
    } finally {
      for (const ws of sockets) ws.terminate()
      await value.close()
    }
  })
}

test('refused 5th socket for same identity does not leak an empty room and per-org room cap preserves capacity for other tenants', async () => {
  const key = randomBytes(32)
  const store = new MemoryStore()
  store.guard = function (claims) {
    this.guards += 1
    if (claims.expires <= Math.floor(Date.now() / 1000)) throw new TicketRefused()
    if (this.roles.get(claims.membership) !== claims.role) throw new TicketRefused(4403)
  }
  const service = createCollabServer({
    key,
    store,
    origins: new Set(['https://community.example.org']),
    pollMilliseconds: 100000,
    maxRoomsPerOrg: 4,
  })
  service.server.listen(0, '127.0.0.1')
  await once(service.server, 'listening')
  const url = 'ws://127.0.0.1:' + service.server.address().port + '/documents/collab'
  const sockets = []
  try {
    const sharedIdentity = randomUUID()
    const baseDoc = store.document
    for (let i = 0; i < 4; i += 1) {
      const claims = store.claims('viewer', { identity: sharedIdentity, document: baseDoc })
      const ws = new WebSocket(url, { origin: 'https://community.example.org' })
      ws.on('error', () => {})
      sockets.push(ws)
      await once(ws, 'open')
      ws.send(JSON.stringify({ type: 'auth', token: token(claims, key) }))
    }
    await until(() => service.rooms.get(baseDoc)?.connections.size === 4)

    // 5th socket from the same identity targeting a brand-new document must be refused WITHOUT leaking a room!
    const leakedDoc = randomUUID()
    const fifthClaims = store.claims('viewer', { identity: sharedIdentity, document: leakedDoc })
    const fifth = new WebSocket(url, { origin: 'https://community.example.org' })
    fifth.on('error', () => {})
    sockets.push(fifth)
    const fifthClosed = once(fifth, 'close')
    await once(fifth, 'open')
    fifth.send(JSON.stringify({ type: 'auth', token: token(fifthClaims, key) }))
    assert.equal((await fifthClosed)[0], 1013)
    assert.equal(service.rooms.has(leakedDoc), false)
    assert.equal(service.rooms.size, 1)

    // Org A fills its 4-room per-org quota (1 already open + 3 more), then 5th room for Org A is refused,
    // while Org B can still open its own room!
    for (let r = 0; r < 3; r += 1) {
      const c = store.claims('viewer', { document: randomUUID() })
      const ws = new WebSocket(url, { origin: 'https://community.example.org' })
      ws.on('error', () => {})
      sockets.push(ws)
      await once(ws, 'open')
      ws.send(JSON.stringify({ type: 'auth', token: token(c, key) }))
    }
    await until(() => service.rooms.size === 4)

    const orgAOverflowClaims = store.claims('viewer', { document: randomUUID() })
    const overflowWs = new WebSocket(url, { origin: 'https://community.example.org' })
    overflowWs.on('error', () => {})
    sockets.push(overflowWs)
    const overflowClosed = once(overflowWs, 'close')
    await once(overflowWs, 'open')
    overflowWs.send(JSON.stringify({ type: 'auth', token: token(orgAOverflowClaims, key) }))
    assert.equal((await overflowClosed)[0], 1013)
    assert.equal(service.rooms.size, 4)

    const orgBDoc = randomUUID()
    const orgBClaims = store.claims('viewer', { organisation: randomUUID(), document: orgBDoc })
    const orgBWs = new WebSocket(url, { origin: 'https://community.example.org' })
    orgBWs.on('error', () => {})
    sockets.push(orgBWs)
    await once(orgBWs, 'open')
    orgBWs.send(JSON.stringify({ type: 'auth', token: token(orgBClaims, key) }))
    await until(() => service.rooms.get(orgBDoc)?.connections.size === 1)
  } finally {
    for (const ws of sockets) ws.terminate()
    await service.shutdown()
    store.doc.destroy()
  }
})

test('an organisation at its connection quota is told to retry while another organisation still collaborates', async () => {
  const value = await fixture(100000, {maxConnectionsPerOrg: 2, maxUnauthenticatedPerIp: 8})
  value.store.guard = function (claims) {
    if (this.roles.get(claims.membership) !== claims.role) throw new TicketRefused(4403)
  }
  const peers = []
  const join = async claims => {
    const peer = await connect(value, claims)
    peers.push(peer)
    return peer
  }
  try {
    const noisy = [await join(value.store.claims('viewer')), await join(value.store.claims('viewer'))]
    await until(() => noisy.every(peer => peer.synced()))

    const refusedClaims = value.store.claims('viewer', {document: randomUUID()})
    const refused = await join(refusedClaims)
    assert.equal((await once(refused.socket, 'close'))[0], 1013)
    assert.equal(refused.synced(), false)
    assert.equal(value.service.rooms.has(refusedClaims.document), false)
    assert.equal(value.store.redeemed.has(refusedClaims.nonce), false, 'a full organisation must not spend the ticket')

    const other = {organisation: randomUUID(), document: randomUUID()}
    const first = await join(value.store.claims('editor', other))
    const second = await join(value.store.claims('editor', other))
    await until(() => first.synced() && second.synced())
    edit(first, ' Unaffected')
    await until(() => inspect(second.doc).markdown.includes('Unaffected'))
    assert.ok(noisy.every(peer => peer.socket.readyState === WebSocket.OPEN))

    const left = once(noisy[0].socket, 'close')
    noisy[0].socket.close()
    await left
    await until(() => value.service.wss.clients.size === 3)
    const readmitted = await join(value.store.claims('viewer'))
    await until(readmitted.synced)
  } finally { for (const peer of peers) peer.doc.destroy();await value.close() }
})

test('viewer vector sync flood closes 1008 before exhausting persisted inspection workers', async () => {
  const value = await fixture()
  let viewer
  let deliverCount = 0
  const origDeliver = value.store.deliver.bind(value.store)
  value.store.deliver = async function (...args) {
    deliverCount += 1
    return origDeliver(...args)
  }
  try {
    viewer = await connect(value, value.store.claims('viewer'))
    await until(viewer.synced)
    const afterAdmitDeliveries = deliverCount
    const closed = once(viewer.socket, 'close')
    const vectorPacket = (() => {
      const enc = encoding.createEncoder()
      encoding.writeVarUint(enc, 0)
      encoding.writeVarUint(enc, 0)
      encoding.writeVarUint8Array(enc, Y.encodeStateVector(viewer.doc))
      return encoding.toUint8Array(enc)
    })()
    for (let i = 0; i < 5; i += 1) {
      viewer.socket.send(vectorPacket)
      await pause(30)
    }
    assert.equal((await closed)[0], 1008)
    assert.equal(deliverCount - afterAdmitDeliveries, 4)
  } finally {
    viewer?.doc.destroy()
    await value.close()
  }
})

test('rapid awareness updates reuse short authz cache and coalesce room fan-out', async () => {
  const value = await fixture(60_000)
  const peers = []
  try {
    const claimsA = value.store.claims('viewer')
    const claimsB = value.store.claims('viewer')
    const first = await connect(value, claimsA);peers.push(first)
    const second = await connect(value, claimsB);peers.push(second)
    await until(() => first.synced() && second.synced())
    const beforeGuards = value.store.guards
    const clientId = first.doc.clientID
    function presenceAt(clock) {
      const body = encoding.createEncoder()
      encoding.writeVarUint(body, 1)
      encoding.writeVarUint(body, clientId)
      encoding.writeVarUint(body, clock)
      encoding.writeVarString(body, JSON.stringify({ cursor: { index: clock } }))
      const packet = encoding.createEncoder()
      encoding.writeVarUint(packet, 1)
      encoding.writeVarUint8Array(packet, encoding.toUint8Array(body))
      return encoding.toUint8Array(packet)
    }
    for (let clock = 1; clock <= 10; clock += 1) {
      first.socket.send(presenceAt(clock))
      await pause(15)
    }
    const room = value.service.rooms.get(claimsA.document)
    await until(() => room.awareness.getStates().get(clientId)?.cursor?.index === 10)
    await pause(30)
    const guardDelta = value.store.guards - beforeGuards
    assert.ok(guardDelta <= 3, `expected bounded guard checks (<= 3), got ${guardDelta}`)
  } finally {
    for (const peer of peers) peer.doc.destroy()
    await value.close()
  }
})
