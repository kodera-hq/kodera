import { afterEach, expect, it, vi } from 'vitest'
import { ApiProblem } from '../../api/client'
import type * as ApiClientModule from '../../api/client'
import type * as PrivacyApiModule from './privacyApi'
import { DOCS_COLLAB_REGISTRY_KEY } from '../../auth/localSession'
import {
  getWorkspaceDeletion,
  requestWorkspaceDeletion,
  pendingWorkspaceDeletions,
  startWorkspaceDeletionRecovery,
  resumePendingWorkspaceDeletions,
  trackWorkspaceDeletion,
  subscribeWorkspaceDeletion,
  resetWorkspaceDeletionChannelForTests,
} from './privacyApi'

const lifecycle = (status: string) => ({
  id: 'request-1',
  scope: 'workspace',
  kind: 'deletion',
  status,
  requestedAt: new Date().toISOString(),
  updatedAt: new Date().toISOString(),
  expiresAt: null,
  purgeAfter: null,
  failureCode: null,
})
const mocks = vi.hoisted(() => ({
  mutate: vi.fn(),
  get: vi.fn(),
  purge: vi.fn(async () => undefined),
}))
vi.mock('../../api/mutations', () => ({ mutate: mocks.mutate }))
vi.mock('../../api/client', async (original) => ({
  ...(await original<typeof ApiClientModule>()),
  coreApi: () => ({ GET: mocks.get }),
}))
vi.mock('../espace/matrix/encryptedCache', () => ({ purgeOrganisationEncryptedCache: mocks.purge }))
afterEach(() => {
  resetWorkspaceDeletionChannelForTests()
  vi.unstubAllGlobals()
  vi.clearAllMocks()
  localStorage.clear()
})
function databases() {
  const own = 'kodera-docs-yjs:org-a:doc-1'
  const other = 'kodera-docs-yjs:org-b:doc-2'
  localStorage.setItem(DOCS_COLLAB_REGISTRY_KEY, JSON.stringify([own, other]))
  const deleteDatabase = vi.fn()
  vi.stubGlobal('indexedDB', {
    deleteDatabase,
    databases: async () => [{ name: own }, { name: other }],
  })
  return { own, other, deleteDatabase }
}
it('preserves offline edits and vault keys throughout cooling off and failed deletion', async () => {
  const { deleteDatabase } = databases()
  mocks.mutate.mockResolvedValue(lifecycle('queued'))
  await requestWorkspaceDeletion('org-a', {}, 'stable-request-key-1')
  mocks.get.mockResolvedValue({ data: lifecycle('failed') })
  await getWorkspaceDeletion('org-a', 'request-1')
  expect(deleteDatabase).not.toHaveBeenCalled()
  expect(mocks.purge).not.toHaveBeenCalled()
})
it.each(['running', 'retention_pending', 'completed'])(
  'cleans only the confirmed cutoff workspace at %s',
  async (status) => {
    const { own, other, deleteDatabase } = databases()
    mocks.get.mockResolvedValue({ data: lifecycle(status) })
    await getWorkspaceDeletion('org-a', 'request-1')
    expect(deleteDatabase).toHaveBeenCalledWith(own)
    expect(deleteDatabase).not.toHaveBeenCalledWith(other)
    expect(mocks.purge).toHaveBeenCalledWith('org-a')
    expect(JSON.parse(localStorage.getItem(DOCS_COLLAB_REGISTRY_KEY)!)).toEqual([other])
  }
)

