import { retireSessionGeneration } from './sessionGeneration'
import { clearKnownSharedRealmSlugs } from './sharedRealmHints'

// Explicit logout discards the console's local customer data. Storage is
// best-effort: browser policy must not prevent in-memory logout or navigation.

/**
 * Espace's encrypted device vault (`features/espace/matrix/encryptedCache.ts`) and legacy
 * timeline database (`features/espace/matrix/timelineCache.ts`). Named here as lightweight string
 * constants, never statically imported, so the entry bundle stays lean and sign-out / principal
 * switches always purge both databases whether or not Espace was opened in this tab.
 */
export const ESPACE_VAULT_DATABASE = 'kodera.espace-vault.v1'
export const ESPACE_VAULT_WIPE_CHANNEL = 'kodera.espace-vault.wipe.v1'
export const ESPACE_TIMELINE_DATABASE = 'kodera-espace-timelines'

/**
 * Returns `ESPACE_VAULT_WIPE_CHANNEL` in browser builds and isolates each JSDOM module realm in
 * Vitest (`import.meta.env.MODE === 'test'`), where `node:worker_threads` shares `BroadcastChannel`
 * across parallel test workers and `window.process` is absent on JSDOM `globalThis`.
 */
export const ESPACE_VAULT_REALM_ID = globalThis.crypto.randomUUID()

const ESPACE_VAULT_WIPE_REALM_CHANNEL =
  import.meta.env.MODE === 'test'
    ? `${ESPACE_VAULT_WIPE_CHANNEL}:${ESPACE_VAULT_REALM_ID}`
    : ESPACE_VAULT_WIPE_CHANNEL

export function espaceVaultWipeChannelName(): string {
  return ESPACE_VAULT_WIPE_REALM_CHANNEL
}

/**
 * Collaborative document Yjs offline buffer prefix and registry key
 * (`features/docs/collabSession.ts`). Named here without importing Yjs or `y-indexeddb` so the
 * entry bundle never pulls collaborative editor code on initial page load.
 */
export const DOCS_COLLAB_DATABASE = 'kodera-docs-collab'
export const DOCS_COLLAB_DATABASE_PREFIX = 'kodera-docs-yjs:'
export const DOCS_COLLAB_REGISTRY_KEY = 'kodera.web.docs-collab-dbs'
export const CONFIDENTIAL_STATE_DATABASE = 'kodera.confidential-state.v1'
export function purgeConfidentialStateDatabases(): void {
  try {
    globalThis.dispatchEvent?.(
      Object.assign(new Event('kodera.confidential-state.wipe.v1'), {
        senderRealmId: ESPACE_VAULT_REALM_ID,
      })
    )
  } catch {
    /* Continue sign-out even if a handle is already closed. */
  }
  try {
    if (typeof BroadcastChannel === 'function') {
      const channel = new BroadcastChannel(
        import.meta.env.MODE === 'test'
          ? `kodera.confidential-state.wipe.v1:${ESPACE_VAULT_REALM_ID}`
          : 'kodera.confidential-state.wipe.v1'
      )
      channel.postMessage({ type: 'wipe', senderRealmId: ESPACE_VAULT_REALM_ID })
      channel.close()
    }
  } catch {
    /* Ignore restricted BroadcastChannel environments. */
  }
  try {
    globalThis.indexedDB?.deleteDatabase(CONFIDENTIAL_STATE_DATABASE)
  } catch {
    /* Ignore restricted IndexedDB environments. */
  }
}

export const PUSH_COPY_CACHE = 'kodera-push-copy-v1'

const cleanupListeners = new Set<() => void>()
const espaceVaultCleanupListeners = new Set<() => void>()
const docsCollabCleanupListeners = new Set<(organisationId?: string) => void>()
const organisationCleanupListeners = new Set<(organisationId: string) => void>()

/**
 * Registers an in-memory teardown hook (for example closing an open `y-indexeddb` handle) before
 * IndexedDB databases are deleted on sign-out. Returns an unsubscribe function.
 */
export function registerLocalSessionCleanup(listener: () => void): () => void {
  cleanupListeners.add(listener)
  return () => {
    cleanupListeners.delete(listener)
  }
}

