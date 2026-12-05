import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import axe from 'axe-core'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import i18n, { ensureNamespaces } from '../../i18n'
import { clearLocalSessionStorage } from '../../auth/localSession'
import { ApiProblem } from '../../api/client'
import {
  ConfidentialVerificationConflictError,
  crossSigningSecurityCode,
  verificationStatement,
} from '../confidential/confidential-discovery-http'
import SecuritySettings from './SecuritySettings'

const mocks = vi.hoisted(() => ({
  crossClose: vi.fn(),
  backupClose: vi.fn(),
  vaultClose: vi.fn(),
  available: true,
  identity: vi.fn(),
  codes: vi.fn(),
  endorse: vi.fn(),
  verify: vi.fn(),
  seal: vi.fn(),
  restore: vi.fn(),
  advanceEpoch: vi.fn(),
  getRemote: vi.fn(),
  publishRemote: vi.fn(),
  discardRemote: vi.fn(),
  publishBundle: vi.fn(),
  discover: vi.fn(),
  deviceRestore: vi.fn(),
  signKeyBackup: vi.fn(),
  /** Copies taken at call time: the component zeroes its capsule after publication. */
  signedCapsules: [] as Uint8Array[],
  signBundle: vi.fn(),
  deviceSnapshot: { phase: 'idle', status: null, code: null } as {
    phase: string
    status: null | { version: 2; state: string; nativeGeneration: number; hostGeneration: number }
    code: string | null
  },
  stamp: {},
  listeners: new Set<() => void>(),
  /** Subscribers of the mocked facade, notified after each action like the real one. */
  deviceListeners: new Set<() => void>(),
}))
vi.mock('../../auth/AuthProvider', () => {
  const lifetime = {
    getRetirementStamp: () => mocks.stamp,
    hasUsableCredential: () => true,
    subscribe: (fn: () => void) => {
      mocks.listeners.add(fn)
      return () => mocks.listeners.delete(fn)
    },
  }
  return { useAuthLifetime: () => lifetime }
})
vi.mock('../confidential/cross-signing-client', () => ({
  createCrossSigningClient: () => ({
    close: mocks.crossClose,
    publicIdentity: mocks.identity,
    securityCodes: mocks.codes,
    endorse: mocks.endorse,
    verify: mocks.verify,
  }),
}))
vi.mock('../confidential/key-backup-client', () => ({
  createKeyBackupClient: () => ({
    close: mocks.backupClose,
    seal: mocks.seal,
    restore: mocks.restore,
    advanceEpoch: mocks.advanceEpoch,
  }),
}))
vi.mock('../confidential/key-backup-http', async (importOriginal) => {
  const actual = (await importOriginal()) as Record<string, unknown>
  return {
    ...actual,
    getConfidentialKeyBackup: (...args: unknown[]) => mocks.getRemote(...args),
    publishSignedConfidentialKeyBackup: (...args: unknown[]) => mocks.publishRemote(...args),
    discardConfidentialKeyBackup: (...args: unknown[]) => mocks.discardRemote(...args),
  }
})
vi.mock('../confidential/confidential-discovery-http', async (importOriginal) => {
  const actual = (await importOriginal()) as Record<string, unknown>
  return {
    ...actual,
    publishSignedVerificationBundle: (...args: unknown[]) => mocks.publishBundle(...args),
    discoverConfidentialRoom: (...args: unknown[]) => mocks.discover(...args),
  }
})
vi.mock('../confidential/device-worker-client', async (importOriginal) => {
  const actual = (await importOriginal()) as Record<string, unknown>
  const notified =
    (action: (...args: unknown[]) => Promise<unknown>) =>
    async (...args: unknown[]) => {
      try {
        return await action(...args)
      } finally {
        for (const listener of [...mocks.deviceListeners]) listener()
      }
    }
  const facade = {
    create: vi.fn(),
    restore: notified((...args) => mocks.deviceRestore(...args)),
    prepareRegistration: vi.fn(),
    preparePublication: vi.fn(),
    attempt: vi.fn(),
    signKeyBackup: notified((...args) => mocks.signKeyBackup(...args)),
    signVerificationBundle: notified((...args) => mocks.signBundle(...args)),
    getSnapshot: () => mocks.deviceSnapshot,
    subscribe: (listener: () => void) => {
      mocks.deviceListeners.add(listener)
      return () => {
        mocks.deviceListeners.delete(listener)
      }
    },
    close: vi.fn(),
  }
  return { ...actual, useConfidentialDevice: () => facade }
})
vi.mock('../confidential/key-backup-vault-client', () => ({
  createBackupVaultClient: () => ({
    close: mocks.vaultClose,
    vaultPort: {},
    status: async () => ({ available: mocks.available, devicePublicKey: null }),
  }),
}))
const props = { organisationId: 'org-test', accountId: 'account-test', membershipId: 'member-test' }
const ORG = '01950000-0000-7000-8000-0000000000a1'
const OWN_DEVICE = '01950000-0000-7000-8000-000000000001'
const PEER_DEVICE = '01950000-0000-7000-8000-000000000002'
const ROGUE_DEVICE = '01950000-0000-7000-8000-000000000003'
const SILENT_DEVICE = '01950000-0000-7000-8000-000000000004'
const MEMBER = '01950000-0000-7000-8000-0000000000c1'
const ROOM = '01950000-0000-7000-8000-0000000000a3'
const ADMITTED = { version: 2 as const, state: 'published', nativeGeneration: 3, hostGeneration: 8 }
const b64 = (bytes: Uint8Array) => btoa(String.fromCharCode(...bytes))
async function unlockDevice(user: ReturnType<typeof userEvent.setup>) {
  mocks.deviceRestore.mockImplementationOnce(async () => {
    mocks.deviceSnapshot = { phase: 'ready', status: ADMITTED, code: null }
    return { ok: true, status: ADMITTED }
  })
  await user.click(
    screen.getByRole('button', { name: 'Unlock this browser’s confidential device' })
  )
  expect(
    await screen.findByText('Unlocked: this browser’s admitted device can sign.')
  ).toBeInTheDocument()
}
async function signedBundle(revision: number, valid = true, deviceId = PEER_DEVICE) {
  const pair = async () =>
    (await crypto.subtle.generateKey({ name: 'Ed25519' }, true, [
      'sign',
      'verify',
    ])) as CryptoKeyPair
  const master = await pair(),
    selfSigning = await pair()
  const raw = async (key: CryptoKey) => new Uint8Array(await crypto.subtle.exportKey('raw', key))
  const bundle = {
    deviceId,
    revision,
    masterKey: b64(await raw(master.publicKey)),
    selfSigningKey: b64(await raw(selfSigning.publicKey)),
    signingKey: b64(new Uint8Array(32).fill(9)),
    membershipId: MEMBER,
  }
  const sign = async (key: CryptoKey, purpose: 'self-signing-key' | 'device-verification') =>
    b64(
      new Uint8Array(
        await crypto.subtle.sign(
          { name: 'Ed25519' },
          key,
          verificationStatement(ORG, bundle, purpose)
        )
      )
    )
  return {
    ...bundle,
    crossSigningSignature: valid
      ? await sign(master.privateKey, 'self-signing-key')
      : b64(new Uint8Array(64).fill(1)),
    deviceSignature: await sign(selfSigning.privateKey, 'device-verification'),
    signature: b64(new Uint8Array(64).fill(3)),
  }
}
const decimal = ['0123', '1234', '2345', '3456', '4567', '5678', '6789', '7890']
async function start() {
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: 'Start local security session' }))
  await screen.findByLabelText('This session’s public descriptor')
  return user
}
beforeEach(async () => {
  await i18n.changeLanguage('en')
  await ensureNamespaces(['security'])
  mocks.available = true
  mocks.stamp = {}
  mocks.listeners.clear()
  mocks.identity.mockResolvedValue({ id: 'local', pub: 'local-public', keyId: 'key-id' })
  mocks.codes.mockResolvedValue({
    decimal,
    symbols: ['apple', 'bird', 'cat', 'cloud', 'fish', 'leaf', 'star'],
  })
  mocks.endorse.mockResolvedValue({ statement: 'public-statement', signature: 'public-signature' })
  mocks.verify.mockResolvedValue(true)
  mocks.seal.mockResolvedValue({
    capsule: new Uint8Array(48).fill(7),
    recoveryKey: 'one-time-recovery-key',
  })
  mocks.restore.mockResolvedValue(true)
  mocks.advanceEpoch.mockImplementation(async (epoch: number) => epoch)
  mocks.getRemote.mockRejectedValue(new Error('offline'))
  mocks.publishRemote.mockResolvedValue({
    backupEpoch: 1,
    kdfKind: 'recovery-key',
    iterations: 0,
    capsuleSha256: 'a'.repeat(64),
    sourceDeviceId: '01950000-0000-7000-8000-000000000001',
    publishedAt: '2026-11-24T12:00:00Z',
  })
  mocks.discardRemote.mockResolvedValue({ nextBackupEpoch: 2 })
  mocks.deviceSnapshot = { phase: 'idle', status: null, code: null }
  mocks.deviceListeners.clear()
  mocks.deviceRestore.mockResolvedValue({ ok: false, code: 'restore-required' })
  mocks.signedCapsules = []
  mocks.signKeyBackup.mockImplementation(async (backupEpoch: number, capsule: Uint8Array) => {
    mocks.signedCapsules.push(capsule.slice())
    return {
      ok: true,
      body: new TextEncoder().encode(
        JSON.stringify({ deviceId: OWN_DEVICE, backupEpoch, capsule: 'c2VhbGVk', signature: 'sig' })
      ),
    }
  })
  vi.stubGlobal(
    'URL',
    class extends URL {
      static override createObjectURL = vi.fn(() => 'blob:sealed-backup')
      static override revokeObjectURL = vi.fn()
    }
  )
})
afterEach(async () => {
  vi.clearAllMocks()
  vi.unstubAllGlobals()
  await i18n.changeLanguage('fr')
})

