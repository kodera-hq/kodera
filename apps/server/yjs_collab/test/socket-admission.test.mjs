import test from 'node:test'
import assert from 'node:assert/strict'
import { Duplex } from 'node:stream'
import { createHmac, randomBytes, randomUUID } from 'node:crypto'
import { setImmediate } from 'node:timers/promises'
import { createCollabServer } from '../socket-server.mjs'
import { load, replace } from '../engine.mjs'

class Transport extends Duplex {
  constructor(remoteAddress) { super();this.remoteAddress = remoteAddress;this.written = [] }
  _read() {}
  _write(data, _encoding, callback) { this.written.push(Buffer.from(data));callback() }
  setTimeout() {}
  setNoDelay() {}
}

function upgrade(service, ip) {
  const socket = new Transport(ip)
  service.server.emit('upgrade', {
    url: '/documents/collab', method: 'GET',
    headers: {origin: 'https://app.example.test', upgrade: 'websocket',
      'sec-websocket-key': randomBytes(16).toString('base64'), 'sec-websocket-version': '13'},
    socket,
  }, socket, Buffer.alloc(0))
  return socket
}

test('eight upgrades from one IP admit two, while another IP authenticates and releases its bucket', async () => {
  const key = randomBytes(32), doc = load()
  const state = replace(doc, 'Shared document').state
  const admitted = []
  const store = {
    async admit(claims, consume) { admitted.push(claims);consume({state, revision: 1}) },
    async emit(_claims, consume) { consume() },
  }
  const service = createCollabServer({key, store, origins: new Set(['https://app.example.test']), pollMilliseconds: 100000})
  const transports = []
  try {
    for (let i = 0; i < 8; i++) transports.push(upgrade(service, i % 2 ? '::ffff:192.0.2.1' : '192.0.2.1'))
    assert.equal(service.wss.clients.size, 2)
    assert.equal(transports.filter(socket => socket.written[0].toString().startsWith('HTTP/1.1 403')).length, 6)
    for (let i = 0; i < 3; i++) {
      transports.push(upgrade(service, '192.0.2.2'))
      const peer = [...service.wss.clients].at(-1)
      const now = Math.floor(Date.now() / 1000)
      const claims = {v: 1, organisation: randomUUID(), document: randomUUID(), membership: randomUUID(),
        identity: randomUUID(), issuer: 'https://id.example.test/realms/test', subject: randomUUID(),
        role: 'viewer', issued: now, expires: now + 60, nonce: randomUUID()}
      const body = Buffer.from(JSON.stringify(claims)).toString('base64url')
      const token = body + '.' + createHmac('sha256', key).update(body).digest('base64url')
      peer.emit('message', Buffer.from(JSON.stringify({type: 'auth', token})), false)
      await setImmediate()
      assert.equal(peer.anonymous, false)
      assert.equal(peer.claims.identity, claims.identity)
    }
    assert.equal(admitted.length, 3)
    const first = [...service.wss.clients][0]
    first.terminate()
    await setImmediate()
    transports.push(upgrade(service, '192.0.2.1'))
    assert.equal([...service.wss.clients].filter(peer => peer.anonymous).length, 2)
  } finally { await service.shutdown();for (const socket of transports) socket.destroy();doc.destroy() }
})

test('global unauthenticated admission remains independently configurable', async () => {
  const service = createCollabServer({key: randomBytes(32), store: {}, origins: new Set(['https://app.example.test']),
    maxUnauthenticated: 3, maxUnauthenticatedPerIp: 2})
  const transports = []
  try {
    for (let i = 1; i <= 4; i++) transports.push(upgrade(service, `192.0.2.${i}`))
    assert.equal(service.wss.clients.size, 3)
    assert.match(transports.at(-1).written[0].toString(), /403 Forbidden/)
  } finally { await service.shutdown();for (const socket of transports) socket.destroy() }
})