/**
 * Registers an Espace vault cryptographic teardown hook invoked on sign-out, principal switch,
 * session termination, and GDPR Art. 17 erasure before IndexedDB deletion.
 */
export function registerEspaceVaultCleanup(listener: () => void): () => void {
  espaceVaultCleanupListeners.add(listener)
  return () => {
    espaceVaultCleanupListeners.delete(listener)
  }
}

/**
 * Registers a per-organisation teardown hook invoked when leaving an organisation route so scoped
 * `blob:` URLs are deterministically revoked without pulling Espace chunks into the entry bundle.
 */
export function registerOrganisationSwitchCleanup(
  listener: (organisationId: string) => void
): () => void {
  organisationCleanupListeners.add(listener)
  return () => {
    organisationCleanupListeners.delete(listener)
  }
}

export function notifyOrganisationCleanup(organisationId: string): void {
  if (!organisationId) return
  for (const listener of [...organisationCleanupListeners]) {
    try {
      listener(organisationId)
    } catch {
      // Never block route transitions on a cleanup listener error.
    }
  }
}

/**
 * Registers a collaborative Yjs IndexedDB handle teardown hook invoked before `kodera-docs-yjs:*`
 * databases are deleted on sign-out, principal switch, session termination, or GDPR erasure.
 */
export function registerDocsCollabCleanup(listener: (organisationId?: string) => void): () => void {
  docsCollabCleanupListeners.add(listener)
  return () => {
    docsCollabCleanupListeners.delete(listener)
  }
}

function readRegisteredDocsDatabases(): string[] {
  try {
    const raw = window.localStorage.getItem(DOCS_COLLAB_REGISTRY_KEY)
    if (!raw) return []
    const parsed: unknown = JSON.parse(raw)
    if (!Array.isArray(parsed)) return []
    return parsed.filter(
      (entry): entry is string =>
        typeof entry === 'string' && entry.startsWith(DOCS_COLLAB_DATABASE_PREFIX)
    )
  } catch {
    return []
  }
}

export function purgeEspaceVaultDatabases(): void {
  for (const listener of [...espaceVaultCleanupListeners]) {
    try {
      listener()
    } catch {
      // Never block vault wipe on a listener error.
    }
  }
  try {
    if (typeof BroadcastChannel === 'function') {
      const channel = new BroadcastChannel(espaceVaultWipeChannelName())
      channel.postMessage({ type: 'wipe', senderRealmId: ESPACE_VAULT_REALM_ID })
      channel.close()
    }
  } catch {
    // Ignore restricted BroadcastChannel environments.
  }
  try {
    const idb = globalThis.indexedDB
    if (idb !== undefined && typeof idb.deleteDatabase === 'function') {
      idb.deleteDatabase(ESPACE_VAULT_DATABASE)
      idb.deleteDatabase(ESPACE_TIMELINE_DATABASE)
    }
  } catch {
    // Ignore restricted IndexedDB environments.
  }
}

export async function purgeWorkspaceDocsDatabases(organisationId: string): Promise<void> {
  const prefix = `${DOCS_COLLAB_DATABASE_PREFIX}${organisationId.replace(/[^a-zA-Z0-9_-]/g, '_').slice(0, 48)}:`
  for (const listener of [...docsCollabCleanupListeners]) listener(organisationId)
  const registered = readRegisteredDocsDatabases()
  const idb = globalThis.indexedDB
  const discovered = (await idb?.databases?.()) ?? []
  const targets = new Set(
    [...registered, ...discovered.flatMap((entry) => (entry.name ? [entry.name] : []))].filter(
      (name) => name.startsWith(prefix)
    )
  )
  for (const name of targets) {
    await new Promise<void>((resolve, reject) => {
      if (!idb) {
        resolve()
        return
      }
      const request = idb.deleteDatabase(name)
      // Storage test doubles may complete synchronously.
      if (!request) {
        resolve()
        return
      }
      request.onsuccess = () => resolve()
      request.onerror = () =>
        reject(request.error ?? new Error('Workspace database cleanup failed.'))
      request.onblocked = () => reject(new Error('Workspace database cleanup is blocked.'))
    })
    for (const key of Object.keys(localStorage)) {
      if (key.startsWith(`${DOCS_COLLAB_REGISTRY_KEY}.${name}`)) localStorage.removeItem(key)
    }
  }
  localStorage.setItem(
    DOCS_COLLAB_REGISTRY_KEY,
    JSON.stringify(registered.filter((name) => !name.startsWith(prefix)))
  )
}

