// @vitest-environment node
// Compiled 9A WASM device behind the worker signer: real Ed25519, real KVKB1 validation.
import { webcrypto } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  deriveCrossSigningSeeds,
  signWithAdmittedDevice,
  type AdmittedSigningScope,
} from './device-signer.worker-core'
import {
  crossSigningSecurityCode,
  type DiscoveredVerificationBundle,
  readSignedVerificationBundle,
  verifyDiscoveredDevices,
} from './confidential-discovery-http'
import initializeNative, {
  BrowserConfidentialDevice,
  BrowserMlsDevice,
} from './native/kodera_rs.js'

const ORG = '01950000-0000-7000-8000-0000000000a1'
const OWNER = '01950000-0000-7000-8000-0000000000b1'
const OTHER_OWNER = '01950000-0000-7000-8000-0000000000b2'
const MEMBER = '01950000-0000-7000-8000-0000000000c1'
const DEVICE = '01950000-0000-7000-8000-0000000000d1'
const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { fatal: true })

const hex = (bytes: Uint8Array) =>
  Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
const b64 = (bytes: Uint8Array) => Buffer.from(bytes).toString('base64')
function owned(bytes: Uint8Array): Uint8Array<ArrayBuffer> {
  const copy = new Uint8Array(bytes.byteLength)
  copy.set(bytes)
  return copy
}
async function sha256(bytes: Uint8Array): Promise<Uint8Array<ArrayBuffer>> {
  return new Uint8Array(await webcrypto.subtle.digest('SHA-256', owned(bytes)))
}
async function verifyEd25519(publicKey: Uint8Array, signature: Uint8Array, message: Uint8Array) {
  const key = await webcrypto.subtle.importKey('raw', owned(publicKey), 'Ed25519', false, [
    'verify',
  ])
  return webcrypto.subtle.verify('Ed25519', key, owned(signature), owned(message))
}
/** Core `signed_statement`: sorted compact JSON of the unsigned body under the relay prefix. */
async function verifyRelay(operation: string, publicKey: Uint8Array, body: Uint8Array) {
  const parsed = JSON.parse(decoder.decode(body)) as Record<string, unknown>
  const unsigned = Object.fromEntries(
    Object.entries(parsed)
      .filter(([key]) => key !== 'signature')
      .sort(([a], [b]) => (a < b ? -1 : 1))
  )
  const transcript = encoder.encode(
    'kodera-e2ee-relay-v1\0' + JSON.stringify([operation, ORG, MEMBER, null, unsigned])
  )
  return verifyEd25519(publicKey, Buffer.from(parsed.signature as string, 'base64'), transcript)
}

