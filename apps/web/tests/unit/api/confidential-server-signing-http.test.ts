// Exact-bytes publication and strict discovery parsing over the generated client and MSW.
// Signatures are real WebCrypto Ed25519; no Core, worker or native device is involved.
import { HttpResponse, http } from 'msw'
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { setTokenProvider } from '@/api/client'
import {
  ConfidentialVerificationConflictError,
  crossSigningSecurityCode,
  discoverConfidentialRoom,
  parseConfidentialRoomDiscovery,
  publishSignedVerificationBundle,
  verificationStatement,
  verifyDiscoveredDevices,
} from '@/features/confidential/confidential-discovery-http'
import {
  ConfidentialKeyBackupConflictError,
  publishSignedConfidentialKeyBackup,
} from '@/features/confidential/key-backup-http'
import { resetIdempotencyStore } from '@/mocks/generated/handlers'
import { server } from '@/mocks/server'

const BASE = 'https://core.test/api/v1'
const ORG = '01950000-0000-7000-8000-0000000000a1'
const ROOM = '01950000-0000-7000-8000-0000000000e1'
const MEMBER = '01950000-0000-7000-8000-0000000000c1'
const DEVICE = '01950000-0000-7000-8000-0000000000d1'
const PEER = '01950000-0000-7000-8000-0000000000d2'
const IDEMPOTENCY = '01950000-0000-7000-8000-0000000000f1'
const encoder = new TextEncoder()
const b64 = (bytes: Uint8Array) => btoa(String.fromCharCode(...bytes))
const sig = (fill: number) => b64(new Uint8Array(64).fill(fill))
const key = (fill: number) => b64(new Uint8Array(32).fill(fill))

beforeAll(() => server.listen({ onUnhandledFrame: 'error' }))
beforeEach(() => {
  vi.stubEnv('VITE_CORE_API_URL', BASE)
  setTokenProvider(() => undefined)
})
afterEach(() => {
  server.resetHandlers()
  resetIdempotencyStore()
  vi.unstubAllEnvs()
})
afterAll(() => server.close())

async function signedBundle(deviceId: string, revision: number) {
  const pair = async () =>
    (await crypto.subtle.generateKey({ name: 'Ed25519' }, true, [
      'sign',
      'verify',
    ])) as CryptoKeyPair
  const master = await pair(),
    selfSigning = await pair()
  const raw = async (k: CryptoKey) => new Uint8Array(await crypto.subtle.exportKey('raw', k))
  const bundle = {
    deviceId,
    revision,
    masterKey: b64(await raw(master.publicKey)),
    selfSigningKey: b64(await raw(selfSigning.publicKey)),
    signingKey: key(9),
    membershipId: MEMBER,
  }
  const sign = async (k: CryptoKey, purpose: 'self-signing-key' | 'device-verification') =>
    b64(
      new Uint8Array(
        await crypto.subtle.sign(
          { name: 'Ed25519' },
          k,
          verificationStatement(ORG, bundle, purpose)
        )
      )
    )
  return {
    ...bundle,
    crossSigningSignature: await sign(master.privateKey, 'self-signing-key'),
    deviceSignature: await sign(selfSigning.privateKey, 'device-verification'),
    signature: sig(3),
  }
}
function discovery(overrides: Record<string, unknown> = {}) {
  return {
    roomId: ROOM,
    channelId: ROOM,
    epoch: 4,
    algorithm: 'io.kodera.mls.v1',
    rekeyRequired: false,
    deviceIds: [DEVICE, PEER],
    commitSequence: 7,
    commitDigest: 'a'.repeat(64),
    acceptedAt: '2026-11-24T12:00:00Z',
    verificationBundles: [],
    ...overrides,
  }
}

describe('signed key-backup publication', () => {
  const body = encoder.encode(
    `{"deviceId":"${DEVICE}","backupEpoch":2,"capsule":"${b64(new Uint8Array(42))}","signature":"${sig(1)}"}`
  )
  it('sends the device-signed bytes verbatim under the caller key and parses the receipt', async () => {
    let seen: { text: string; key: string | null } | undefined
    server.use(
      http.post('*/confidential/key-backup', async ({ request }) => {
        seen = { text: await request.text(), key: request.headers.get('Idempotency-Key') }
        return HttpResponse.json(
          {
            backupEpoch: 2,
            kdfKind: 'recovery-key',
            iterations: 0,
            capsuleSha256: 'b'.repeat(64),
            sourceDeviceId: DEVICE,
            publishedAt: '2026-11-24T12:00:00Z',
          },
          { status: 201 }
        )
      })
    )
    const published = await publishSignedConfidentialKeyBackup(ORG, body, IDEMPOTENCY)
    expect(seen).toEqual({ text: new TextDecoder().decode(body), key: IDEMPOTENCY })
    expect(published).toMatchObject({ backupEpoch: 2, sourceDeviceId: DEVICE })
  })
  it('surfaces the next epoch Core names on conflict', async () => {
    server.use(
      http.post('*/confidential/key-backup', () =>
        HttpResponse.json(
          { type: 'about:blank', title: 'Conflict', status: 409 },
          {
            status: 409,
            headers: {
              'Content-Type': 'application/problem+json',
              'X-Kodera-Next-Backup-Epoch': '5',
            },
          }
        )
      )
    )
    const failure = await publishSignedConfidentialKeyBackup(ORG, body, IDEMPOTENCY).catch(
      (e: unknown) => e
    )
    expect(failure).toBeInstanceOf(ConfidentialKeyBackupConflictError)
    expect((failure as ConfidentialKeyBackupConflictError).nextBackupEpoch).toBe(5)
  })
  it('refuses an invalid key before any request', async () => {
    await expect(publishSignedConfidentialKeyBackup(ORG, body, 'not-a-uuid')).rejects.toThrow()
  })
})