const orgA = '11111111-1111-4111-8111-111111111111'
const orgB = '22222222-2222-4222-8222-222222222222'
const requestId = '33333333-3333-4333-8333-333333333333'
function isolatedDatabases() {
  const own = `kodera-docs-yjs:${orgA}:doc-1`
  const other = `kodera-docs-yjs:${orgB}:doc-2`
  localStorage.setItem(DOCS_COLLAB_REGISTRY_KEY, JSON.stringify([own, other]))
  const deleteDatabase = vi.fn()
  vi.stubGlobal('indexedDB', {
    deleteDatabase,
    databases: async () => [{ name: own }, { name: other }],
  })
  return { own, other, deleteDatabase }
}
it.each(['running', 'retention_pending', 'completed', 'cutoff', 'core_purged', 'complete'])(
  'resumes persisted queued deletion after reload at %s',
  async (status) => {
    const { own, other, deleteDatabase } = isolatedDatabases()
    mocks.mutate.mockResolvedValue({ ...lifecycle('queued'), id: requestId })
    await requestWorkspaceDeletion(orgA, {})
    expect(pendingWorkspaceDeletions()).toEqual([{ organisationId: orgA, requestId }])
    expect(deleteDatabase).not.toHaveBeenCalled()
    // A fresh module has no component or in-memory request state.
    vi.resetModules()
    const reloaded = await import('./privacyApi')
    mocks.get.mockResolvedValue({ data: { ...lifecycle(status), id: requestId } })
    await reloaded.resumePendingWorkspaceDeletions()
    reloaded.resetWorkspaceDeletionChannelForTests()
    expect(deleteDatabase).toHaveBeenCalledWith(own)
    expect(deleteDatabase).not.toHaveBeenCalledWith(other)
    expect(mocks.purge).toHaveBeenCalledWith(orgA)
    expect(reloaded.pendingWorkspaceDeletions()).toEqual([])
  }
)
it.each([404, 410, 403])(
  'preserves data on an unconfirmed closure problem HTTP %s',
  async (status) => {
    const { deleteDatabase } = isolatedDatabases()
    mocks.mutate.mockResolvedValue({ ...lifecycle('queued'), id: requestId })
    await requestWorkspaceDeletion(orgA, {})
    mocks.get.mockRejectedValue(
      new ApiProblem({
        status,
        type: null,
        title: 'Closed',
        code: 'organisation-closed',
        contentType: 'application/problem+json',
      })
    )
    await resumePendingWorkspaceDeletions()
    expect(deleteDatabase).not.toHaveBeenCalled()
    expect(mocks.purge).not.toHaveBeenCalled()
    expect(pendingWorkspaceDeletions()).toEqual([{ organisationId: orgA, requestId }])
  }
)
it('keeps retrying transient failures at startup and clears failed requests without deleting data', async () => {
  const { deleteDatabase } = isolatedDatabases()
  mocks.mutate.mockResolvedValue({ ...lifecycle('queued'), id: requestId })
  await requestWorkspaceDeletion(orgA, {})
  mocks.get.mockRejectedValue(new Error('Offline'))
  vi.useFakeTimers()
  const stop = startWorkspaceDeletionRecovery()
  try {
    await vi.advanceTimersByTimeAsync(60_000)
    expect(mocks.get.mock.calls.length).toBeGreaterThanOrEqual(2)
    expect(pendingWorkspaceDeletions()).toHaveLength(1)
    mocks.get.mockResolvedValue({ data: { ...lifecycle('failed'), id: requestId } })
    await vi.advanceTimersByTimeAsync(60_000)
    expect(pendingWorkspaceDeletions()).toEqual([])
    expect(deleteDatabase).not.toHaveBeenCalled()
    expect(mocks.purge).not.toHaveBeenCalled()
  } finally {
    stop()
    vi.useRealTimers()
  }
})

it.each([404, 410, 403])('preserves queued content on generic HTTP %s', async (status) => {
  const { own, other, deleteDatabase } = isolatedDatabases()
  mocks.mutate.mockResolvedValue({ ...lifecycle('queued'), id: requestId })
  await requestWorkspaceDeletion(orgA, {})
  mocks.get.mockRejectedValue(
    new ApiProblem({
      status,
      type: null,
      title: '<html>Proxy route unavailable</html>',
      allowedStates: ['closed'],
      contentType: 'text/html',
    })
  )
  await resumePendingWorkspaceDeletions()
  expect(deleteDatabase).not.toHaveBeenCalled()
  expect(mocks.purge).not.toHaveBeenCalled()
  expect(JSON.parse(localStorage.getItem(DOCS_COLLAB_REGISTRY_KEY)!)).toEqual([own, other])
  expect(pendingWorkspaceDeletions()).toEqual([{ organisationId: orgA, requestId }])
})