interface Admitted {
  scope: AdmittedSigningScope
  publicKey: Uint8Array<ArrayBuffer>
  kwe1: Uint8Array<ArrayBuffer>
}
/** Native create, then native admission, wrapped as the worker stores it (KWE1 over KDV1). */
async function admittedDevice(): Promise<Admitted> {
  const seed = webcrypto.getRandomValues(new Uint8Array(32))
  const vaultId = webcrypto.getRandomValues(new Uint8Array(16))
  vaultId[6] = ((vaultId[6] ?? 0) & 0x0f) | 0x40
  vaultId[8] = ((vaultId[8] ?? 0) & 0x3f) | 0x80
  let created: Uint8Array<ArrayBuffer> | undefined
  const creator = new BrowserMlsDevice(
    {
      checkCurrent: () => true,
      async compareAndSwapDevice(text: string, sealed: Uint8Array) {
        const meta = JSON.parse(text) as { devicePublicKey: string }
        created = owned(sealed)
        const ack = new Uint8Array(192)
        let offset = 0
        for (const chunk of [
          encoder.encode('KDA1'),
          encoder.encode(OWNER),
          encoder.encode(ORG),
          encoder.encode(MEMBER),
          Buffer.from(meta.devicePublicKey, 'hex'),
        ]) {
          ack.set(chunk, offset)
          offset += chunk.byteLength
        }
        const view = new DataView(ack.buffer)
        view.setBigUint64(offset, 0n)
        view.setBigUint64(offset + 8, 1n)
        ack.set(await sha256(created), offset + 16)
        return ack
      },
    },
    OWNER,
    ORG,
    MEMBER
  )
  await creator.createDevice(encoder.encode('signer-test'), seed, true)
  const publicKey = owned(creator.publicKey() as Uint8Array)
  creator.close()
  creator.free()
  const admitter = new BrowserConfidentialDevice(
    {
      checkCurrent: () => true,
      async compareAndSwapDevice(text: string, sealed: Uint8Array) {
        const meta = JSON.parse(text) as { deviceGeneration: number }
        return {
          deviceGeneration: meta.deviceGeneration,
          sealedDeviceSha256: hex(await sha256(sealed)),
        }
      },
    },
    OWNER,
    ORG,
    MEMBER,
    DEVICE
  )
  const admitted = (await admitter.admitDevice(publicKey, 1, created!, seed)) as {
    generation: number
    sealedDevice: Uint8Array
  }
  admitter.close()
  admitter.free()
  const kdv1 = owned(admitted.sealedDevice)
  const kwe1 = new Uint8Array(56 + kdv1.byteLength)
  kwe1.set(encoder.encode('KWE1'))
  kwe1.set(vaultId, 4)
  kwe1.set(seed, 20)
  new DataView(kwe1.buffer).setUint32(52, kdv1.byteLength)
  kwe1.set(kdv1, 56)
  return {
    publicKey,
    kwe1,
    scope: {
      ownerId: OWNER,
      organisationId: ORG,
      membershipId: MEMBER,
      deviceId: DEVICE,
      devicePublicKey: hex(publicKey),
      nativeGeneration: admitted.generation,
    },
  }
}
async function capsuleFor(device: Admitted, accountId: string, epoch: number) {
  const sealer = new BrowserConfidentialDevice(
    { checkCurrent: () => true, compareAndSwapDevice: () => Promise.reject(new Error('Storage')) },
    OWNER,
    ORG,
    MEMBER,
    DEVICE
  )
  await sealer.openDevice(
    device.publicKey,
    device.scope.nativeGeneration,
    device.kwe1.slice(),
    null
  )
  try {
    return owned(
      sealer.sealKvkb1Capsule(
        accountId,
        epoch,
        'recovery-key',
        0,
        webcrypto.getRandomValues(new Uint8Array(32)),
        null,
        encoder.encode('sealed device vault snapshot')
      )
    )
  } finally {
    sealer.close()
    sealer.free()
  }
}