export function purgeDocsCollabDatabases(clearRegistryKey = false): void {
  for (const listener of [...docsCollabCleanupListeners]) {
    try {
      listener()
    } catch {
      // Never block docs database purge on a listener error.
    }
  }
  const docsDatabases = readRegisteredDocsDatabases()
  if (clearRegistryKey) {
    try {
      for (const key of Object.keys(window.localStorage)) {
        if (key === DOCS_COLLAB_REGISTRY_KEY || key.startsWith(`${DOCS_COLLAB_REGISTRY_KEY}.`)) {
          window.localStorage.removeItem(key)
        }
      }
    } catch {
      // Ignore restricted localStorage environments.
    }
  }
  try {
    const idb = globalThis.indexedDB
    if (idb !== undefined && typeof idb.deleteDatabase === 'function') {
      idb.deleteDatabase(DOCS_COLLAB_DATABASE)
      for (const dbName of docsDatabases) {
        idb.deleteDatabase(dbName)
      }
      if (typeof idb.databases === 'function') {
        void idb
          .databases()
          .then((entries) => {
            for (const entry of entries) {
              if (
                typeof entry.name === 'string' &&
                entry.name.startsWith(DOCS_COLLAB_DATABASE_PREFIX) &&
                !docsDatabases.includes(entry.name)
              ) {
                try {
                  idb.deleteDatabase(entry.name)
                } catch {
                  // Ignore late IndexedDB refusal.
                }
              }
            }
          })
          .catch(() => {
            // Ignore unsupported/refused databases() enumeration.
          })
      }
    }
  } catch {
    // No IndexedDB here (a private window may refuse it): nothing was kept either.
  }
}

export interface ClearLocalSessionOptions {
  readonly skipBrowserPushCleanup?: boolean | undefined
}

export function clearLocalSessionStorage(options?: ClearLocalSessionOptions): void {
  clearKnownSharedRealmSlugs()
  retireSessionGeneration()
  for (const listener of [...cleanupListeners]) {
    try {
      listener()
    } catch {
      // Never block sign-out on a cleanup listener error.
    }
  }

  if (options?.skipBrowserPushCleanup !== true) {
    try {
      void globalThis.caches?.delete(PUSH_COPY_CACHE)?.catch(() => undefined)
    } catch {
      // Ignore restricted CacheStorage environments.
    }

    if (
      typeof navigator !== 'undefined' &&
      'serviceWorker' in navigator &&
      typeof window !== 'undefined' &&
      'PushManager' in window &&
      'Notification' in window
    ) {
      try {
        void navigator.serviceWorker
          .getRegistration(import.meta.env.BASE_URL)
          .then((reg) => reg?.pushManager.getSubscription())
          .then((sub) => sub?.unsubscribe())
          .catch(() => undefined)
      } catch {
        // Best-effort browser push unsubscribe.
      }
    }
  }

  purgeEspaceVaultDatabases()
  purgeDocsCollabDatabases(false)
  purgeConfidentialStateDatabases()

  for (const kind of ['sessionStorage', 'localStorage'] as const) {
    try {
      const storage = window[kind]
      for (const key of Object.keys(storage)) {
        if (
          key.startsWith('kodera.docs.') ||
          key.startsWith('kodera.inbox.reminders.') ||
          key.startsWith('kodera.web.') ||
          key.startsWith('kodera.profile.') ||
          key.startsWith('kodera.muted-channels.') ||
          key.startsWith('kodera.favorite-channels.') ||
          key.startsWith('kodera.onboarding.') ||
          key.startsWith('kodera.workspace-deletion.') ||
          key.startsWith('kodera:workspace-deletion:') ||
          key.startsWith('kodera:drafts:') ||
          key.startsWith('kodera:last-channel:') ||
          key.startsWith('order-draft:') ||
          key.startsWith('order-draft-latest:')
        ) {
          storage.removeItem(key)
        }
      }
    } catch {
      // No exception details: browser storage may carry personal form values.
    }
  }
}
