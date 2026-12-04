import { webcrypto } from 'node:crypto'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { clearLocalSessionStorage, CONFIDENTIAL_STATE_DATABASE } from '../../auth/localSession'
import { createTestVaultIndexedDb } from '../espace/matrix/testVaultIdb'
import { initializeConfidentialState, openConfidentialState } from './local-state'

const owner = '01950000-0000-7000-8000-000000000001'
beforeEach(async () => {
  vi.stubGlobal('crypto', webcrypto)
  const key = await webcrypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, false, [
    'encrypt',
    'decrypt',
  ])
  vi.stubGlobal('CryptoKey', key.constructor)
  vi.stubGlobal('isSecureContext', true)
})
afterEach(() => {
  clearLocalSessionStorage()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

it('closes confidential handles before deleting their database on sign-out', async () => {
  const idb = createTestVaultIndexedDb()
  vi.stubGlobal('indexedDB', idb)
  const store = await initializeConfidentialState(owner)
  const reopened = await openConfidentialState(owner)
  clearLocalSessionStorage()
  expect(idb.deletedDatabases).toContain(CONFIDENTIAL_STATE_DATABASE)
  await vi.waitFor(() => expect(idb.hasDatabase(CONFIDENTIAL_STATE_DATABASE)).toBe(false))
  for (const handle of [store, reopened]) {
    await expect(
      handle.readUniqueDeviceVault({ organisationId: owner, membershipId: owner })
    ).rejects.toMatchObject({ code: 'closed' })
  }
})

it('retires a pending database open before it can create confidential state', async () => {
  const abort = vi.fn()
  const request = {
    result: { close: vi.fn() },
    transaction: { abort },
  } as unknown as IDBOpenDBRequest
  const deleteDatabase = vi.fn()
  vi.stubGlobal('indexedDB', { open: () => request, deleteDatabase })
  const opening = initializeConfidentialState(owner)
  const rejected = expect(opening).rejects.toMatchObject({ code: 'closed' })
  clearLocalSessionStorage()
  request.onupgradeneeded?.call(request, new Event('upgradeneeded') as IDBVersionChangeEvent)
  expect(abort).toHaveBeenCalledOnce()
  request.onsuccess?.call(request, new Event('success'))
  await rejected
  expect(request.result.close).toHaveBeenCalledOnce()
  expect(deleteDatabase).toHaveBeenCalledWith(CONFIDENTIAL_STATE_DATABASE)
})

it('prevents initialization suspended in WebCrypto from recreating state after sign-out', async () => {
  const idb = createTestVaultIndexedDb()
  vi.stubGlobal('indexedDB', idb)
  const generate = webcrypto.subtle.generateKey.bind(webcrypto.subtle)
  let release!: () => void
  const held = new Promise<void>((resolve) => {
    release = resolve
  })
  const delayed = vi.spyOn(webcrypto.subtle, 'generateKey').mockImplementation(async (...args) => {
    const key = await generate(...args)
    await held
    return key
  })
  const opening = initializeConfidentialState(owner)
  const rejected = expect(opening).rejects.toMatchObject({ code: 'closed' })
  await vi.waitFor(() => expect(delayed).toHaveBeenCalledOnce())
  clearLocalSessionStorage()
  release()
  await rejected
  await vi.waitFor(() => expect(idb.hasDatabase(CONFIDENTIAL_STATE_DATABASE)).toBe(false))
})

it('stops an archive restore suspended in encryption before it can persist', async () => {
  const idb = createTestVaultIndexedDb()
  vi.stubGlobal('indexedDB', idb)
  const store = await initializeConfidentialState(owner)
  let release!: () => void
  const held = new Promise<void>((resolve) => {
    release = resolve
  })
  const encrypt = webcrypto.subtle.encrypt.bind(webcrypto.subtle)
  const delayed = vi.spyOn(webcrypto.subtle, 'encrypt').mockImplementation(async (...args) => {
    const ciphertext = await encrypt(...args)
    await held
    return ciphertext
  })
  const restoring = store.restoreUniqueDeviceVault(
    {
      ownerId: owner,
      organisationId: owner,
      membershipId: owner,
      devicePublicKey: '41'.repeat(32),
      kind: 'device-vault',
    },
    { generation: 1, checkpoint: new Uint8Array([1]), pendingSends: [] }
  )
  const rejected = expect(restoring).rejects.toMatchObject({ code: 'closed' })
  await vi.waitFor(() => expect(delayed).toHaveBeenCalledOnce())
  clearLocalSessionStorage()
  release()
  await rejected
  await vi.waitFor(() => expect(idb.hasDatabase(CONFIDENTIAL_STATE_DATABASE)).toBe(false))
})

it('aborts an active confidential transaction during synchronous sign-out', async () => {
  const idb = createTestVaultIndexedDb()
  vi.stubGlobal('indexedDB', idb)
  const opened = vi.spyOn(idb, 'open')
  const store = await initializeConfidentialState(owner)
  const db = opened.mock.results[0]!.value.result as IDBDatabase
  const starting = vi.spyOn(db, 'transaction')
  const reading = store.readUniqueDeviceVault({ organisationId: owner, membershipId: owner })
  const rejected = expect(reading).rejects.toBeInstanceOf(Error)
  const tx = starting.mock.results[0]!.value as IDBTransaction
  const abort = vi.spyOn(tx, 'abort')
  clearLocalSessionStorage()
  expect(abort).toHaveBeenCalled()
  await rejected
})

it('refuses or aborts a fenced compare-and-swap before it commits', async () => {
  const idb = createTestVaultIndexedDb()
  vi.stubGlobal('indexedDB', idb)
  const opened = vi.spyOn(idb, 'open')
  const store = await initializeConfidentialState(owner)
  const db = opened.mock.results[0]!.value.result as IDBDatabase
  const openTransaction = db.transaction.bind(db)
  const scope = {
    kind: 'room' as const,
    ownerId: owner,
    organisationId: owner,
    membershipId: owner,
    devicePublicKey: '42'.repeat(32),
    roomId: owner,
  }
  const state = (byte: number) => ({
    checkpoint: new Uint8Array([byte]),
    pendingSends: [{ id: owner, ciphertext: new Uint8Array([byte, byte]) }],
  })
  expect(await store.compareAndSwap([{ scope, expectedGeneration: 0, state: state(1) }])).toEqual([
    1,
  ])
  const unchanged = async () => {
    const stored = await store.read(scope)
    expect(stored?.generation).toBe(1)
    expect(Array.from(stored!.checkpoint)).toEqual([1])
    expect(Array.from(stored!.pendingSends[0]!.ciphertext)).toEqual([1, 1])
  }

  // Already aborted: refused before any encryption.
  const early = new AbortController()
  early.abort()
  await expect(
    store.compareAndSwap([{ scope, expectedGeneration: 1, state: state(2) }], {
      signal: early.signal,
    })
  ).rejects.toMatchObject({ code: 'conflict' })
  await unchanged()

  // Aborted while encryption is suspended: refused before the readwrite transaction opens.
  let release!: () => void
  const held = new Promise<void>((resolve) => {
    release = resolve
  })
  const encrypt = webcrypto.subtle.encrypt.bind(webcrypto.subtle)
  const delayed = vi.spyOn(webcrypto.subtle, 'encrypt').mockImplementation(async (...args) => {
    const ciphertext = await encrypt(...args)
    await held
    return ciphertext
  })
  const starting = vi.spyOn(db, 'transaction')
  const mid = new AbortController()
  const midWrite = store.compareAndSwap([{ scope, expectedGeneration: 1, state: state(3) }], {
    signal: mid.signal,
  })
  const midRejected = expect(midWrite).rejects.toMatchObject({ code: 'conflict' })
  await vi.waitFor(() => expect(delayed).toHaveBeenCalledOnce())
  mid.abort()
  release()
  await midRejected
  expect(starting.mock.calls.some(([, mode]) => mode === 'readwrite')).toBe(false)
  delayed.mockRestore()
  await unchanged()

  // Aborted while the readwrite transaction is pending: the transaction is rolled back.
  const late = new AbortController()
  starting.mockClear()
  starting.mockImplementation((...args) => {
    const tx = openTransaction(...args)
    if (args[1] === 'readwrite') queueMicrotask(() => late.abort())
    return tx
  })
  await expect(
    store.compareAndSwap([{ scope, expectedGeneration: 1, state: state(4) }], {
      signal: late.signal,
    })
  ).rejects.toMatchObject({ code: 'conflict' })
  expect(starting.mock.calls.some(([, mode]) => mode === 'readwrite')).toBe(true)
  starting.mockRestore()
  await unchanged()

  // An unfenced write still commits at the next generation.
  expect(await store.compareAndSwap([{ scope, expectedGeneration: 1, state: state(5) }])).toEqual([
    2,
  ])
  store.close()
})
