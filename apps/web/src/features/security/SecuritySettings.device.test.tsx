// Security settings over the actual device-worker facade: real AuthProvider, real hook and
// MessageChannels, a controlled Worker. The facade starts `closed` and becomes `idle` only in
// its mount effect, so this proves the page follows the live snapshot to the unlock action.
import { setImmediate as realImmediate } from 'node:timers'
import { MessageChannel as NativeChannel, MessagePort as NativePort } from 'node:worker_threads'
import type { ReactNode } from 'react'
import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { AuthAdapter, AuthSessionSnapshot } from '../../auth/AuthAdapter'
import { AuthProvider } from '../../auth/AuthProvider'
import i18n, { ensureNamespaces } from '../../i18n'
import type { DeviceCommandFrame } from '../confidential/device-worker-protocol'
import { parseDeviceCommand } from '../confidential/device-worker-protocol'
import SecuritySettings from './SecuritySettings'

vi.mock('@/api/confidential-device-dispatch', () => ({
  bindConfidentialDeviceDispatch: () => Object.freeze({ close: () => {} }),
}))
vi.mock('../confidential/cross-signing-client', () => ({
  createCrossSigningClient: () => ({
    close: vi.fn(),
    publicIdentity: vi.fn(),
    securityCodes: vi.fn(),
    endorse: vi.fn(),
    verify: vi.fn(),
  }),
}))
vi.mock('../confidential/key-backup-client', () => ({
  createKeyBackupClient: () => ({
    close: vi.fn(),
    seal: vi.fn(),
    restore: vi.fn(),
    advanceEpoch: vi.fn(),
  }),
}))
vi.mock('../confidential/key-backup-vault-client', () => ({
  createBackupVaultClient: () => ({
    close: vi.fn(),
    vaultPort: {},
    status: async () => ({ available: true, devicePublicKey: null }),
  }),
}))
vi.mock('../confidential/key-backup-http', async (importOriginal) => ({
  ...((await importOriginal()) as Record<string, unknown>),
  getConfidentialKeyBackup: () => Promise.reject(new Error('offline')),
}))

class UnitWorker extends EventTarget implements Worker {
  static instances: UnitWorker[] = []
  onerror = null
  onmessage = null
  onmessageerror = null
  nonce = ''
  control: MessagePort | undefined
  transport: MessagePort | undefined
  commands: DeviceCommandFrame[] = []
  constructor() {
    super()
    UnitWorker.instances.push(this)
  }
  postMessage(message: unknown, supplied: Transferable[] | StructuredSerializeOptions = []): void {
    const transfer = Array.isArray(supplied) ? supplied : (supplied.transfer ?? [])
    const frame = structuredClone(message, { transfer }) as Record<string, unknown>
    this.nonce = String(frame.nonce)
    this.control = frame.control as MessagePort
    this.transport = frame.transport as MessagePort
    this.control.addEventListener('message', (event: MessageEvent<unknown>) => {
      this.commands.push(parseDeviceCommand(event.data, this.nonce))
    })
    this.control.start()
    this.transport.start()
  }
  reply(frame: Record<string, unknown>): void {
    this.control?.postMessage({ version: 1, nonce: this.nonce, ...frame })
  }
  terminate(): void {
    this.control?.close()
    this.transport?.close()
  }
}
async function settled(condition: () => boolean) {
  for (let i = 0; i < 64; i += 1) {
    if (condition()) return
    await act(() => new Promise<void>((resolve) => realImmediate(resolve)))
  }
  throw new Error('UNIT_NOT_SETTLED')
}
function auth(): AuthAdapter {
  const snapshot: AuthSessionSnapshot = {
    status: 'ready',
    generation: 2,
    credentialGeneration: 3,
    user: {
      realm: 'spec-org',
      identity: {
        issuer: 'https://identity.factory.test/realms/spec-org',
        subject: 'public-unit-subject',
      },
    },
  }
  return {
    getSnapshot: () => snapshot,
    subscribe: () => () => {},
    getAccessToken: () => 'public-synthetic-bearer',
    getUser: () => snapshot.user,
    restoreSession: async () => true,
    renew: async () => false,
    signIn: async () => {},
    handleCallback: async () => 'interactive',
    signOut: async () => {},
    getExpiresAt: () => undefined,
    onExpiring: () => () => {},
    onRenewed: () => () => {},
    onRenewalFailed: () => () => {},
  }
}
const adapter = auth()
const wrapper = ({ children }: { children: ReactNode }) => (
  <AuthProvider adapter={adapter}>{children}</AuthProvider>
)

beforeEach(async () => {
  await i18n.changeLanguage('en')
  await ensureNamespaces(['security'])
  UnitWorker.instances = []
  vi.stubGlobal('Worker', UnitWorker)
  vi.stubGlobal('MessageChannel', NativeChannel)
  vi.stubGlobal('MessagePort', NativePort)
  vi.stubEnv('VITE_CORE_API_URL', 'https://core.factory.test/api/v1')
})
afterEach(() => {
  for (const worker of UnitWorker.instances) worker.terminate()
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})

describe('security settings over the actual confidential-device facade', () => {
  it('follows the facade from its initial closed snapshot to unlock and an admitted device', async () => {
    render(
      <SecuritySettings
        organisationId="org-test"
        accountId="account-test"
        membershipId="member-test"
        org="spec-org"
      />,
      { wrapper }
    )
    // The render-time snapshot is `closed`; the mount effect makes it `idle` and must re-render.
    const unlock = await screen.findByRole('button', {
      name: 'Unlock this browser’s confidential device',
    })
    expect(
      screen.getByText('Locked. Unlock it to sign server backups and cross-signing bundles.')
    ).toBeInTheDocument()
    expect(UnitWorker.instances).toHaveLength(0)

    const user = userEvent.setup()
    await user.click(unlock)
    const worker = UnitWorker.instances.at(-1)
    if (!worker) throw new Error('UNIT_WORKER')
    worker.reply({ kind: 'ready' })
    await settled(() => worker.commands.length === 1)
    expect(worker.commands[0]?.command).toBe('restore')
    worker.reply({
      rpcId: worker.commands[0]?.rpcId,
      kind: 'result',
      result: { version: 2, state: 'admitted', nativeGeneration: 1, hostGeneration: 1 },
    })
    expect(
      await screen.findByText('Unlocked: this browser’s admitted device can sign.')
    ).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Publish cross-signing bundle' })).toBeEnabled()
    expect(
      screen.queryByRole('button', { name: 'Unlock this browser’s confidential device' })
    ).toBeNull()
  })
})
