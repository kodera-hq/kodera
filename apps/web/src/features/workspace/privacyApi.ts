// GDPR data portability (Art. 20) and erasure (Art. 17) API client (Core API 0.44.0).
// Covers both workspace scope (`/organisations/{id}/workspace/privacy/...`, owner only)
// and personal account scope (`/me/privacy/...`, authenticated member).
// Validates lifecycles and pre-signed download links; never masks 503 proof holds.

import { coreApi } from '../../api/client'
import { mutate } from '../../api/mutations'
import type { components } from '../../api/schema'
import {
  purgeDocsCollabDatabases,
  purgeEspaceVaultDatabases,
  purgeWorkspaceDocsDatabases,
} from '../../auth/localSession'
import { isSafePresignedDownloadUrl } from '../billing/checkoutUrl'
import { wipeEspaceVault } from '../espace/matrix/encryptedCache'

export type PrivacyWorkspaceExport = components['schemas']['PrivacyWorkspaceExport']
export type PrivacyWorkspaceDeletion = components['schemas']['PrivacyWorkspaceDeletion']
export type PrivacyAccountExport = components['schemas']['PrivacyAccountExport']
export type PrivacyAccountDeletion = components['schemas']['PrivacyAccountDeletion']
export type DownloadLink = components['schemas']['DownloadLink']

export type AnyPrivacyExport = PrivacyWorkspaceExport | PrivacyAccountExport
export type AnyPrivacyDeletion = PrivacyWorkspaceDeletion | PrivacyAccountDeletion
export type PrivacyExportStatus = AnyPrivacyExport['status']
export type PrivacyDeletionStatus = AnyPrivacyDeletion['status']
export type PrivacyFailureCode = NonNullable<AnyPrivacyExport['failureCode']>

const EXPORT_STATUSES: ReadonlySet<unknown> = new Set([
  'queued',
  'running',
  'ready',
  'failed',
  'expired',
  'cancelled',
])

const DELETION_STATUSES: ReadonlySet<unknown> = new Set([
  'queued',
  'running',
  'retention_pending',
  'completed',
  'failed',
  'cancelled',
])

const FAILURE_CODES: ReadonlySet<unknown> = new Set([
  null,
  'build_failed',
  'storage_unavailable',
  'identity_conflict',
  'legal_hold',
])

function isIsoOrNull(value: unknown): boolean {
  if (value === null || value === undefined) return true
  return typeof value === 'string' && Number.isFinite(Date.parse(value))
}

function validateLifecycleCommon(
  value: unknown,
  expectedScope: 'workspace' | 'account',
  expectedKind: 'export' | 'deletion',
  allowedStatuses: ReadonlySet<unknown>
): void {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) {
    throw new Error('Privacy lifecycle response is unavailable.')
  }
  const rec = value as Record<string, unknown>
  if (
    typeof rec.id !== 'string' ||
    rec.id.trim().length === 0 ||
    rec.scope !== expectedScope ||
    rec.kind !== expectedKind ||
    !allowedStatuses.has(rec.status) ||
    typeof rec.requestedAt !== 'string' ||
    !Number.isFinite(Date.parse(rec.requestedAt)) ||
    typeof rec.updatedAt !== 'string' ||
    !Number.isFinite(Date.parse(rec.updatedAt)) ||
    !isIsoOrNull(rec.expiresAt) ||
    !isIsoOrNull(rec.purgeAfter) ||
    !FAILURE_CODES.has(rec.failureCode ?? null)
  ) {
    throw new Error('Privacy lifecycle response is unavailable.')
  }
}

function validatePrivacyDownloadLink(value: unknown): asserts value is DownloadLink {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) {
    throw new Error('Privacy export download link is unavailable.')
  }
  const rec = value as Record<string, unknown>
  if (!isSafePresignedDownloadUrl(rec.url, rec.expires_at)) {
    throw new Error('Privacy export download link is unavailable or expired.')
  }
}

