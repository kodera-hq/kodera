import test from 'node:test'
import assert from 'node:assert/strict'
import { createHmac, randomBytes, randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { WebSocket } from 'ws'
import { createCollabServer } from '../socket-server.mjs'
import { load, replace } from '../engine.mjs'
import { Store, Unavailable } from '../store.mjs'
import { TicketRefused } from '../tickets.mjs'

const LOADS_STATE = /s\.state|docs_documentupdate|FOR NO KEY UPDATE/

/** One document behind the pool interface, recording every statement; bigints arrive as text. */
function database(initial = {}) {
  const row = {state: Buffer.alloc(0), base: 0, journal: [], revision: 1, authorized: true, present: true, ...initial}
  const statements = []
  const client = {
    async query(sql, params) {
      statements.push(sql)
      if (sql.includes('docs_collab_fence')) return {rows: [{id: row.authorized ? randomUUID() : null}]}
      if (sql.includes('docs_redeem_collaboration_ticket')) return {rows: [{accepted: true}]}
      if (sql.includes('FROM docs_documentsnapshot')) {
        if (!row.present) return {rowCount: 0, rows: []}
        const cursors = {sequence: String(row.base), head_sequence: String(row.base + row.journal.length), revision: String(row.revision)}
        return {rowCount: 1, rows: [sql.includes('s.state') ? {...cursors, state: row.state} : cursors]}
      }
      if (sql.includes('FROM docs_documentupdate')) {
        return {rows: row.journal.map((state, index) => ({sequence: String(row.base + index + 1), state})).filter(part => Number(part.sequence) > params[1])}
      }
      return {rows: []}
    },
    release() {},
  }
  return {row, statements, store: new Store({connect: async () => client})}
}
function claims(extra = {}) {
  const now = Math.floor(Date.now() / 1000)
  return {v: 1, organisation: randomUUID(), document: randomUUID(), membership: randomUUID(), identity: randomUUID(),
    issuer: 'https://identity.example.org/realms/community', subject: randomUUID(), role: 'viewer',
    issued: now, expires: now + 60, nonce: randomUUID(), ...extra}
}
const confidentialClaims = epoch => claims({confidential: true, epoch, device: randomUUID()})
function markdownState(text) {
  const doc = load()
  try { return Buffer.from(replace(doc, text).state) } finally { doc.destroy() }
}
function envelope({epoch = 5, sequence = 1, kind = 0} = {}) {
  const meta = Buffer.from(JSON.stringify({epoch, sender: kind === 3 ? 'checkpoint' : '101', sequence, kind, ratchet: 0}))
  const out = Buffer.alloc(6 + meta.length + 32, 0x5c)
  out.set([0x4b, 0x44, 0x45, 0x31], 0)
  out.writeUInt16BE(meta.length, 4)
  meta.copy(out, 6)
  return out
}
/** Admit one real socket to a listening service and wait for its first state. */
async function join(service, key, identity) {
  const socket = new WebSocket('ws://127.0.0.1:' + service.server.address().port + '/documents/collab', {origin: 'https://app.example.test'})
  socket.on('error', () => {})
  await once(socket, 'open')
  const body = Buffer.from(JSON.stringify(identity)).toString('base64url')
  const token = body + '.' + createHmac('sha256', key).update(body).digest('base64url')
  const admitted = once(socket, 'message')
  socket.send(JSON.stringify({type: 'auth', token}))
  await admitted
  return socket
}
/** Run one poll and report what it delivered and which statements it needed. */
async function poll(db, identity, marker) {
  db.statements.length = 0
  let payload = null
  await db.store.deliver(identity, value => { payload = value }, marker)
  return {
    payload,
    fences: db.statements.filter(sql => sql.includes('docs_collab_fence')).length,
    loaded: db.statements.some(sql => LOADS_STATE.test(sql)),
  }
}

test('an idle plaintext poll rechecks access without loading or locking state, and a new revision is delivered', async () => {
  const db = database({state: markdownState('First'), revision: 4}), reader = claims()
  const idle = await poll(db, reader, 4)
  assert.deepEqual(idle, {payload: null, fences: 1, loaded: false})
  assert.equal(db.statements.at(-1), 'COMMIT')

  db.row.state = markdownState('Second')
  db.row.revision = 5
  const changed = await poll(db, reader, 4)
  assert.equal(changed.fences, 1)
  assert.equal(changed.payload.revision, 5)
  // A real load must hold the row locks across the snapshot and journal statements.
  assert.match(db.statements.find(sql => sql.includes('s.state')), /FOR NO KEY UPDATE OF d,s/)

  const initial = await poll(db, reader, null)
  assert.equal(initial.payload.revision, 5)
})

test('a plaintext load skips a revision already held, whichever marker shape names it', async () => {
  const db = database({state: markdownState('Held'), revision: 4}), reader = claims()
  // Disable the cursor shortcut to reach the check that follows the full load.
  db.store.unchanged = async () => false
  for (const marker of [4, {head: 4}]) {
    assert.deepEqual(await poll(db, reader, marker), {payload: null, fences: 1, loaded: true})
  }
  for (const marker of [3, {head: 3}, null, {head: null}]) {
    assert.equal((await poll(db, reader, marker)).payload.revision, 4)
  }
})

test('an idle poll still refuses revoked access and a missing snapshot', async () => {
  for (const [identity, marker] of [
    [claims(), 1],
    [confidentialClaims(5), {head: 0, epochBootstrapped: true}],
  ]) {
    const db = database({authorized: false})
    await assert.rejects(poll(db, identity, marker), error => error instanceof TicketRefused && error.code === 4403)
    assert.equal(db.statements.some(sql => sql.includes('docs_documentsnapshot')), false)
    db.row.authorized = true
    db.row.present = false
    await assert.rejects(poll(db, identity, marker), Unavailable)
  }
})

test('an idle bootstrapped confidential poll loads nothing until the journal head advances', async () => {
  const db = database({state: envelope({kind: 3}), base: 2, journal: [envelope({sequence: 3})]}), reader = confidentialClaims(5)
  const marker = {head: 3, deliveredHead: 3, snapshotEpoch: 5, snapshotBase: 2, epochBootstrapped: true}
  assert.deepEqual(await poll(db, reader, marker), {payload: null, fences: 1, loaded: false})

  // Another editor compacting what this socket already holds leaves nothing to send.
  Object.assign(db.row, {base: 3, journal: [], revision: 2})
  assert.deepEqual(await poll(db, reader, marker), {payload: null, fences: 1, loaded: false})

  const next = envelope({sequence: 4})
  db.row.journal = [next]
  const advanced = await poll(db, reader, marker)
  assert.equal(advanced.fences, 1)
  assert.deepEqual(advanced.payload.envelopes, [next])
  assert.equal(advanced.payload.head, 4)
})

test('a confidential socket without its epoch checkpoint receives it even though the head did not move', async () => {
  const checkpoint = envelope({kind: 3})
  const db = database({state: checkpoint, base: 3}), reader = confidentialClaims(5)
  const waiting = {head: 3, deliveredHead: null, snapshotEpoch: null, snapshotBase: null, epochBootstrapped: false}
  const {payload} = await poll(db, reader, waiting)
  assert.equal(payload.snapshotDelivered, true)
  assert.deepEqual(payload.envelopes, [checkpoint])

  const sent = {...waiting, snapshotEpoch: 5, snapshotBase: 3}
  assert.deepEqual(await poll(db, reader, sent), {payload: null, fences: 1, loaded: false})
  const compactedAgain = await poll(db, reader, {...sent, snapshotBase: 2})
  assert.equal(compactedAgain.payload.snapshotDelivered, true)
})

test('the confidential cursor check never changes what a full load would have delivered', async () => {
  const reader = confidentialClaims(5)
  const snapshots = [
    {state: Buffer.alloc(0), base: 0},
    {state: envelope({epoch: 4, kind: 3}), base: 2},
    {state: envelope({epoch: 5, kind: 3}), base: 2},
  ]
  const journals = [[], [5], [4], [4, 5]].map(epochs => epochs.map((epoch, index) => envelope({epoch, sequence: index + 1})))
  let skipped = 0
  for (const snapshot of snapshots) for (const journal of journals) {
    const checked = database({...snapshot, journal}), full = database({...snapshot, journal})
    full.store.unchanged = async () => false
    for (const head of [null, 0, 1, 2, 3, 4, 5]) for (const deliveredHead of [null, 2])
      for (const snapshotEpoch of [null, 4, 5]) for (const snapshotBase of [null, 0, 2])
        for (const epochBootstrapped of [false, true]) {
          const marker = {head, deliveredHead, snapshotEpoch, snapshotBase, epochBootstrapped}
          const actual = await poll(checked, reader, marker), expected = await poll(full, reader, marker)
          assert.deepEqual(actual.payload, expected.payload, JSON.stringify(marker))
          if (!actual.loaded) skipped += 1
        }
  }
  assert.ok(skipped > 0)
})

test('connected idle sockets are polled without state loads, then receive a change, then close on revocation', async () => {
  const db = database({state: markdownState('Idle')}), key = randomBytes(32), reader = claims()
  const service = createCollabServer({key, store: db.store, origins: new Set(['https://app.example.test']), pollMilliseconds: 10})
  const fences = () => db.statements.filter(sql => sql.includes('docs_collab_fence')).length
  let socket
  try {
    service.server.listen(0, '127.0.0.1')
    await once(service.server, 'listening')
    socket = await join(service, key, reader)

    db.statements.length = 0
    const deadline = Date.now() + 2000
    while (fences() < 5) {
      assert.ok(Date.now() < deadline, 'idle polls did not run')
      await new Promise(resolve => setTimeout(resolve, 5))
    }
    assert.equal(db.statements.some(sql => LOADS_STATE.test(sql)), false)

    const updated = once(socket, 'message')
    db.row.state = markdownState('Changed elsewhere')
    db.row.revision = 2
    await updated

    const closed = once(socket, 'close')
    db.row.authorized = false
    assert.equal((await closed)[0], 4403)
  } finally { socket?.terminate();await service.shutdown() }
})

/** Hold every poll delivery open and count the release turns one round over eight sockets takes. */
async function pollRound(options = {}) {
  const key = randomBytes(32), state = markdownState('Polled'), sockets = [], polled = new Set()
  let gated = false, waiting = [], inFlight = 0, peak = 0, turns = 0
  const store = {
    async admit(_claims, consume) { consume({state, revision: 1}) },
    async deliver(identity) {
      if (!gated) return
      polled.add(identity.identity)
      inFlight += 1
      peak = Math.max(peak, inFlight)
      await new Promise(resolve => waiting.push(resolve))
      inFlight -= 1
    },
  }
  const release = () => { const held = waiting;waiting = [];for (const resume of held) resume() }
  const service = createCollabServer({key, store, origins: new Set(['https://app.example.test']), pollMilliseconds: 5, ...options})
  try {
    service.server.listen(0, '127.0.0.1')
    await once(service.server, 'listening')
    while (sockets.length < 8) sockets.push(await join(service, key, claims()))
    gated = true
    const deadline = Date.now() + 5000
    while (polled.size < 8 || waiting.length) {
      assert.ok(Date.now() < deadline, 'the poll round did not finish')
      // Several intervals pass while deliveries are held, so an overlapping round would show up too.
      await new Promise(resolve => setTimeout(resolve, 25))
      if (!waiting.length) continue
      turns += 1
      release()
    }
    return {peak, turns}
  } finally {
    gated = false
    release()
    for (const socket of sockets) socket.terminate()
    await service.shutdown()
  }
}

test('a poll round checks four sockets at a time and finishes in a quarter of the sequential turns', async () => {
  assert.deepEqual(await pollRound({pollConcurrency: 1}), {peak: 1, turns: 8})
  assert.deepEqual(await pollRound(), {peak: 4, turns: 2})
})