it.each(['application/json', undefined])(
  'preserves data on problem extensions regardless of media type (%s)',
  async (contentType) => {
    const { deleteDatabase } = isolatedDatabases()
    mocks.mutate.mockResolvedValue({ ...lifecycle('queued'), id: requestId })
    await requestWorkspaceDeletion(orgA, {})
    mocks.get.mockRejectedValue(
      new ApiProblem({
        status: 404,
        type: null,
        title: 'Closed',
        code: 'organisation-closed',
        contentType,
      })
    )
    await resumePendingWorkspaceDeletions()
    expect(deleteDatabase).not.toHaveBeenCalled()
    expect(mocks.purge).not.toHaveBeenCalled()
    expect(pendingWorkspaceDeletions()).toHaveLength(1)
  }
)

it.each([false, true])(
  'retains the successful request when a second request fails (failure first: %s)',
  async (failureFirst) => {
    const { own, deleteDatabase } = isolatedDatabases()
    const second = '44444444-4444-4444-8444-444444444444'
    mocks.mutate.mockResolvedValue({ ...lifecycle('queued'), id: requestId })
    await requestWorkspaceDeletion(orgA, {})
    mocks.mutate.mockResolvedValue({ ...lifecycle('queued'), id: second })
    await requestWorkspaceDeletion(orgA, {})
    expect(pendingWorkspaceDeletions()).toHaveLength(2)
    if (failureFirst) {
      mocks.get.mockResolvedValue({ data: { ...lifecycle('failed'), id: second } })
      await getWorkspaceDeletion(orgA, second)
      expect(pendingWorkspaceDeletions()).toEqual([{ organisationId: orgA, requestId }])
    }
    mocks.get.mockImplementation(async (_path, options) => {
      const id = options.params.path.request_id
      return { data: { ...lifecycle(id === requestId ? 'running' : 'failed'), id } }
    })
    await resumePendingWorkspaceDeletions()
    expect(deleteDatabase).toHaveBeenCalledWith(own)
    expect(mocks.purge).toHaveBeenCalledWith(orgA)
    expect(pendingWorkspaceDeletions()).toEqual([])
  }
)

it('isolates cleanup rejection so the remaining workspace is checked in the same pass', async () => {
  isolatedDatabases()
  mocks.mutate.mockResolvedValue({ ...lifecycle('queued'), id: requestId })
  await requestWorkspaceDeletion(orgA, {})
  await requestWorkspaceDeletion(orgB, {})
  mocks.get.mockResolvedValue({ data: { ...lifecycle('running'), id: requestId } })
  mocks.purge.mockRejectedValueOnce(new Error('Vault busy')).mockResolvedValueOnce(undefined)
  await resumePendingWorkspaceDeletions()
  expect(mocks.purge).toHaveBeenCalledWith(orgA)
  expect(mocks.purge).toHaveBeenCalledWith(orgB)
  expect(pendingWorkspaceDeletions()).toEqual([{ organisationId: orgA, requestId }])
})

it('migrates legacy trackers into bounded independent UUID keys', async () => {
  const key = 'kodera.workspace-deletion.v1.' + orgA
  localStorage.setItem(key, requestId)
  expect(pendingWorkspaceDeletions()).toEqual([{ organisationId: orgA, requestId }])
  mocks.mutate.mockResolvedValue({ ...lifecycle('queued'), id: requestId })
  await requestWorkspaceDeletion(orgA, {})
  await requestWorkspaceDeletion(orgA, {})
  expect(localStorage.getItem(key)).toBeNull()
  expect(localStorage.getItem(`kodera:workspace-deletion:${orgA}:${requestId}`)).toBe('1')
  // Invalid persisted entries and duplicate IDs cannot expand the polling pass.
  localStorage.setItem(
    key,
    JSON.stringify([
      requestId,
      'not-a-uuid',
      requestId,
      ...Array.from({ length: 50 }, () => crypto.randomUUID()),
    ])
  )
  expect(pendingWorkspaceDeletions()).toHaveLength(32)
  trackWorkspaceDeletion(orgA, { ...lifecycle('failed'), id: requestId } as Parameters<
    typeof trackWorkspaceDeletion
  >[1])
  expect(pendingWorkspaceDeletions()).toHaveLength(31)
})