describe('admitted-device signer over the compiled WASM device', () => {
  let device: Admitted
  beforeAll(async () => {
    const wasm = await readFile(
      fileURLToPath(new URL('./native/kodera_rs_bg.wasm', import.meta.url))
    )
    await initializeNative({ module_or_path: wasm })
  })
  beforeEach(async () => {
    vi.stubGlobal('crypto', webcrypto)
    device = await admittedDevice()
  })
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('signs the exact publish-key-backup request Core verifies, for the owner capsule only', async () => {
    const capsule = await capsuleFor(device, OWNER, 2)
    const body = await signWithAdmittedDevice(
      BrowserConfidentialDevice,
      device.scope,
      device.kwe1,
      'sign-key-backup',
      { backupEpoch: 2, capsule },
      () => undefined
    )
    const parsed = JSON.parse(decoder.decode(body)) as Record<string, unknown>
    expect(Object.keys(parsed).sort()).toEqual(['backupEpoch', 'capsule', 'deviceId', 'signature'])
    expect(parsed).toMatchObject({ deviceId: DEVICE, backupEpoch: 2, capsule: b64(capsule) })
    expect(await verifyRelay('publish-key-backup', device.publicKey, body)).toBe(true)
    expect(await verifyRelay('publish-verification-bundle', device.publicKey, body)).toBe(false)

    // Header bound to another account or epoch: the native validator refuses before signing.
    const foreign = await capsuleFor(device, OTHER_OWNER, 2)
    await expect(
      signWithAdmittedDevice(
        BrowserConfidentialDevice,
        device.scope,
        device.kwe1,
        'sign-key-backup',
        { backupEpoch: 2, capsule: foreign },
        () => undefined
      )
    ).rejects.toBe('InvalidInput')
    await expect(
      signWithAdmittedDevice(
        BrowserConfidentialDevice,
        device.scope,
        device.kwe1,
        'sign-key-backup',
        { backupEpoch: 3, capsule },
        () => undefined
      )
    ).rejects.toBe('InvalidInput')
  })

  it('publishes a bundle whose statements verify client-side and whose keys are stable per device', async () => {
    const sign = (revision: number, scope = device.scope) =>
      signWithAdmittedDevice(
        BrowserConfidentialDevice,
        scope,
        device.kwe1,
        'sign-verification-bundle',
        { revision },
        () => undefined
      )
    const first = await sign(1)
    expect(await verifyRelay('publish-verification-bundle', device.publicKey, first)).toBe(true)
    const bundle = JSON.parse(decoder.decode(first)) as Omit<
      DiscoveredVerificationBundle,
      'signingKey' | 'membershipId'
    >
    const discovered = await verifyDiscoveredDevices(ORG, {
      roomId: ORG,
      channelId: ORG,
      epoch: 1,
      algorithm: 'io.kodera.mls.v1',
      rekeyRequired: false,
      deviceIds: [DEVICE],
      commitSequence: 1,
      commitDigest: '0'.repeat(64),
      acceptedAt: '2026-11-24T12:00:00Z',
      verificationBundles: [
        {
          ...bundle,
          signingKey: b64(device.publicKey),
          membershipId: MEMBER,
        },
      ],
    })
    const own = readSignedVerificationBundle(first)
    expect(discovered).toEqual([
      {
        deviceId: DEVICE,
        state: 'signed',
        revision: 1,
        code: await crossSigningSecurityCode(ORG, DEVICE, own.masterKey),
      },
    ])
    // Same vault and scope: same master key at the next revision (restarts keep the identity).
    const second = readSignedVerificationBundle(await sign(2))
    expect(second).toEqual({ deviceId: DEVICE, revision: 2, masterKey: own.masterKey })
    // The seeds never leave the worker: neither appears in the public request.
    const seeds = await deriveCrossSigningSeeds(device.kwe1.slice(20, 52), device.scope)
    const text = decoder.decode(first)
    expect(text).not.toContain(b64(seeds.master))
    expect(text).not.toContain(b64(seeds.selfSigning))
    const other = await deriveCrossSigningSeeds(device.kwe1.slice(20, 52), {
      ...device.scope,
      membershipId: OTHER_OWNER,
    })
    expect(hex(other.master)).not.toBe(hex(seeds.master))
  })

  it('refuses when the worker fence or the bound generation is no longer current', async () => {
    let current = true
    await expect(
      signWithAdmittedDevice(
        BrowserConfidentialDevice,
        device.scope,
        device.kwe1,
        'sign-verification-bundle',
        { revision: 1 },
        () => {
          if (!current) throw new Error('retired')
          current = false
        }
      )
    ).rejects.toBeDefined()
    await expect(
      signWithAdmittedDevice(
        BrowserConfidentialDevice,
        { ...device.scope, nativeGeneration: device.scope.nativeGeneration + 1 },
        device.kwe1,
        'sign-verification-bundle',
        { revision: 1 },
        () => undefined
      )
    ).rejects.toBeDefined()
    await expect(
      signWithAdmittedDevice(
        BrowserConfidentialDevice,
        { ...device.scope, deviceId: OTHER_OWNER },
        device.kwe1,
        'sign-verification-bundle',
        { revision: 1 },
        () => undefined
      )
    ).rejects.toBeDefined()
  })
})