export async function requestWorkspaceExport(
  organisationId: string,
  options: { includeMedia: boolean },
  idempotencyKey = crypto.randomUUID()
): Promise<PrivacyWorkspaceExport> {
  const data = await mutate(
    { method: 'post', path: '/organisations/{organisation_id}/workspace/privacy/exports' },
    {
      params: {
        path: { organisation_id: organisationId },
        header: { 'Idempotency-Key': idempotencyKey },
      },
      body: { format: 'zip', includeMedia: options.includeMedia },
    }
  )
  validateLifecycleCommon(data, 'workspace', 'export', EXPORT_STATUSES)
  return data
}

export async function getWorkspaceExport(
  organisationId: string,
  requestId: string
): Promise<PrivacyWorkspaceExport> {
  const { data } = await coreApi().GET(
    '/organisations/{organisation_id}/workspace/privacy/exports/{request_id}',
    {
      params: { path: { organisation_id: organisationId, request_id: requestId } },
    }
  )
  validateLifecycleCommon(data, 'workspace', 'export', EXPORT_STATUSES)
  return data as PrivacyWorkspaceExport
}

export async function getWorkspaceExportDownloadLink(
  organisationId: string,
  requestId: string
): Promise<DownloadLink> {
  const { data } = await coreApi().GET(
    '/organisations/{organisation_id}/workspace/privacy/exports/{request_id}/download',
    {
      params: { path: { organisation_id: organisationId, request_id: requestId } },
    }
  )
  validatePrivacyDownloadLink(data)
  return data
}

export async function requestAccountExport(
  options: { includeMedia: boolean },
  idempotencyKey = crypto.randomUUID()
): Promise<PrivacyAccountExport> {
  const data = await mutate(
    { method: 'post', path: '/me/privacy/exports' },
    {
      params: { header: { 'Idempotency-Key': idempotencyKey } },
      body: { format: 'zip', includeMedia: options.includeMedia },
    }
  )
  validateLifecycleCommon(data, 'account', 'export', EXPORT_STATUSES)
  return data
}

export async function getAccountExport(requestId: string): Promise<PrivacyAccountExport> {
  const { data } = await coreApi().GET('/me/privacy/exports/{request_id}', {
    params: { path: { request_id: requestId } },
  })
  validateLifecycleCommon(data, 'account', 'export', EXPORT_STATUSES)
  return data as PrivacyAccountExport
}

export async function getAccountExportDownloadLink(requestId: string): Promise<DownloadLink> {
  const { data } = await coreApi().GET('/me/privacy/exports/{request_id}/download', {
    params: { path: { request_id: requestId } },
  })
  validatePrivacyDownloadLink(data)
  return data
}

const PENDING_DELETION_PREFIX = 'kodera.workspace-deletion.v1.'
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

const MAX_PENDING_REQUESTS = 32

const REQUEST_KEY_PREFIX = 'kodera:workspace-deletion:'

function requestKey(organisationId: string, requestId: string): string {
  return `${REQUEST_KEY_PREFIX}${organisationId}:${requestId}`
}

function migrateLegacyTracker(organisationId: string): string[] {
  const key = PENDING_DELETION_PREFIX + organisationId
  const raw = localStorage.getItem(key)
  if (raw === null) return []
  let parsed: unknown = []
  try {
    parsed = UUID_PATTERN.test(raw) ? [raw] : JSON.parse(raw)
  } catch {
    // A corrupt legacy array must not block independent new request keys.
  }
  const valid = Array.isArray(parsed)
    ? [
        ...new Set(
          parsed.filter((id): id is string => typeof id === 'string' && UUID_PATTERN.test(id))
        ),
      ].slice(0, MAX_PENDING_REQUESTS)
    : []
  try {
    let count = Object.keys(localStorage).filter((candidate) => {
      const prefix = `${REQUEST_KEY_PREFIX}${organisationId}:`
      return candidate.startsWith(prefix) && UUID_PATTERN.test(candidate.slice(prefix.length))
    }).length
    for (const id of valid) {
      const nextKey = requestKey(organisationId, id)
      if (localStorage.getItem(nextKey) === null && count < MAX_PENDING_REQUESTS) {
        localStorage.setItem(nextKey, '1')
        count++
      }
    }
    localStorage.removeItem(key)
  } catch {
    // Quota or write refusal cannot hide readable IDs or stop discovery of other keys.
  }
  return valid
}