it('keeps independent tab writes even with a corrupt legacy tracker and stale tab reads', () => {
  const key = 'kodera.workspace-deletion.v1.' + orgA
  localStorage.setItem(key, '{corrupt')
  const second = '44444444-4444-4444-8444-444444444444'
  const snapshot = pendingWorkspaceDeletions()
  expect(snapshot).toEqual([])
  trackWorkspaceDeletion(orgA, { ...lifecycle('queued'), id: requestId } as Parameters<
    typeof trackWorkspaceDeletion
  >[1])
  // Another tab writes from the same empty snapshot; it cannot replace the first key.
  trackWorkspaceDeletion(orgA, { ...lifecycle('queued'), id: second } as Parameters<
    typeof trackWorkspaceDeletion
  >[1])
  expect(localStorage.getItem(key)).toBeNull()
  expect(localStorage.getItem(`kodera:workspace-deletion:${orgA}:${requestId}`)).toBe('1')
  expect(localStorage.getItem(`kodera:workspace-deletion:${orgA}:${second}`)).toBe('1')
  trackWorkspaceDeletion(orgA, { ...lifecycle('failed'), id: second } as Parameters<
    typeof trackWorkspaceDeletion
  >[1])
  expect(pendingWorkspaceDeletions()).toEqual([{ organisationId: orgA, requestId }])
})

it('validates both UUID key components and caps each workspace tracker', () => {
  localStorage.setItem(`kodera:workspace-deletion:invalid:${requestId}`, '1')
  localStorage.setItem(`kodera:workspace-deletion:${orgA}:invalid`, '1')
  localStorage.setItem(`kodera:workspace-deletion:${orgA}:${requestId}:extra`, '1')
  for (let i = 0; i < 40; i++)
    trackWorkspaceDeletion(orgA, { ...lifecycle('queued'), id: crypto.randomUUID() } as Parameters<
      typeof trackWorkspaceDeletion
    >[1])
  expect(pendingWorkspaceDeletions()).toHaveLength(32)
  expect(
    Object.keys(localStorage).filter(
      (key) =>
        key.startsWith(`kodera:workspace-deletion:${orgA}:`) &&
        !key.endsWith('invalid') &&
        !key.endsWith('extra')
    )
  ).toHaveLength(32)
})

it('preserves both request keys when another tab writes between read and write', () => {
  const second = '44444444-4444-4444-8444-444444444444'
  const setItem = Storage.prototype.setItem
  let interleaved = false
  const spy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (
    this: Storage,
    key,
    value
  ) {
    if (!interleaved && key.includes('workspace-deletion')) {
      interleaved = true
      trackWorkspaceDeletion(orgA, { ...lifecycle('queued'), id: second } as Parameters<
        typeof trackWorkspaceDeletion
      >[1])
    }
    setItem.call(this, key, value)
  })
  try {
    trackWorkspaceDeletion(orgA, { ...lifecycle('queued'), id: requestId } as Parameters<
      typeof trackWorkspaceDeletion
    >[1])
    expect(pendingWorkspaceDeletions()).toEqual(
      expect.arrayContaining([
        { organisationId: orgA, requestId },
        { organisationId: orgA, requestId: second },
      ])
    )
    trackWorkspaceDeletion(orgA, { ...lifecycle('failed'), id: second } as Parameters<
      typeof trackWorkspaceDeletion
    >[1])
    expect(pendingWorkspaceDeletions()).toEqual([{ organisationId: orgA, requestId }])
  } finally {
    spy.mockRestore()
  }
})

it.each(['setItem', 'removeItem'] as const)(
  'recovers legacy and independent requests when migration %s refuses writes',
  (operation) => {
    const organisationId = '11111111-1111-4111-8111-111111111111'
    const legacy = '33333333-3333-4333-8333-333333333333'
    const independent = '44444444-4444-4444-8444-444444444444'
    localStorage.setItem(`kodera.workspace-deletion.v1.${organisationId}`, legacy)
    localStorage.setItem(`kodera:workspace-deletion:${organisationId}:${independent}`, '1')
    const refusal = vi.spyOn(Storage.prototype, operation).mockImplementation(() => {
      throw new DOMException('Storage quota reached', 'QuotaExceededError')
    })
    try {
      expect(pendingWorkspaceDeletions()).toEqual(
        expect.arrayContaining([
          { organisationId, requestId: legacy },
          { organisationId, requestId: independent },
        ])
      )
      expect(pendingWorkspaceDeletions()).toHaveLength(2)
    } finally {
      refusal.mockRestore()
    }
  }
)

