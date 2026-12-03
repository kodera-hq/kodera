// Public deterministic fixtures using the browser worker's exact Web Crypto operations.
// Run from the repository root with Node; no product keys or vault state are used.
import { webcrypto } from 'node:crypto'
import { writeFileSync } from 'node:fs'
const { subtle } = webcrypto
const encoder = new TextEncoder()
const org = '01950000-0000-7000-8000-0000000000a1'
const account = '01950000-0000-7000-8000-0000000000b1'
const salt = Uint8Array.from({ length: 16 }, (_, i) => i)
const iv = Uint8Array.from({ length: 12 }, (_, i) => i + 16)
const plaintext = encoder.encode('Public cross-client KVKB1 fixture: café 🔐\u0000')
const rows = ['# name\tkind\titerations\tepoch\tsecretHex\tplaintextHex\tcapsuleBase64\tcapsuleSha256\trecoveryKey']
for (const [name, kind, count, epoch, secret] of [
  ['recovery', 'recovery-key', 0, 1, Uint8Array.from({ length: 32 }, (_, i) => i)],
  ['passphrase', 'passphrase', 600000, 2, encoder.encode('Public café 🔐 passphrase')],
  ['passphrase-ceiling', 'passphrase', 2000000, 4294967295, encoder.encode('Public ASCII passphrase')],
]) {
  const aadFields = ['kodera-zk-key-backup', 1, org, account, epoch, kind, count]
  const aad = encoder.encode(JSON.stringify(aadFields))
  const hardened = kind === 'passphrase' ? await subtle.deriveBits(
    { name: 'PBKDF2', hash: 'SHA-512', salt, iterations: count },
    await subtle.importKey('raw', secret, 'PBKDF2', false, ['deriveBits']), 256
  ) : secret
  const key = await subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt, info: aad },
    await subtle.importKey('raw', hardened, 'HKDF', false, ['deriveKey']),
    { name: 'AES-GCM', length: 256 }, false, ['encrypt']
  )
  const encrypted = new Uint8Array(await subtle.encrypt({ name: 'AES-GCM', iv, additionalData: aad, tagLength: 128 }, key, plaintext))
  const header = encoder.encode(JSON.stringify([...aadFields, Buffer.from(salt).toString('base64'), Buffer.from(iv).toString('base64')]))
  const capsule = Buffer.alloc(9 + header.length + encrypted.length)
  capsule.write('KVKB1'); capsule.writeUInt32BE(header.length, 5)
  capsule.set(header, 9); capsule.set(encrypted, 9 + header.length)
  const digest = Buffer.from(await subtle.digest('SHA-256', capsule)).toString('hex')
  const checksum = Buffer.from(await subtle.digest('SHA-256', secret)).subarray(0, 2)
  const recovery = kind === 'recovery-key' ? (Buffer.from(secret).toString('hex') + checksum.toString('hex')).match(/.{4}/g).join('-') : '-'
  rows.push([name, kind, count, epoch, Buffer.from(secret).toString('hex'), Buffer.from(plaintext).toString('hex'), capsule.toString('base64'), digest, recovery].join('\t'))
}
const text = rows.join('\n') + '\n'
writeFileSync('apps/ios/fixtures/kvkb1-web-v1.tsv', text)
writeFileSync('apps/android/domain/src/test/resources/kvkb1-web-v1.tsv', text)