describe('local security settings', () => {
  it('explains local scope, server storage limitations and full comparison without auto-verification', async () => {
    const { container } = render(<SecuritySettings {...props} />)
    expect(
      screen.getByText(/Comparing security codes remains a human step over a trusted channel/)
    ).toBeInTheDocument()
    const user = await start()
    expect(mocks.endorse).not.toHaveBeenCalled()
    const field = screen.getByLabelText('Other device’s public descriptor (JSON)')
    await user.clear(field)
    await user.click(field)
    await user.paste('{"id":"peer","pub":"peer-public","keyId":"peer-key"}')
    await user.click(screen.getByRole('button', { name: 'Calculate security codes' }))
    expect(await screen.findByLabelText('Eight security code groups')).toHaveTextContent(
      decimal.join(' ')
    )
    const endorse = screen.getByRole('button', { name: 'Codes match — sign local endorsement' })
    expect(endorse).toBeDisabled()
    await user.type(
      screen.getByLabelText('Enter the other device’s eight groups, separated by spaces'),
      decimal.join(' ')
    )
    await user.click(endorse)
    expect(mocks.endorse).toHaveBeenCalledWith({ id: 'peer', pub: 'peer-public' })
    expect(await screen.findByLabelText('Public endorsement to share (JSON)')).toHaveValue(
      JSON.stringify({ statement: 'public-statement', signature: 'public-signature' })
    )
    const result = await axe.run(container, { rules: { 'color-contrast': { enabled: false } } })
    expect(result.violations).toEqual([])
  })
  it('displays recovery once, gates archive download, and clears the UI and workers on sign-out', async () => {
    render(<SecuritySettings {...props} />)
    const user = await start()
    await user.click(screen.getByRole('button', { name: 'Create encrypted archive' }))
    expect(await screen.findByLabelText('One-time recovery key')).toHaveValue(
      'one-time-recovery-key'
    )
    expect(
      screen.queryByRole('link', { name: 'Download encrypted .kvkb archive' })
    ).not.toBeInTheDocument()
    await user.click(screen.getByRole('checkbox', { name: 'I saved the recovery key separately' }))
    expect(screen.getByRole('link', { name: 'Download encrypted .kvkb archive' })).toHaveAttribute(
      'download',
      'kodera-key-backup.kvkb'
    )
    act(() => clearLocalSessionStorage())
    expect(screen.queryByLabelText('One-time recovery key')).not.toBeInTheDocument()
    expect(
      screen.queryByRole('link', { name: 'Download encrypted .kvkb archive' })
    ).not.toBeInTheDocument()
    expect(mocks.crossClose).toHaveBeenCalled()
    expect(mocks.backupClose).toHaveBeenCalled()
    expect(mocks.vaultClose).toHaveBeenCalled()
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:sealed-backup')
  })
  it('imports only sealed files into an empty device slot and reports local restore limits', async () => {
    mocks.available = false
    render(<SecuritySettings {...props} />)
    const user = await start()
    expect(screen.getByRole('button', { name: 'Create encrypted archive' })).toBeDisabled()
    const file = new File([new Uint8Array([75, 86, 75, 66, 49])], 'archive.kvkb')
    Object.defineProperty(file, 'arrayBuffer', {
      value: async () => new Uint8Array([75, 86, 75, 66, 49]).buffer,
    })
    await user.upload(screen.getByLabelText('Choose encrypted .kvkb archive'), file)
    await user.type(
      screen.getByLabelText('Archive recovery key, including checksum'),
      'saved-recovery-key'
    )
    await user.click(screen.getByRole('button', { name: 'Restore archive locally' }))
    expect(mocks.restore).toHaveBeenCalledWith(new Uint8Array([75, 86, 75, 66, 49]), {
      kind: 'recovery-key',
      recoveryKey: 'saved-recovery-key',
    })
    expect(await screen.findByText(/Archive restored locally/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Restore archive locally' })).toBeDisabled()
  })
  it('discards a late recovery result after credential retirement', async () => {
    let release!: (value: unknown) => void
    mocks.seal.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          release = resolve
        })
    )
    render(<SecuritySettings {...props} />)
    const user = await start()
    await user.click(screen.getByRole('button', { name: 'Create encrypted archive' }))
    act(() => {
      mocks.stamp = {}
      mocks.listeners.forEach((fn) => fn())
    })
    await act(async () => release({ capsule: new Uint8Array([1]), recoveryKey: 'late-secret' }))
    expect(screen.queryByDisplayValue('late-secret')).not.toBeInTheDocument()
    expect(URL.createObjectURL).not.toHaveBeenCalled()
  })
  it('renders a content-fit session button and a clear 2FA link card (issue 221)', () => {
    render(<SecuritySettings {...props} org="community" />)
    const startBtn = screen.getByRole('button', { name: /Start local security session/i })
    expect(startBtn.className).toContain('w-fit')
    expect(startBtn.className).toContain('self-start')
    const mfaLink = screen.getByTestId('security-mfa-link')
    expect(mfaLink).toHaveAttribute('href', '/community/security/mfa')
  })
  it('publishes sealed KVKB1 backup to server, restores on fresh device, and discards with monotonic epoch', async () => {
    const remoteBytes = new Uint8Array(48)
    remoteBytes.set([0x4b, 0x56, 0x4b, 0x42, 0x31])
    mocks.getRemote.mockResolvedValueOnce({ status: 'absent', nextBackupEpoch: 1 })
    const { unmount } = render(<SecuritySettings {...props} />)
    const user = await start()
    await user.click(screen.getByRole('button', { name: 'Create encrypted archive' }))
    await user.click(screen.getByRole('checkbox', { name: 'I saved the recovery key separately' }))
    // Locked device: no server publication, an explanation instead.
    expect(screen.queryByRole('button', { name: 'Publish sealed backup to server' })).toBeNull()
    expect(
      screen.getByText(
        'Unlock this browser’s confidential device to publish the backup to the server.'
      )
    ).toBeInTheDocument()
    await unlockDevice(user)
    await user.click(screen.getByRole('button', { name: 'Publish sealed backup to server' }))
    expect(mocks.signKeyBackup).toHaveBeenCalledWith(1, expect.any(Uint8Array))
    expect(mocks.signedCapsules).toEqual([new Uint8Array(48).fill(7)])
    expect(mocks.publishRemote).toHaveBeenCalledTimes(1)
    const [organisation, body, key] = mocks.publishRemote.mock.calls[0] as [
      string,
      Uint8Array,
      string,
    ]
    expect(organisation).toBe('org-test')
    expect(ArrayBuffer.isView(body)).toBe(true)
    expect(key).toMatch(/^[0-9a-f-]{36}$/)
    expect(
      await screen.findByText(/Encrypted key backup archive published to server at epoch 1/)
    ).toBeInTheDocument()
    expect(mocks.advanceEpoch).toHaveBeenCalledWith(2)

    await user.click(screen.getByRole('button', { name: 'Discard server backup' }))
    expect(mocks.discardRemote).toHaveBeenCalledWith('org-test')
    expect(
      await screen.findByText(
        /Server key backup discarded\. Future publications will advance to epoch 2/
      )
    ).toBeInTheDocument()
    unmount()

    // Fresh device with empty vault restores directly from remote server backup.
    mocks.available = false
    mocks.getRemote.mockResolvedValueOnce({
      status: 'active',
      backup: {
        backupEpoch: 2,
        kdfKind: 'recovery-key',
        iterations: 0,
        capsuleSha256: 'b'.repeat(64),
        sourceDeviceId: '01950000-0000-7000-8000-000000000001',
        publishedAt: '2026-11-24T12:05:00Z',
        capsule: btoa(String.fromCharCode(...remoteBytes)),
        capsuleBytes: remoteBytes.slice(),
      },
    })
    render(<SecuritySettings {...props} />)
    const freshUser = await start()
    expect(
      screen.getByText(/Opaque server backup stored \(epoch 2, recovery-key\)/)
    ).toBeInTheDocument()
    await freshUser.type(
      screen.getByLabelText('Archive recovery key, including checksum'),
      'saved-recovery-key'
    )
    await freshUser.click(screen.getByRole('button', { name: 'Restore from server backup' }))
    expect(mocks.restore).toHaveBeenCalledWith(
      remoteBytes,
      {
        kind: 'recovery-key',
        recoveryKey: 'saved-recovery-key',
      },
      2
    )
    expect(mocks.advanceEpoch).toHaveBeenCalledWith(3)
    expect(await screen.findByText(/Archive restored locally/)).toBeInTheDocument()
  })
  it('decouples local .kvkb archive epoch from server nextBackupEpoch on fresh device restore and advances on 409 conflict', async () => {
    mocks.available = false
    // Server previously discarded epoch 4, so GET 404 returns X-Kodera-Next-Backup-Epoch: 5.
    mocks.getRemote.mockResolvedValueOnce({ status: 'absent', nextBackupEpoch: 5 })
    const headerJson = JSON.stringify([
      'kodera-zk-key-backup',
      1,
      'org-test',
      'account-test',
      1,
      'recovery-key',
      0,
      btoa(String.fromCharCode(...new Uint8Array(16).fill(1))),
      btoa(String.fromCharCode(...new Uint8Array(12).fill(2))),
    ])
    const headerBytes = new TextEncoder().encode(headerJson)
    const kvkbEpoch1 = new Uint8Array(9 + headerBytes.length + 32)
    kvkbEpoch1.set([0x4b, 0x56, 0x4b, 0x42, 0x31], 0)
    new DataView(kvkbEpoch1.buffer).setUint32(5, headerBytes.length)
    kvkbEpoch1.set(headerBytes, 9)
    kvkbEpoch1.fill(0xaa, 9 + headerBytes.length)

    render(<SecuritySettings {...props} />)
    const user = await start()
    // Fresh device did NOT advance worker to 5 before restore, so epoch-1 .kvkb restores cleanly!
    expect(mocks.advanceEpoch).not.toHaveBeenCalled()

    const file = new File([kvkbEpoch1], 'epoch1.kvkb')
    Object.defineProperty(file, 'arrayBuffer', {
      value: async () => kvkbEpoch1.slice().buffer,
    })
    await user.upload(screen.getByLabelText('Choose encrypted .kvkb archive'), file)
    await user.type(
      screen.getByLabelText('Archive recovery key, including checksum'),
      'saved-recovery-key'
    )
    await user.click(screen.getByRole('button', { name: 'Restore archive locally' }))
    expect(mocks.restore).toHaveBeenCalledWith(
      kvkbEpoch1,
      { kind: 'recovery-key', recoveryKey: 'saved-recovery-key' },
      1
    )
    // After restoring epoch 1 against discarded server nextBackupEpoch=5, session advances to 5!
    expect(mocks.advanceEpoch).toHaveBeenCalledWith(5)
    expect(await screen.findByText(/Archive restored locally/)).toBeInTheDocument()
  })
  it('publishes at backupEpoch=1 when restoring an epoch-1 .kvkb file against a never-published (404 nextBackupEpoch=null) server', async () => {
    mocks.available = false
    mocks.getRemote.mockResolvedValueOnce({ status: 'absent', nextBackupEpoch: null })
    const headerJson = JSON.stringify([
      'kodera-zk-key-backup',
      1,
      'org-test',
      'account-test',
      1,
      'recovery-key',
      0,
      btoa(String.fromCharCode(...new Uint8Array(16).fill(1))),
      btoa(String.fromCharCode(...new Uint8Array(12).fill(2))),
    ])
    const headerBytes = new TextEncoder().encode(headerJson)
    const kvkbEpoch1 = new Uint8Array(9 + headerBytes.length + 32)
    kvkbEpoch1.set([0x4b, 0x56, 0x4b, 0x42, 0x31], 0)
    new DataView(kvkbEpoch1.buffer).setUint32(5, headerBytes.length)
    kvkbEpoch1.set(headerBytes, 9)
    kvkbEpoch1.fill(0xaa, 9 + headerBytes.length)

    render(<SecuritySettings {...props} />)
    const user = await start()
    await unlockDevice(user)

    const file = new File([kvkbEpoch1], 'epoch1.kvkb')
    Object.defineProperty(file, 'arrayBuffer', {
      value: async () => kvkbEpoch1.slice().buffer,
    })
    await user.upload(screen.getByLabelText('Choose encrypted .kvkb archive'), file)
    await user.type(
      screen.getByLabelText('Archive recovery key, including checksum'),
      'saved-recovery-key'
    )
    await user.click(screen.getByRole('button', { name: 'Restore archive locally' }))
    expect(await screen.findByText(/Archive restored locally/)).toBeInTheDocument()
    // Never-published server expects backupEpoch=1, NOT 2!
    expect(mocks.advanceEpoch).not.toHaveBeenCalled()

    await user.click(screen.getByRole('button', { name: 'Create encrypted archive' }))
    await user.click(screen.getByRole('checkbox', { name: 'I saved the recovery key separately' }))
    await user.click(screen.getByRole('button', { name: 'Publish sealed backup to server' }))
    expect(mocks.signKeyBackup).toHaveBeenCalledWith(1, expect.any(Uint8Array))
    expect(mocks.publishRemote).toHaveBeenCalledTimes(1)
    expect(
      await screen.findByText(/Encrypted key backup archive published to server at epoch 1/)
    ).toBeInTheDocument()
    expect(mocks.advanceEpoch).toHaveBeenCalledWith(2)
  })
  it('keeps the sealed capsule and its idempotency key when the device refuses or Core conflicts', async () => {
    mocks.getRemote.mockResolvedValueOnce({ status: 'absent', nextBackupEpoch: 1 })
    render(<SecuritySettings {...props} />)
    const user = await start()
    await user.click(screen.getByRole('button', { name: 'Create encrypted archive' }))
    await user.click(screen.getByRole('checkbox', { name: 'I saved the recovery key separately' }))
    await unlockDevice(user)
    mocks.signKeyBackup.mockResolvedValueOnce({ ok: false, code: 'ineligible' })
    await user.click(screen.getByRole('button', { name: 'Publish sealed backup to server' }))
    expect(await screen.findByText(/The operation was refused/)).toBeInTheDocument()
    expect(mocks.publishRemote).not.toHaveBeenCalled()
    // Core unreachable: the same capsule is re-signed and retried under the same key.
    mocks.publishRemote.mockRejectedValueOnce(new Error('network'))
    await user.click(screen.getByRole('button', { name: 'Publish sealed backup to server' }))
    await user.click(screen.getByRole('button', { name: 'Publish sealed backup to server' }))
    expect(await screen.findByText(/published to server at epoch 1/)).toBeInTheDocument()
    const keys = mocks.publishRemote.mock.calls.map((call) => call[2])
    expect(keys).toHaveLength(2)
    expect(keys[0]).toMatch(/^[0-9a-f-]{36}$/)
    expect(keys[1]).toBe(keys[0])
    expect(mocks.signKeyBackup).toHaveBeenCalledTimes(3)
    // The refused first call bypassed the recorder; both retries signed the same capsule.
    expect(mocks.signedCapsules).toHaveLength(2)
    expect(mocks.signedCapsules[1]).toEqual(mocks.signedCapsules[0])
    expect(
      screen.queryByRole('button', { name: 'Publish sealed backup to server' })
    ).not.toBeInTheDocument()
  })
})