it('publishes cutoff before clearing trackers, isolates organisations and unsubscribes', async () => {
  isolatedDatabases()
  const deletion = { ...lifecycle('running'), id: requestId }
  trackWorkspaceDeletion(orgA, {
    ...deletion,
    status: 'queued',
  } as PrivacyApiModule.PrivacyWorkspaceDeletion)
  const listener = vi.fn(() => {
    expect(pendingWorkspaceDeletions()).toEqual([{ organisationId: orgA, requestId }])
    expect(mocks.purge).not.toHaveBeenCalled()
  })
  const other = vi.fn()
  const unsubscribe = subscribeWorkspaceDeletion(orgA, listener)
  const unsubscribeOther = subscribeWorkspaceDeletion(orgB, other)
  try {
    mocks.get.mockResolvedValue({ data: deletion })
    await getWorkspaceDeletion(orgA, requestId)
    expect(listener).toHaveBeenCalledWith(deletion)
    expect(other).not.toHaveBeenCalled()
    expect(pendingWorkspaceDeletions()).toEqual([])
    unsubscribe()
    await getWorkspaceDeletion(orgA, requestId)
    expect(listener).toHaveBeenCalledTimes(1)
  } finally {
    unsubscribe()
    unsubscribeOther()
  }
})

it('does not re-persist a delayed queued create tracker when cutoff finished while create was in flight', async () => {
  isolatedDatabases()
  const delayedId = '88888888-8888-4888-8888-888888888888'
  const cutoffId = '99999999-9999-4999-8999-999999999999'
  let finishCreate!: (value: unknown) => void
  mocks.mutate.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finishCreate = resolve
      })
  )
  const createPromise = requestWorkspaceDeletion(orgA, {})
  mocks.get.mockResolvedValueOnce({ data: { ...lifecycle('completed'), id: cutoffId } })
  await getWorkspaceDeletion(orgA, cutoffId)
  expect(pendingWorkspaceDeletions()).toEqual([])
  finishCreate({ ...lifecycle('queued'), id: delayedId })
  await createPromise
  expect(pendingWorkspaceDeletions()).toEqual([])

  // Background recovery tab (never mounted panel) also observes BroadcastChannel cutoff before delayed GET resolves.
  const sender =
    typeof BroadcastChannel !== 'undefined'
      ? new BroadcastChannel('kodera:workspace-deletion')
      : null
  const stopRec = startWorkspaceDeletionRecovery(() => false)
  try {
    let finishGet!: (value: unknown) => void
    mocks.get.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          finishGet = resolve
        })
    )
    const getPromise = getWorkspaceDeletion(orgA, delayedId)
    if (sender) {
      sender.postMessage({
        organisationId: orgA,
        deletion: { ...lifecycle('completed'), id: cutoffId },
      })
      await new Promise((resolve) => setTimeout(resolve, 20))
    }
    finishGet({ data: { ...lifecycle('queued'), id: delayedId } })
    await getPromise
    if (sender) {
      expect(pendingWorkspaceDeletions()).toEqual([])
      // Pre-cleanup broadcast (cleaned: false) does NOT erase an in-flight durability tracker...
      trackWorkspaceDeletion(orgA, {
        ...lifecycle('queued'),
        id: delayedId,
      } as PrivacyApiModule.PrivacyWorkspaceDeletion)
      expect(pendingWorkspaceDeletions()).toHaveLength(1)
      sender.postMessage({
        organisationId: orgA,
        deletion: { ...lifecycle('completed'), id: cutoffId },
        cleaned: false,
      })
      await new Promise((resolve) => setTimeout(resolve, 20))
      expect(pendingWorkspaceDeletions()).toHaveLength(1)
      // ...while post-cleanup acknowledgement (cleaned: true) clears any recreated tracker.
      sender.postMessage({
        organisationId: orgA,
        deletion: { ...lifecycle('completed'), id: cutoffId },
        cleaned: true,
      })
      await new Promise((resolve) => setTimeout(resolve, 20))
      expect(pendingWorkspaceDeletions()).toEqual([])
    }
  } finally {
    stopRec()
    sender?.close()
  }
})
