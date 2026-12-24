import test from 'node:test'
import assert from 'node:assert/strict'
import { randomBytes } from 'node:crypto'
import { configuration } from '../configuration.mjs'
function settings() {
  return {DATABASE_URL: 'postgresql://unit:' + randomBytes(24).toString('base64url') + '@db:5432/core', KODERA_COLLAB_TICKET_KEY: randomBytes(32).toString('base64url'), KODERA_COLLAB_ALLOWED_ORIGINS: 'https://community.example.org'}
}
test('native service requires explicit application settings and exact HTTPS origins', () => {
  assert.equal(configuration(settings()).port, 8098)
  for (const patch of [
    {KODERA_COLLAB_TICKET_KEY: ''}, {KODERA_COLLAB_TICKET_KEY: randomBytes(16).toString('base64url')},
    {KODERA_COLLAB_ALLOWED_ORIGINS: 'https://*.example.org'}, {KODERA_COLLAB_ALLOWED_ORIGINS: 'https://community.example.org/'},
    {KODERA_COLLAB_ALLOWED_ORIGINS: 'http://community.example.org'}, {KODERA_COLLAB_PORT: '0'},
    {DATABASE_URL: 'https://example.org'}, {SCW_SECRET_KEY: randomBytes(32).toString('hex')},
    {DATABASE_URL: settings().DATABASE_URL + '?options=-c%20role=kodera_collab'},
    {DATABASE_URL: settings().DATABASE_URL + '#fragment'},
    {PGOPTIONS: '-c session_authorization=kodera_collab'},
  ]) assert.throws(() => configuration({...settings(), ...patch}), /collaboration configuration refused/)
})
test('connection capacity is bounded and one organisation cannot be granted more than the service', () => {
  const capacity = patch => {
    const {maxConnections, maxConnectionsPerOrg} = configuration({...settings(), ...patch})
    return [maxConnections, maxConnectionsPerOrg]
  }
  assert.deepEqual(capacity({}), [64, 32])
  assert.deepEqual(capacity({KODERA_COLLAB_MAX_CONNECTIONS: '512', KODERA_COLLAB_MAX_CONNECTIONS_PER_ORG: '128'}), [512, 128])
  assert.deepEqual(capacity({KODERA_COLLAB_MAX_CONNECTIONS: '4096'}), [4096, 32])
  assert.deepEqual(capacity({KODERA_COLLAB_MAX_CONNECTIONS: '20'}), [20, 20])
  assert.deepEqual(capacity({KODERA_COLLAB_MAX_CONNECTIONS_PER_ORG: '64'}), [64, 64])
  for (const name of ['KODERA_COLLAB_MAX_CONNECTIONS', 'KODERA_COLLAB_MAX_CONNECTIONS_PER_ORG']) {
    for (const value of ['', '0', '-1', '1.5', '1e2', '0x10', ' 64', 'unlimited', '4097', '99999']) {
      assert.throws(() => configuration({...settings(), [name]: value}), /collaboration configuration refused/, `${name}=${value}`)
    }
  }
  assert.throws(() => configuration({...settings(), KODERA_COLLAB_MAX_CONNECTIONS_PER_ORG: '65'}), /collaboration configuration refused/)
  assert.throws(() => configuration({...settings(), KODERA_COLLAB_MAX_CONNECTIONS: '40',KODERA_COLLAB_MAX_CONNECTIONS_PER_ORG: '41'}), /collaboration configuration refused/)
})