export function pendingWorkspaceDeletions(): { organisationId: string; requestId: string }[] {
  try {
    const entries: { organisationId: string; requestId: string }[] = []
    for (const key of Object.keys(localStorage)) {
      if (!key.startsWith(PENDING_DELETION_PREFIX)) continue
      const organisationId = key.slice(PENDING_DELETION_PREFIX.length)
      if (UUID_PATTERN.test(organisationId))
        entries.push(
          ...migrateLegacyTracker(organisationId).map((requestId) => ({
            organisationId,
            requestId,
          }))
        )
    }
    for (const key of Object.keys(localStorage)) {
      if (!key.startsWith(REQUEST_KEY_PREFIX)) continue
      const [organisationId, requestId, extra] = key.slice(REQUEST_KEY_PREFIX.length).split(':')
      if (
        !organisationId ||
        !requestId ||
        !UUID_PATTERN.test(organisationId) ||
        !UUID_PATTERN.test(requestId) ||
        extra !== undefined
      )
        continue
      entries.push({ organisationId, requestId })
    }
    const counts = new Map<string, number>()
    const seen = new Set<string>()
    return entries.filter(({ organisationId, requestId }) => {
      const key = requestKey(organisationId, requestId)
      const count = counts.get(organisationId) ?? 0
      if (seen.has(key) || count >= MAX_PENDING_REQUESTS) return false
      seen.add(key)
      counts.set(organisationId, count + 1)
      return true
    })
  } catch {
    return []
  }
}

export function trackWorkspaceDeletion(organisationId: string, deletion: AnyPrivacyDeletion): void {
  if (!UUID_PATTERN.test(organisationId) || !UUID_PATTERN.test(deletion.id)) return
  try {
    migrateLegacyTracker(organisationId)
    const key = requestKey(organisationId, deletion.id)
    if (deletion.status === 'failed' || deletion.status === 'cancelled') {
      localStorage.removeItem(key)
    } else {
      // Never rewrite another request's key: concurrent tabs cannot lose updates.
      if (
        localStorage.getItem(key) !== null ||
        pendingWorkspaceDeletions().filter((entry) => entry.organisationId === organisationId)
          .length < MAX_PENDING_REQUESTS
      )
        localStorage.setItem(key, '1')
    }
  } catch {
    // Browsers may disable persistent storage; the current panel can still poll.
  }
}

function forgetWorkspaceDeletion(organisationId: string): void {
  try {
    localStorage.removeItem(PENDING_DELETION_PREFIX + organisationId)
    for (const key of Object.keys(localStorage)) {
      if (key.startsWith(`${REQUEST_KEY_PREFIX}${organisationId}:`)) localStorage.removeItem(key)
    }
  } catch {
    // Cleanup remains repeatable if persistent storage is unavailable.
  }
}

export async function resumePendingWorkspaceDeletions(): Promise<void> {
  const cleaned = new Set<string>()
  for (const { organisationId, requestId } of pendingWorkspaceDeletions()) {
    if (cleaned.has(organisationId)) continue
    try {
      const deletion = await getWorkspaceDeletion(organisationId, requestId)
      if (['running', 'retention_pending', 'completed'].includes(deletion.status))
        cleaned.add(organisationId)
    } catch {
      // Missing requests and authentication failures do not establish cutoff.
      // A rejected local cleanup must not starve other requests either.
    }
  }
}

export function startWorkspaceDeletionRecovery(canCheck: () => boolean = () => true): () => void {
  ensureWorkspaceDeletionChannel()
  let stopped = false
  let running = false
  const check = async () => {
    if (stopped || running || !canCheck()) return
    running = true
    try {
      await resumePendingWorkspaceDeletions()
    } finally {
      running = false
    }
  }
  void check().catch(() => undefined)
  const timer = window.setInterval(() => void check().catch(() => undefined), 60_000)
  const resume = () => void check().catch(() => undefined)
  window.addEventListener('online', resume)
  window.addEventListener('focus', resume)
  return () => {
    stopped = true
    window.clearInterval(timer)
    window.removeEventListener('online', resume)
    window.removeEventListener('focus', resume)
  }
}

