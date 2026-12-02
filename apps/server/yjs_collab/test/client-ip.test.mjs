import test from 'node:test'
import assert from 'node:assert/strict'
import { clientIpKey, resolveUpgradeClientIp } from '../socket-server.mjs'

test('client IP buckets normalize mapped IPv4 and whole IPv6 /64 prefixes', () => {
  assert.equal(clientIpKey('::ffff:127.0.0.1'), clientIpKey('127.0.0.1'))
  assert.equal(clientIpKey('::ffff:7f00:1'), clientIpKey('127.0.0.1'))
  assert.equal(clientIpKey('2001:db8:0:1::1'), clientIpKey('2001:0db8:0000:0001:ffff:ffff:ffff:ffff'))
  assert.notEqual(clientIpKey('2001:db8:0:1::1'), clientIpKey('2001:db8:0:2::1'))
  assert.equal(resolveUpgradeClientIp('172.18.0.2', '203.0.113.7'), '203.0.113.7')
  assert.equal(resolveUpgradeClientIp('172.18.0.2', '198.51.100.1, 203.0.113.7, 10.250.1.2'), '203.0.113.7')
  assert.equal(resolveUpgradeClientIp('172.18.0.2', undefined), null)
  assert.equal(resolveUpgradeClientIp('192.0.2.1', '203.0.113.99'), '192.0.2.1')
})