describe('signed verification-bundle publication', () => {
  async function body(revision: number) {
    const bundle = await signedBundle(DEVICE, revision)
    const { signingKey: _s, membershipId: _m, ...signed } = bundle
    return encoder.encode(JSON.stringify(signed))
  }
  it('sends exact bytes and requires the receipt to name the signed device and revision', async () => {
    const signed = await body(1)
    let seen = ''
    server.use(
      http.post('*/confidential/verification-bundles', async ({ request }) => {
        seen = await request.text()
        return HttpResponse.json({ deviceId: DEVICE, revision: 1 }, { status: 201 })
      })
    )
    expect(await publishSignedVerificationBundle(ORG, signed, IDEMPOTENCY)).toEqual({
      deviceId: DEVICE,
      revision: 1,
    })
    expect(seen).toBe(new TextDecoder().decode(signed))
    server.use(
      http.post('*/confidential/verification-bundles', () =>
        HttpResponse.json({ deviceId: PEER, revision: 1 }, { status: 201 })
      )
    )
    await expect(publishSignedVerificationBundle(ORG, signed, IDEMPOTENCY)).rejects.toThrow(
      /Malformed/
    )
  })
  it.each([
    ['3', 3],
    ['0', null],
    ['x', null],
  ])('maps a 409 next-revision header %s to %s', async (header, expected) => {
    server.use(
      http.post('*/confidential/verification-bundles', () =>
        HttpResponse.json(
          { type: 'about:blank', title: 'Conflict', status: 409 },
          {
            status: 409,
            headers: {
              'Content-Type': 'application/problem+json',
              'X-Kodera-Next-Verification-Revision': header,
            },
          }
        )
      )
    )
    const failure = await publishSignedVerificationBundle(ORG, await body(2), IDEMPOTENCY).catch(
      (e: unknown) => e
    )
    expect(failure).toBeInstanceOf(ConfidentialVerificationConflictError)
    expect((failure as ConfidentialVerificationConflictError).nextRevision).toBe(expected)
  })
})

describe('confidential room discovery', () => {
  it('queries with the caller device and verifies each bundle locally', async () => {
    const good = await signedBundle(DEVICE, 2)
    const forged = { ...(await signedBundle(PEER, 1)), deviceSignature: sig(5) }
    let query: string | null = null
    server.use(
      http.get('*/confidential/rooms/:room/discovery', ({ request }) => {
        query = new URL(request.url).searchParams.get('deviceId')
        return HttpResponse.json(discovery({ verificationBundles: [good, forged] }))
      })
    )
    const room = await discoverConfidentialRoom(ORG, ROOM, DEVICE)
    expect(query).toBe(DEVICE)
    const devices = await verifyDiscoveredDevices(ORG, room)
    expect(devices).toEqual([
      {
        deviceId: DEVICE,
        state: 'signed',
        revision: 2,
        code: await crossSigningSecurityCode(ORG, DEVICE, good.masterKey),
      },
      { deviceId: PEER, state: 'invalid', revision: 1, code: null },
    ])
    // Another workspace: the same bytes no longer verify (statements bind the organisation).
    const elsewhere = await verifyDiscoveredDevices(ROOM, room)
    expect(elsewhere.map((d) => d.state)).toEqual(['invalid', 'invalid'])
    expect(
      (await verifyDiscoveredDevices(ORG, { ...room, verificationBundles: [] })).map((d) => d.state)
    ).toEqual(['missing', 'missing'])
  })
  it('rejects malformed, duplicated or foreign discovery data', async () => {
    const good = await signedBundle(DEVICE, 1)
    expect(parseConfidentialRoomDiscovery(discovery())).toMatchObject({ epoch: 4 })
    for (const bad of [
      discovery({ extra: true }),
      discovery({ deviceIds: [DEVICE, DEVICE] }),
      discovery({ algorithm: 'other' }),
      discovery({ commitSequence: -1 }),
      discovery({ commitDigest: 'A'.repeat(64) }),
      discovery({ verificationBundles: [{ ...good, deviceId: ROOM }] }),
      discovery({ verificationBundles: [{ ...good, masterKey: key(1).slice(0, -4) }] }),
      discovery({ verificationBundles: [good, good] }),
    ])
      expect(() => parseConfidentialRoomDiscovery(bad)).toThrow()
    await expect(discoverConfidentialRoom(ORG, 'room', DEVICE)).rejects.toThrow()
  })
  it('derives eight decimal groups that differ per device and per key', async () => {
    const code = await crossSigningSecurityCode(ORG, DEVICE, key(4))
    expect(code).toHaveLength(8)
    for (const group of code) expect(group).toMatch(/^[0-9]{4}$/)
    expect(await crossSigningSecurityCode(ORG, PEER, key(4))).not.toEqual(code)
    expect(await crossSigningSecurityCode(ORG, DEVICE, key(5))).not.toEqual(code)
  })
})
