// Reproducible WebCrypto fixtures; all inputs are public synthetic test data.
import { webcrypto, pbkdf2Sync, createPrivateKey, createPublicKey } from 'node:crypto'
import { writeFileSync } from 'node:fs'
const { subtle } = webcrypto
const utf8 = (text) => Buffer.from(text, 'utf8')
const hex = (bytes) => Buffer.from(bytes).toString('hex')
const u32 = (n) => { const out = Buffer.alloc(4); out.writeUInt32BE(n); return out }
const hkdf = async (seed, salt, info, bits = 256) => {
  const key = await subtle.importKey('raw', seed, 'HKDF', false, ['deriveBits'])
  return Buffer.from(await subtle.deriveBits({ name: 'HKDF', hash: 'SHA-256', salt, info }, key, bits))
}
const seal = async (key, nonce, aad, plain) => {
  const imported = await subtle.importKey('raw', key, 'AES-GCM', false, ['encrypt'])
  return Buffer.from(await subtle.encrypt({ name: 'AES-GCM', iv: nonce, additionalData: aad }, imported, plain))
}
const uuid = (suffix) => `01950000-0000-7000-8000-${suffix.padStart(12, '0')}`
const scope = { vault_id: uuid('a0'), account_id: uuid('a1'), org_id: uuid('a2'), membership_id: uuid('a3'), device_key: '24'.repeat(32) }
const hostSecret = Buffer.alloc(32, 0x11), seed = Buffer.alloc(32, 0x22), salt = Buffer.alloc(32, 0x33), nonce = Buffer.alloc(12, 0x44)
const tuple = Buffer.concat(Object.values(scope).flatMap((f) => [u32(utf8(f).length), utf8(f)]))
const info = Buffer.concat([utf8('kodera-mobile-vault-env-v1\0'), tuple, u32(7)])
const key = await hkdf(hostSecret, salt, info)
const header = Buffer.concat([utf8('KMVE1'), Buffer.from([1]), u32(7), salt, nonce, tuple])
const kmve1 = Buffer.concat([header, await seal(key, nonce, header, seed)])
const roomScope = { owner_id: scope.account_id, org_id: scope.org_id, membership_id: scope.membership_id, device_public_key: scope.device_key, device_id: uuid('a4'), room_id: uuid('a5') }
const historyKey = await hkdf(seed, utf8('kodera-room-history-salt-v1'), utf8(`kodera-room-history-v1\0${roomScope.org_id}\0${roomScope.membership_id}\0${roomScope.device_id}\0${roomScope.room_id}`))
const aad = (magic) => `${magic}\0${roomScope.owner_id}\0${roomScope.org_id}\0${roomScope.membership_id}\0${roomScope.device_public_key}\0${roomScope.room_id}`
const parked = { id: uuid('b1'), body: Buffer.from('{"commit":1}').toString('base64'), targets: [{ deviceId: uuid('b2'), publicKey: Buffer.alloc(32, 0x55).toString('base64') }] }
const marks3 = { v: 3, room: 9, confirmed: 4, stop: null }
const marks4 = { v: 4, room: 9, confirmed: 4, stop: null, parked }
const history = [{ sequence: 4, senderDeviceId: roomScope.device_id, own: false, message: { text: 'héllo 🔐', attachments: [] } }]
const record = async (magic, aad, object) => Buffer.concat([utf8(magic), nonce, await seal(historyKey, nonce, utf8(aad), utf8(JSON.stringify(object)))])
const archive = Buffer.concat([utf8('KWE1'), Buffer.from(scope.vault_id.replaceAll('-', ''), 'hex'), seed, u32(36), utf8('KDV1'), Buffer.alloc(32, 0x66)])
const backupSalt = salt.subarray(0, 16), backupIv = nonce
const backupAad = [ 'kodera-zk-key-backup', 1, scope.org_id, scope.account_id, 0xffff_ffff, 'recovery-key', 0 ]
const backupHeader = utf8(JSON.stringify([...backupAad, backupSalt.toString('base64'), backupIv.toString('base64')]))
const backupKey = await hkdf(hostSecret, backupSalt, utf8(JSON.stringify(backupAad)))
const backup = Buffer.concat([utf8('KVKB1'), u32(backupHeader.length), backupHeader, await seal(backupKey, backupIv, utf8(JSON.stringify(backupAad)), archive)])
const passphrases = ['plain ASCII', 'café 東京', 'correct 🔐 horse']
const crossSigningDomainLabel = 'kodera-cross-signing-seed-salt-v1'
const crossSeeds = await hkdf(seed, utf8(crossSigningDomainLabel), utf8(`kodera-cross-signing-seeds-v1\0${roomScope.org_id}\0${roomScope.membership_id}\0${roomScope.device_id}`), 512)
const masterPrivate = createPrivateKey({ key: Buffer.concat([Buffer.from('302e020100300506032b657004220420', 'hex'), crossSeeds.subarray(0, 32)]), format: 'der', type: 'pkcs8' })
const masterPublic = createPublicKey(masterPrivate).export({ format: 'der', type: 'spki' }).subarray(-32)
const securityDigest = Buffer.from(await subtle.digest('SHA-256', Buffer.concat([utf8(`kodera-cross-signing-code-v1\0${roomScope.org_id}\0${roomScope.device_id}\0`), masterPublic])))
const securityCode = Array.from({ length: 8 }, (_, i) => String(securityDigest.readUInt32BE(i * 4) % 10_000).padStart(4, '0'))
const fixture = { scope, roomScope, sampleSalt32Hex: hex(salt), sampleSalt16Hex: hex(backupSalt), zeroSalt16Hex: hex(Buffer.alloc(16)), sampleNonce12Hex: hex(nonce), crossSigningDomainLabel, crossSeedsHex: hex(crossSeeds), masterPublicHex: hex(masterPublic), securityCode, infoHex: hex(info), envelopeDerivedHex: hex(key), kmve1Hex: hex(kmve1), historyDerivedHex: hex(historyKey),
  marks3Hex: hex(await record('KRM1', `${aad('KRM1')}\0${9}`, marks3)), marks4Hex: hex(await record('KRM1', `${aad('KRM1')}\0${9}`, marks4)),
  historyHex: hex(await record('KRY1', aad('KRY1'), history)), kwe1Hex: hex(archive), kvkb1Hex: hex(backup),
  pbkdf2: passphrases.map((passphrase) => ({ passphrase, utf8Hex: hex(utf8(passphrase)), iterations: 600_000, saltHex: hex(backupSalt), pbkdf2DerivedHex: hex(pbkdf2Sync(utf8(passphrase), backupSalt, 600_000, 32, 'sha512')) })) }
writeFileSync(new URL('./confidential-g01.json', import.meta.url), `${JSON.stringify(fixture, null, 2)}\n`)