describe('confidential device, cross-signing bundle and room check', () => {
  it('reports a refused unlock without creating a device', async () => {
    render(<SecuritySettings {...props} org="community" />)
    const user = userEvent.setup()
    expect(
      screen.getByText('Locked. Unlock it to sign server backups and cross-signing bundles.')
    ).toBeInTheDocument()
    await user.click(
      screen.getByRole('button', { name: 'Unlock this browser’s confidential device' })
    )
    expect(await screen.findByText(/The operation was refused/)).toBeInTheDocument()
    expect(mocks.deviceRestore).toHaveBeenCalledTimes(1)
    expect(screen.queryByRole('button', { name: 'Publish cross-signing bundle' })).toBeNull()
  })
  it('does not offer signing for a device the server has not admitted', async () => {
    render(<SecuritySettings {...props} />)
    const user = userEvent.setup()
    const pending = {
      version: 2 as const,
      state: 'registration-prepared',
      nativeGeneration: 1,
      hostGeneration: 2,
    }
    mocks.deviceRestore.mockImplementationOnce(async () => {
      mocks.deviceSnapshot = { phase: 'ready', status: pending, code: null }
      return { ok: true, status: pending }
    })
    await user.click(
      screen.getByRole('button', { name: 'Unlock this browser’s confidential device' })
    )
    expect(
      await screen.findByText(
        'This browser’s device is not admitted by the server yet, so it cannot sign.'
      )
    ).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Publish cross-signing bundle' })).toBeNull()
  })
  it('publishes a bundle at the revision Core names, shows the own code and verifies room devices', async () => {
    const own = await signedBundle(3, true, OWN_DEVICE)
    const encode = (revision: number) =>
      new TextEncoder().encode(
        JSON.stringify({
          deviceId: OWN_DEVICE,
          revision,
          masterKey: own.masterKey,
          selfSigningKey: own.selfSigningKey,
          crossSigningSignature: own.crossSigningSignature,
          deviceSignature: own.deviceSignature,
          signature: own.signature,
        })
      )
    mocks.signBundle.mockImplementation(async (revision: number) => ({
      ok: true,
      body: encode(revision),
    }))
    mocks.publishBundle
      .mockRejectedValueOnce(
        new ConfidentialVerificationConflictError(
          new ApiProblem({ type: null, status: 409, title: 'Conflict' }),
          3
        )
      )
      .mockResolvedValueOnce({ deviceId: OWN_DEVICE, revision: 3 })
    render(<SecuritySettings {...props} organisationId={ORG} />)
    const user = userEvent.setup()
    await unlockDevice(user)
    await user.click(screen.getByRole('button', { name: 'Publish cross-signing bundle' }))
    expect(
      await screen.findByText('Cross-signing bundle published (revision 3).')
    ).toBeInTheDocument()
    expect(mocks.signBundle.mock.calls.map((call) => call[0])).toEqual([1, 3])
    const ownCode = await crossSigningSecurityCode(ORG, OWN_DEVICE, own.masterKey)
    expect(screen.getByLabelText('This device’s security code')).toHaveTextContent(
      ownCode.join(' ')
    )

    const peer = await signedBundle(1)
    const rogue = await signedBundle(2, false, ROGUE_DEVICE)
    mocks.discover.mockResolvedValueOnce({
      roomId: ROOM,
      channelId: ROOM,
      epoch: 4,
      algorithm: 'io.kodera.mls.v1',
      rekeyRequired: true,
      deviceIds: [OWN_DEVICE, PEER_DEVICE, ROGUE_DEVICE, SILENT_DEVICE],
      commitSequence: 17,
      commitDigest: 'd'.repeat(64),
      acceptedAt: '2026-11-24T12:00:00Z',
      verificationBundles: [own, peer, rogue],
    })
    const check = screen.getByRole('button', { name: 'Check room devices' })
    expect(check).toBeDisabled()
    await user.type(screen.getByLabelText('Confidential room or channel ID'), ROOM)
    await user.click(check)
    expect(await screen.findByText('Epoch 4, accepted commit 17.')).toBeInTheDocument()
    expect(mocks.discover).toHaveBeenCalledWith(ORG, ROOM, OWN_DEVICE)
    expect(
      screen.getByText('A participant left: the room must rotate its keys before the next message.')
    ).toBeInTheDocument()
    const items = screen.getAllByRole('listitem')
    expect(items.map((item) => item.getAttribute('data-state'))).toEqual([
      'signed',
      'signed',
      'invalid',
      'missing',
    ])
    expect(items[0]).toHaveTextContent('This device')
    expect(items[0]).toHaveTextContent(ownCode.join(' '))
    const peerCode = await crossSigningSecurityCode(ORG, PEER_DEVICE, peer.masterKey)
    expect(items[1]).toHaveTextContent(peerCode.join(' '))
    expect(items[2]).toHaveTextContent('Bundle signatures invalid: do not trust this device')
    expect(items[3]).toHaveTextContent('No cross-signing bundle published')
  })
})