async function cleanupWorkspaceAtCutoff(organisationId: string, status: string): Promise<void> {
  // Public running/completed states are projected only after the operator's cutoff.
  if (!['running', 'retention_pending', 'completed'].includes(status)) return
  await purgeWorkspaceDocsDatabases(organisationId)
  const { purgeOrganisationEncryptedCache } = await import('../espace/matrix/encryptedCache')
  await purgeOrganisationEncryptedCache(organisationId)
  forgetWorkspaceDeletion(organisationId)
}

function workspaceDeletionResponse(value: unknown): PrivacyWorkspaceDeletion {
  const normalized =
    value && typeof value === 'object' && 'status' in value
      ? {
          ...value,
          status:
            value.status === 'cutoff' || value.status === 'core_purged'
              ? 'running'
              : value.status === 'complete'
                ? 'completed'
                : value.status,
        }
      : value
  validateLifecycleCommon(normalized, 'workspace', 'deletion', DELETION_STATUSES)
  return normalized as PrivacyWorkspaceDeletion
}

export async function requestWorkspaceDeletion(
  organisationId: string,
  options: { reason?: string },
  idempotencyKey: string = crypto.randomUUID()
): Promise<PrivacyWorkspaceDeletion> {
  ensureWorkspaceDeletionChannel()
  const cutoffRevBefore = workspaceCutoffRevisions.get(organisationId) ?? 0
  const trimmedReason = options.reason?.trim()
  const data = await mutate(
    { method: 'post', path: '/organisations/{organisation_id}/workspace/privacy/deletions' },
    {
      params: {
        path: { organisation_id: organisationId },
        header: { 'Idempotency-Key': idempotencyKey },
      },
      body: {
        confirmation: 'delete',
        ...(trimmedReason ? { reason: trimmedReason } : {}),
      },
    }
  )
  const deletion = workspaceDeletionResponse(data)
  if (
    ['running', 'retention_pending', 'completed'].includes(deletion.status) ||
    (workspaceCutoffRevisions.get(organisationId) ?? 0) === cutoffRevBefore
  ) {
    trackWorkspaceDeletion(organisationId, deletion)
  }
  publishWorkspaceDeletionAtCutoff(organisationId, deletion)
  await cleanupWorkspaceAtCutoff(organisationId, deletion.status)
  publishWorkspaceDeletionCleaned(organisationId, deletion)
  return deletion
}

type WorkspaceDeletionListener = (deletion: PrivacyWorkspaceDeletion) => void
const workspaceDeletionListeners = new Map<string, Set<WorkspaceDeletionListener>>()
const workspaceCutoffRevisions = new Map<string, number>()
const WORKSPACE_DELETION_CHANNEL = 'kodera:workspace-deletion'
let workspaceDeletionChannel: BroadcastChannel | null = null

function notifyWorkspaceDeletionListeners(
  organisationId: string,
  deletion: PrivacyWorkspaceDeletion
): void {
  workspaceCutoffRevisions.set(
    organisationId,
    (workspaceCutoffRevisions.get(organisationId) ?? 0) + 1
  )
  for (const listener of workspaceDeletionListeners.get(organisationId) ?? []) listener(deletion)
}

function ensureWorkspaceDeletionChannel(): BroadcastChannel | null {
  if (typeof BroadcastChannel === 'undefined') return null
  if (!workspaceDeletionChannel) {
    workspaceDeletionChannel = new BroadcastChannel(WORKSPACE_DELETION_CHANNEL)
    workspaceDeletionChannel.onmessage = (event: MessageEvent) => {
      const payload = event.data as {
        organisationId?: unknown
        deletion?: unknown
        cleaned?: unknown
      } | null
      if (!payload || typeof payload.organisationId !== 'string') return
      try {
        const parsed = workspaceDeletionResponse(payload.deletion)
        notifyWorkspaceDeletionListeners(payload.organisationId, parsed)
        if (
          payload.cleaned === true &&
          ['running', 'retention_pending', 'completed'].includes(parsed.status)
        ) {
          forgetWorkspaceDeletion(payload.organisationId)
        }
      } catch {
        // Ignore malformed cross-tab messages.
      }
    }
  }
  return workspaceDeletionChannel
}

function publishWorkspaceDeletionAtCutoff(
  organisationId: string,
  deletion: PrivacyWorkspaceDeletion
): void {
  if (!['running', 'retention_pending', 'completed'].includes(deletion.status)) return
  notifyWorkspaceDeletionListeners(organisationId, deletion)
  try {
    ensureWorkspaceDeletionChannel()?.postMessage({
      organisationId,
      deletion,
      cleaned: false,
    })
  } catch {
    // Ignore closed or unavailable BroadcastChannel environments.
  }
}

function publishWorkspaceDeletionCleaned(
  organisationId: string,
  deletion: PrivacyWorkspaceDeletion
): void {
  if (!['running', 'retention_pending', 'completed'].includes(deletion.status)) return
  try {
    ensureWorkspaceDeletionChannel()?.postMessage({
      organisationId,
      deletion,
      cleaned: true,
    })
  } catch {
    // Ignore closed or unavailable BroadcastChannel environments.
  }
}

export function subscribeWorkspaceDeletion(
  organisationId: string,
  listener: WorkspaceDeletionListener
): () => void {
  ensureWorkspaceDeletionChannel()
  const listeners = workspaceDeletionListeners.get(organisationId) ?? new Set()
  listeners.add(listener)
  workspaceDeletionListeners.set(organisationId, listeners)
  return () => {
    listeners.delete(listener)
    if (listeners.size === 0) workspaceDeletionListeners.delete(organisationId)
  }
}

export function resetWorkspaceDeletionChannelForTests(): void {
  try {
    workspaceDeletionChannel?.close()
  } catch {
    // Ignore already-closed channels.
  }
  workspaceDeletionChannel = null
  workspaceDeletionListeners.clear()
  workspaceCutoffRevisions.clear()
}

export async function getWorkspaceDeletion(
  organisationId: string,
  requestId: string
): Promise<PrivacyWorkspaceDeletion> {
  ensureWorkspaceDeletionChannel()
  const cutoffRevBefore = workspaceCutoffRevisions.get(organisationId) ?? 0
  const { data } = await coreApi().GET(
    '/organisations/{organisation_id}/workspace/privacy/deletions/{request_id}',
    {
      params: { path: { organisation_id: organisationId, request_id: requestId } },
    }
  )
  const deletion = workspaceDeletionResponse(data)
  if (
    ['running', 'retention_pending', 'completed'].includes(deletion.status) ||
    (workspaceCutoffRevisions.get(organisationId) ?? 0) === cutoffRevBefore
  ) {
    trackWorkspaceDeletion(organisationId, deletion)
  }
  publishWorkspaceDeletionAtCutoff(organisationId, deletion)
  await cleanupWorkspaceAtCutoff(organisationId, deletion.status)
  publishWorkspaceDeletionCleaned(organisationId, deletion)
  return deletion
}

export async function requestAccountDeletion(
  options: { reason?: string },
  idempotencyKey = crypto.randomUUID()
): Promise<PrivacyAccountDeletion> {
  const trimmedReason = options.reason?.trim()
  const data = await mutate(
    { method: 'post', path: '/me/privacy/deletions' },
    {
      params: { header: { 'Idempotency-Key': idempotencyKey } },
      body: {
        confirmation: 'delete',
        ...(trimmedReason ? { reason: trimmedReason } : {}),
      },
    }
  )
  validateLifecycleCommon(data, 'account', 'deletion', DELETION_STATUSES)
  await wipeEspaceVault().catch(() => undefined)
  purgeEspaceVaultDatabases()
  purgeDocsCollabDatabases(true)
  return data
}

export async function getAccountDeletion(requestId: string): Promise<PrivacyAccountDeletion> {
  const { data } = await coreApi().GET('/me/privacy/deletions/{request_id}', {
    params: { path: { request_id: requestId } },
  })
  validateLifecycleCommon(data, 'account', 'deletion', DELETION_STATUSES)
  return data as PrivacyAccountDeletion
}
