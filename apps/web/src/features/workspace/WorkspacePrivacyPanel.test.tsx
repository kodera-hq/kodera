import { registerSecuritySessionCleanup } from '../security/localSecuritySession'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import i18n from '@/i18n'
import {
  hasTelemetryConsent,
  setTelemetryConsent,
  setTelemetryScope,
} from '../../analytics/telemetry/consent'
import { ApiProblem } from '../../api/client'
import type * as PrivacyApiModule from './privacyApi'
import type * as ApiClientModule from '../../api/client'
import {
  pendingWorkspaceDeletions,
  trackWorkspaceDeletion,
  startWorkspaceDeletionRecovery,
} from './privacyApi'
import { WorkspacePrivacyPanel } from './WorkspacePrivacyPanel'

const apiMocks = vi.hoisted(() => ({
  requestAccountExport: vi.fn(),
  getAccountExport: vi.fn(),
  getAccountExportDownloadLink: vi.fn(),
  requestWorkspaceExport: vi.fn(),
  getWorkspaceExport: vi.fn(),
  getWorkspaceExportDownloadLink: vi.fn(),
  requestWorkspaceDeletion: vi.fn(),
  getWorkspaceDeletion: vi.fn(),
  requestAccountDeletion: vi.fn(),
  getAccountDeletion: vi.fn(),
}))

const recoveryMocks = vi.hoisted(() => ({ get: vi.fn(), purge: vi.fn(async () => undefined) }))
vi.mock('../../api/client', async (original) => ({
  ...(await original<typeof ApiClientModule>()),
  coreApi: () => ({ GET: recoveryMocks.get }),
}))
vi.mock('../espace/matrix/encryptedCache', () => ({
  purgeOrganisationEncryptedCache: recoveryMocks.purge,
}))

vi.mock('./privacyApi', async (importOriginal) => {
  const actual = await importOriginal<typeof PrivacyApiModule>()
  return {
    ...actual,
    ...apiMocks,
  }
})

const ownerRole = 'org_owner' as const
const memberRole = 'org_member' as const

beforeEach(async () => {
  await i18n.changeLanguage('fr')
  vi.spyOn(window, 'open').mockReturnValue(null)
  for (const fn of Object.values(apiMocks)) fn.mockReset()
  recoveryMocks.get.mockReset()
  recoveryMocks.purge.mockClear()
})

afterEach(async () => {
  act(() => {
    setTelemetryScope(undefined)
  })
  localStorage.clear()
  vi.unstubAllEnvs()
  await act(async () => {
    await i18n.changeLanguage('fr')
  })
  vi.restoreAllMocks()
})

describe('WorkspacePrivacyPanel GDPR Art. 20 exports & Art. 17 erasure', () => {
  it('progresses GDPR export from queued -> ready -> download and surfaces 503 / legal_hold states', async () => {
    const user = userEvent.setup()
    const futureExpiry = new Date(Date.now() + 3_600_000).toISOString()

    apiMocks.requestWorkspaceExport.mockResolvedValueOnce({
      id: '00000000-0000-7000-8000-000000000010',
      scope: 'workspace',
      kind: 'export',
      status: 'queued',
      requestedAt: '2026-11-13T12:00:00Z',
      updatedAt: '2026-11-13T12:00:00Z',
      expiresAt: null,
      purgeAfter: null,
      failureCode: null,
    })

    apiMocks.getWorkspaceExport.mockResolvedValueOnce({
      id: '00000000-0000-7000-8000-000000000010',
      scope: 'workspace',
      kind: 'export',
      status: 'ready',
      requestedAt: '2026-11-13T12:00:00Z',
      updatedAt: '2026-11-13T12:02:00Z',
      expiresAt: futureExpiry,
      purgeAfter: null,
      failureCode: null,
    })

    apiMocks.getWorkspaceExportDownloadLink.mockResolvedValueOnce({
      url: 'https://storage.example.test/privacy/workspace-export.zip',
      expires_at: futureExpiry,
      content_type: 'application/zip',
    })

    const { container } = render(
      <WorkspacePrivacyPanel org="acme-sa" organisationId="org-1" role={ownerRole} />
    )

    await user.click(screen.getByRole('button', { name: 'Préparer l’export de l’espace' }))
    expect(apiMocks.requestWorkspaceExport).toHaveBeenCalledWith('org-1', { includeMedia: true })
    expect(await screen.findByText('En file d’attente')).toBeVisible()

    await user.click(screen.getByRole('button', { name: 'Actualiser l’état' }))
    expect(await screen.findByText('Prêt au téléchargement')).toBeVisible()

    await user.click(screen.getByRole('button', { name: 'Télécharger l’archive ZIP signée' }))
    await waitFor(() =>
      expect(window.open).toHaveBeenCalledWith(
        'https://storage.example.test/privacy/workspace-export.zip',
        '_blank',
        'noopener,noreferrer'
      )
    )

    // Verify 503 proof-unavailable hold state on account export
    apiMocks.requestAccountExport.mockRejectedValueOnce(
      new ApiProblem({
        type: 'https://kodera.io/problems/service-unavailable',
        title: 'Proof unavailable',
        status: 503,
      })
    )
    await user.click(screen.getByRole('button', { name: 'Préparer mon export personnel' }))
    expect(
      await screen.findByText(/En attente \(HTTP 503 — preuve ou stockage indisponible\)/)
    ).toBeVisible()

    expect(container.querySelectorAll('[style]')).toHaveLength(0)
  })

  it('enforces exact slug re-entry confirmation and discloses Code de commerce L123-22 statutory retention in FR and EN', async () => {
    const user = userEvent.setup()

    apiMocks.requestWorkspaceDeletion.mockResolvedValueOnce({
      id: '00000000-0000-7000-8000-000000000020',
      scope: 'workspace',
      kind: 'deletion',
      status: 'retention_pending',
      requestedAt: '2026-11-13T12:10:00Z',
      updatedAt: '2026-11-13T12:11:00Z',
      expiresAt: null,
      purgeAfter: '2036-11-13T12:10:00Z',
      failureCode: null,
    })

    const { container, rerender } = render(
      <WorkspacePrivacyPanel
        org="acme-sa"
        organisationId="org-1"
        role={ownerRole}
        initialAccountExport={{
          id: '00000000-0000-7000-8000-000000000099',
          scope: 'account',
          kind: 'export',
          status: 'failed',
          requestedAt: '2026-11-13T12:00:00Z',
          updatedAt: '2026-11-13T12:05:00Z',
          expiresAt: null,
          purgeAfter: null,
          failureCode: 'legal_hold',
        }}
      />
    )

    // Legal hold is explicitly disclosed
    expect(screen.getByText(/Conservation légale active \(legal hold\)/)).toBeVisible()

    // Statutory retention notice names Invoice, CreditNote, Payment, LegalDocument / Dpa, purge_after, and L123-22
    expect(screen.getByText(/Code de commerce L123-22/)).toBeVisible()
    expect(
      screen.getByText(
        /`Invoice`, `CreditNote`, `Payment`.*`LegalDocument` \/ `Dpa`.*`purge_after`/
      )
    ).toBeVisible()

    const confirmButton = screen.getByRole('button', {
      name: 'Confirmer la suppression de l’espace',
    })
    expect(confirmButton).toBeDisabled()

    const slugInputs = screen.getAllByLabelText(
      'Saisissez « acme-sa » pour confirmer la suppression'
    )
    await user.type(slugInputs[0]!, 'wrong-slug')
    expect(confirmButton).toBeDisabled()

    await user.clear(slugInputs[0]!)
    await user.type(slugInputs[0]!, 'acme-sa')
    expect(confirmButton).toBeEnabled()

    await user.click(confirmButton)
    await waitFor(() =>
      expect(apiMocks.requestWorkspaceDeletion).toHaveBeenCalledWith(
        'org-1',
        {},
        expect.any(String)
      )
    )
    expect(
      await screen.findByText('Contenu purgé · Rétention légale comptable active')
    ).toBeVisible()
    expect(screen.getByText(/2036/)).toBeVisible()

    // Non-owner member sees owner-only restriction for workspace scope + full EN parity
    await act(async () => {
      await i18n.changeLanguage('en')
    })
    rerender(<WorkspacePrivacyPanel org="acme-sa" organisationId="org-1" role={memberRole} />)

    expect(
      screen.getByText(/Mandatory statutory accounting retention \(Code de commerce L123-22\)/)
    ).toBeVisible()
    expect(
      screen.getAllByText(/Only the current organisation owner \(`org_owner`\)/).length
    ).toBeGreaterThanOrEqual(2)
    expect(screen.queryByRole('button', { name: 'Confirm workspace deletion' })).toBeNull()
    expect(screen.getByRole('button', { name: 'Confirm my account deletion' })).toBeDisabled()
    expect(container.querySelectorAll('[style]')).toHaveLength(0)
  })

  it('revokes active telemetry consent and purges localStorage consent keys on GDPR Art. 17 workspace or account deletion', async () => {
    const user = userEvent.setup()
    vi.stubEnv('VITE_POSTHOG_KEY', 'public-project-key')
    vi.stubEnv('VITE_POSTHOG_HOST', 'https://eu.i.posthog.com')

    setTelemetryScope({ person: 'person-1', workspace: 'org-1', slug: 'acme-sa' })
    setTelemetryConsent(true)
    setTelemetryScope({ person: 'person-2', workspace: 'org-1', slug: 'acme-sa' })
    setTelemetryConsent(true)
    setTelemetryScope({ person: 'person-1', workspace: 'org-2', slug: 'beta-btp' })
    setTelemetryConsent(true)
    setTelemetryScope({ person: 'person-1', workspace: 'org-1', slug: 'acme-sa' })
    expect(hasTelemetryConsent()).toBe(true)

    const { unmount } = render(
      <WorkspacePrivacyPanel
        org="acme-sa"
        organisationId="org-1"
        personId="person-1"
        role={ownerRole}
      />
    )

    const toggle = screen.getByRole('switch', {
      name: 'Autoriser les diagnostics facultatifs pour cet espace',
    })
    expect(toggle).toBeChecked()

    const retireSecurity = vi.fn()
    const unregisterSecurity = registerSecuritySessionCleanup(retireSecurity)

    // Rejected deletion (HTTP 409) does not purge consent
    apiMocks.requestWorkspaceDeletion.mockRejectedValueOnce(
      new ApiProblem({
        type: 'https://kodera.io/problems/conflict',
        title: 'Last owner',
        status: 409,
      })
    )
    const slugInputs = screen.getAllByLabelText(
      'Saisissez « acme-sa » pour confirmer la suppression'
    )
    await user.type(slugInputs[0]!, 'acme-sa')
    await user.click(screen.getByRole('button', { name: 'Confirmer la suppression de l’espace' }))
    expect(await screen.findByText(/La suppression est bloquée/)).toBeVisible()
    expect(hasTelemetryConsent()).toBe(true)
    expect(localStorage.getItem('kodera.telemetry.consent.v1:["person-1","org-1"]')).toBe('yes')

    expect(retireSecurity).not.toHaveBeenCalled()

    // Accepted workspace deletion revokes active consent and purges all org-1 consent keys
    apiMocks.requestWorkspaceDeletion.mockResolvedValueOnce({
      id: '00000000-0000-7000-8000-000000000030',
      scope: 'workspace',
      kind: 'deletion',
      status: 'queued',
      requestedAt: '2026-11-13T12:10:00Z',
      updatedAt: '2026-11-13T12:10:00Z',
      expiresAt: null,
      purgeAfter: null,
      failureCode: null,
    })
    await user.click(screen.getByRole('button', { name: 'Confirmer la suppression de l’espace' }))
    await waitFor(() => expect(hasTelemetryConsent()).toBe(false))
    expect(retireSecurity).toHaveBeenCalledTimes(1)
    expect(toggle).not.toBeChecked()
    expect(localStorage.getItem('kodera.telemetry.consent.v1:["person-1","org-1"]')).toBeNull()
    expect(localStorage.getItem('kodera.telemetry.consent.v1:["person-2","org-1"]')).toBeNull()
    expect(localStorage.getItem('kodera.telemetry.consent.v1:["person-1","org-2"]')).toBe('yes')

    unmount()

    // Accepted account deletion purges all workspaces for person-1 while preserving person-2
    setTelemetryScope({ person: 'person-1', workspace: 'org-1', slug: 'acme-sa' })
    setTelemetryConsent(true)
    setTelemetryScope({ person: 'person-2', workspace: 'org-2', slug: 'beta-btp' })
    setTelemetryConsent(true)
    setTelemetryScope({ person: 'person-1', workspace: 'org-1', slug: 'acme-sa' })
    expect(hasTelemetryConsent()).toBe(true)

    apiMocks.requestAccountDeletion.mockResolvedValueOnce({
      id: '00000000-0000-7000-8000-000000000031',
      scope: 'account',
      kind: 'deletion',
      status: 'queued',
      requestedAt: '2026-11-13T12:15:00Z',
      updatedAt: '2026-11-13T12:15:00Z',
      expiresAt: null,
      purgeAfter: null,
      failureCode: null,
    })

    render(
      <WorkspacePrivacyPanel
        org="acme-sa"
        organisationId="org-1"
        personId="person-1"
        role={memberRole}
      />
    )

    await user.type(
      screen.getByLabelText('Saisissez « acme-sa » pour confirmer la suppression'),
      'acme-sa'
    )
    await user.click(screen.getByRole('button', { name: 'Confirmer la suppression de mon compte' }))
    await waitFor(() => expect(hasTelemetryConsent()).toBe(false))
    expect(retireSecurity).toHaveBeenCalledTimes(2)
    unregisterSecurity()
    expect(localStorage.getItem('kodera.telemetry.consent.v1:["person-1","org-1"]')).toBeNull()
    expect(localStorage.getItem('kodera.telemetry.consent.v1:["person-1","org-2"]')).toBeNull()
    expect(localStorage.getItem('kodera.telemetry.consent.v1:["person-2","org-2"]')).toBe('yes')
  })
})

it.each(['fr', 'en'])('gives a direct GDPR contact for held requests in %s', async (locale) => {
  await i18n.changeLanguage(locale)
  apiMocks.requestAccountExport.mockRejectedValueOnce(
    new ApiProblem({
      type: 'https://kodera.io/problems/service-unavailable',
      title: 'Service unavailable',
      status: 503,
      requestId: 'privacy-hold-test',
    })
  )
  const user = userEvent.setup()
  render(
    <WorkspacePrivacyPanel
      organisationId="00000000-0000-7000-8000-000000000001"
      org="example"
      role={memberRole}
    />
  )
  await user.click(
    screen.getByRole('button', {
      name: locale === 'fr' ? 'Préparer mon export personnel' : 'Request my account export',
    })
  )
  expect(await screen.findByText(/support@kodera.io/)).toHaveTextContent(
    locale === 'fr' ? /actuellement suspendues/ : /currently on hold/
  )
})

it('hides community workspace deletion even from its owner', () => {
  render(<WorkspacePrivacyPanel org="community" organisationId="org-community" role={ownerRole} />)
  expect(
    screen.queryByRole('button', { name: 'Supprimer définitivement l’espace' })
  ).not.toBeInTheDocument()
  expect(screen.queryByLabelText(/slug/i)).not.toBeInTheDocument()
})

it('reuses a deletion key after a lost response and resets it when the reason changes', async () => {
  const user = userEvent.setup()
  apiMocks.requestWorkspaceDeletion.mockRejectedValue(new TypeError('Network failure'))
  render(<WorkspacePrivacyPanel org="acme-sa" organisationId="org-1" role={ownerRole} />)
  const slug = screen.getAllByLabelText('Saisissez « acme-sa » pour confirmer la suppression')[0]!
  await user.type(slug, 'acme-sa')
  const submit = screen.getByRole('button', { name: 'Confirmer la suppression de l’espace' })
  await user.click(submit)
  await waitFor(() => expect(apiMocks.requestWorkspaceDeletion).toHaveBeenCalledTimes(1))
  await user.click(submit)
  await waitFor(() => expect(apiMocks.requestWorkspaceDeletion).toHaveBeenCalledTimes(2))
  const firstKey = apiMocks.requestWorkspaceDeletion.mock.calls[0]![2]
  expect(apiMocks.requestWorkspaceDeletion.mock.calls[1]![2]).toBe(firstKey)
  const reason = screen.getAllByRole('textbox').find((input) => input.tagName === 'TEXTAREA')
  // The optional reason is a text input in the shared TextField.
  const inputs = screen.getAllByRole('textbox')
  const reasonInput = reason ?? inputs[1]!
  await user.type(reasonInput, 'Changed reason')
  await user.click(submit)
  await waitFor(() => expect(apiMocks.requestWorkspaceDeletion).toHaveBeenCalledTimes(3))
  expect(apiMocks.requestWorkspaceDeletion.mock.calls[2]![2]).not.toBe(firstKey)
})

it('shows the ownership message only for a last-owner-protected problem', async () => {
  const user = userEvent.setup()
  apiMocks.requestWorkspaceDeletion.mockRejectedValueOnce(
    new ApiProblem({
      type: 'https://kodera.io/problems/conflict',
      title: 'Commercial hold',
      status: 409,
    })
  )
  render(<WorkspacePrivacyPanel org="acme-sa" organisationId="org-1" role={ownerRole} />)
  await user.type(
    screen.getAllByLabelText('Saisissez « acme-sa » pour confirmer la suppression')[0]!,
    'acme-sa'
  )
  await user.click(screen.getByRole('button', { name: 'Confirmer la suppression de l’espace' }))
  expect(await screen.findByText(/facture impayée/)).toBeVisible()
  expect(screen.queryByText(/transférez la propriété/)).not.toBeInTheDocument()
})

it.each([409, 422, 503, 408, 429])(
  'uses the expected deletion retry key after HTTP %s',
  async (status) => {
    const user = userEvent.setup()
    apiMocks.requestWorkspaceDeletion.mockRejectedValue(
      new ApiProblem({
        type: `https://kodera.io/problems/${status === 409 ? 'conflict' : 'service-unavailable'}`,
        title: 'Synthetic refusal',
        status,
      })
    )
    render(<WorkspacePrivacyPanel org="acme-sa" organisationId="org-1" role={ownerRole} />)
    await user.type(
      screen.getAllByLabelText('Saisissez « acme-sa » pour confirmer la suppression')[0]!,
      'acme-sa'
    )
    const submit = screen.getByRole('button', { name: 'Confirmer la suppression de l’espace' })
    await user.click(submit)
    await waitFor(() => expect(apiMocks.requestWorkspaceDeletion).toHaveBeenCalledTimes(1))
    await user.click(submit)
    await waitFor(() => expect(apiMocks.requestWorkspaceDeletion).toHaveBeenCalledTimes(2))
    const first = apiMocks.requestWorkspaceDeletion.mock.calls[0]![2]
    const second = apiMocks.requestWorkspaceDeletion.mock.calls[1]![2]
    if (status === 409 || status === 422) expect(second).not.toBe(first)
    else expect(second).toBe(first)
  }
)

it('discovers a queued deletion on a fresh panel mount after reload', async () => {
  const organisationId = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc'
  const requestId = '33333333-3333-4333-8333-333333333333'
  localStorage.setItem(`kodera.workspace-deletion.v1.${organisationId}`, requestId)
  apiMocks.getWorkspaceDeletion.mockResolvedValue({
    id: requestId,
    scope: 'workspace',
    kind: 'deletion',
    status: 'running',
    requestedAt: '2026-11-13T12:00:00Z',
    updatedAt: '2026-11-14T12:00:00Z',
    expiresAt: null,
    purgeAfter: null,
    failureCode: null,
  })
  render(<WorkspacePrivacyPanel org="acme-sa" organisationId={organisationId} role={ownerRole} />)
  await waitFor(() =>
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledWith(organisationId, requestId)
  )
})

it('checks another persisted deletion after one request fails', async () => {
  const organisationId = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc'
  const first = '33333333-3333-4333-8333-333333333333'
  const second = '44444444-4444-4444-8444-444444444444'
  localStorage.setItem(
    'kodera.workspace-deletion.v1.' + organisationId,
    JSON.stringify([second, first])
  )
  apiMocks.getWorkspaceDeletion.mockImplementation(async (_org, id) => ({
    id,
    scope: 'workspace',
    kind: 'deletion',
    status: id === second ? 'failed' : 'running',
    requestedAt: '2026-11-13T12:00:00Z',
    updatedAt: '2026-11-13T12:00:00Z',
    expiresAt: null,
    purgeAfter: null,
    failureCode: null,
  }))
  const { unmount } = render(
    <WorkspacePrivacyPanel org="example" organisationId={organisationId} role={ownerRole} />
  )
  await waitFor(() =>
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledWith(organisationId, first)
  )
  expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledWith(organisationId, second)
  unmount()
})

it('polls two delayed queued requests once per minute without a render feedback loop', async () => {
  vi.useFakeTimers()
  const organisationId = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc'
  const first = '33333333-3333-4333-8333-333333333333'
  const second = '44444444-4444-4444-8444-444444444444'
  for (const id of [first, second])
    localStorage.setItem(`kodera:workspace-deletion:${organisationId}:${id}`, '1')
  apiMocks.getWorkspaceDeletion.mockImplementation(async (_org, id) => {
    await new Promise((resolve) => setTimeout(resolve, 10))
    return {
      id,
      scope: 'workspace',
      kind: 'deletion',
      status: 'queued',
      requestedAt: '2026-11-13T12:00:00Z',
      updatedAt: '2026-11-13T12:00:00Z',
      expiresAt: null,
      purgeAfter: null,
      failureCode: null,
    }
  })
  const { unmount } = render(
    <WorkspacePrivacyPanel org="example" organisationId={organisationId} role={ownerRole} />
  )
  try {
    await act(async () => {
      await vi.advanceTimersByTimeAsync(350)
    })
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(2)
    await act(async () => {
      await vi.advanceTimersByTimeAsync(59_649)
    })
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(2)
    await act(async () => {
      await vi.advanceTimersByTimeAsync(30)
    })
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(4)
  } finally {
    unmount()
    vi.useRealTimers()
  }
})

it('polls a submitted request every minute when storage refuses tracking', async () => {
  const organisationId = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc'
  const requestId = '33333333-3333-4333-8333-333333333333'
  const deletion = {
    id: requestId,
    scope: 'workspace',
    kind: 'deletion',
    status: 'queued',
    requestedAt: '2026-11-13T12:00:00Z',
    updatedAt: '2026-11-13T12:00:00Z',
    expiresAt: null,
    purgeAfter: null,
    failureCode: null,
  } as const
  vi.useFakeTimers()
  apiMocks.requestWorkspaceDeletion.mockImplementation(async () => {
    trackWorkspaceDeletion(organisationId, deletion)
    return deletion
  })
  apiMocks.getWorkspaceDeletion.mockResolvedValue(deletion)
  const refusal = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Storage quota reached', 'QuotaExceededError')
  })
  const { unmount } = render(
    <WorkspacePrivacyPanel org="acme-sa" organisationId={organisationId} role={ownerRole} />
  )
  try {
    fireEvent.change(
      screen.getAllByLabelText('Saisissez « acme-sa » pour confirmer la suppression')[0]!,
      { target: { value: 'acme-sa' } }
    )
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: 'Confirmer la suppression de l’espace' }))
    })
    expect(screen.getByText('En file d’attente')).toBeVisible()
    expect(refusal).toHaveBeenCalled()
    expect(pendingWorkspaceDeletions()).toEqual([])
    expect(apiMocks.getWorkspaceDeletion).not.toHaveBeenCalled()
    await act(async () => {
      await vi.advanceTimersByTimeAsync(120_000)
    })
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(2)
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenLastCalledWith(organisationId, requestId)
  } finally {
    unmount()
    vi.useRealTimers()
    refusal.mockRestore()
  }
})

it('keeps polling after running removes its tracker until completed, then stops', async () => {
  vi.useFakeTimers()
  const organisationId = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc'
  const requestId = '33333333-3333-4333-8333-333333333333'
  const key = `kodera:workspace-deletion:${organisationId}:${requestId}`
  localStorage.setItem(key, '1')
  const deletion = {
    id: requestId,
    scope: 'workspace',
    kind: 'deletion',
    status: 'running',
    requestedAt: '2026-11-13T12:00:00Z',
    updatedAt: '2026-11-13T12:00:00Z',
    expiresAt: null,
    purgeAfter: null,
    failureCode: null,
  }
  apiMocks.getWorkspaceDeletion
    .mockImplementationOnce(async () => {
      // The API removes trackers after confirmed cutoff and successful local cleanup.
      localStorage.removeItem(key)
      return deletion
    })
    .mockResolvedValueOnce({ ...deletion, status: 'completed' })
  const { unmount } = render(
    <WorkspacePrivacyPanel org="acme-sa" organisationId={organisationId} role={ownerRole} />
  )
  try {
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(1)
    expect(pendingWorkspaceDeletions()).toEqual([])
    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000)
    })
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(2)
    expect(screen.getByText('Effacement terminé')).toBeVisible()
    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000)
    })
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(2)
  } finally {
    unmount()
    vi.useRealTimers()
  }
})

it('resets the active request when switching organisations', async () => {
  vi.useFakeTimers()
  const organisationId = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc'
  const other = '22222222-2222-4222-8222-222222222222'
  const requestId = '33333333-3333-4333-8333-333333333333'
  localStorage.setItem(`kodera:workspace-deletion:${organisationId}:${requestId}`, '1')
  apiMocks.getWorkspaceDeletion.mockImplementation(async () => {
    localStorage.clear()
    return {
      id: requestId,
      scope: 'workspace',
      kind: 'deletion',
      status: 'running',
      requestedAt: '2026-11-13T12:00:00Z',
      updatedAt: '2026-11-13T12:00:00Z',
      expiresAt: null,
      purgeAfter: null,
      failureCode: null,
    }
  })
  const { unmount, rerender } = render(
    <WorkspacePrivacyPanel org="acme-sa" organisationId={organisationId} role={ownerRole} />
  )
  try {
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(1)
    rerender(<WorkspacePrivacyPanel org="other" organisationId={other} role={ownerRole} />)
    await act(async () => {
      await vi.advanceTimersByTimeAsync(120_000)
    })
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(1)
  } finally {
    unmount()
    vi.useRealTimers()
  }
})

it('preserves a quota-refused submission when an older in-flight poll resolves', async () => {
  const organisationId = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc'
  const oldId = '22222222-2222-4222-8222-222222222222'
  const newId = '33333333-3333-4333-8333-333333333333'
  const deletion = {
    id: newId,
    scope: 'workspace',
    kind: 'deletion',
    status: 'queued',
    requestedAt: '2026-11-13T12:00:00Z',
    updatedAt: '2026-11-13T12:00:00Z',
    expiresAt: null,
    purgeAfter: null,
    failureCode: null,
  } as const
  trackWorkspaceDeletion(organisationId, { ...deletion, id: oldId })
  let finishOld!: (value: unknown) => void
  apiMocks.getWorkspaceDeletion
    .mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          finishOld = resolve
        })
    )
    .mockResolvedValue(deletion)
  apiMocks.requestWorkspaceDeletion.mockImplementation(async () => {
    trackWorkspaceDeletion(organisationId, deletion)
    return deletion
  })
  const refusal = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Storage quota reached', 'QuotaExceededError')
  })
  vi.useFakeTimers()
  const { unmount } = render(
    <WorkspacePrivacyPanel org="acme-sa" organisationId={organisationId} role={ownerRole} />
  )
  try {
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledWith(organisationId, oldId)
    fireEvent.change(
      screen.getAllByLabelText('Saisissez « acme-sa » pour confirmer la suppression')[0]!,
      { target: { value: 'acme-sa' } }
    )
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: 'Confirmer la suppression de l’espace' }))
    })
    // Mimic the API's completed cleanup before releasing its older response.
    localStorage.removeItem(`kodera:workspace-deletion:${organisationId}:${oldId}`)
    await act(async () => {
      finishOld({ ...deletion, id: oldId, status: 'cancelled' })
    })
    expect(screen.getByText('En file d’attente')).toBeVisible()
    expect(refusal).toHaveBeenCalled()
    await act(async () => {
      await vi.advanceTimersByTimeAsync(120_000)
    })
    expect(apiMocks.getWorkspaceDeletion.mock.calls.slice(1)).toEqual([
      [organisationId, newId],
      [organisationId, newId],
    ])
    apiMocks.getWorkspaceDeletion.mockResolvedValue({ ...deletion, status: 'completed' })
    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000)
    })
    expect(screen.getByText('Effacement terminé')).toBeVisible()
    const count = apiMocks.getWorkspaceDeletion.mock.calls.length
    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000)
    })
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(count)
  } finally {
    unmount()
    vi.useRealTimers()
    refusal.mockRestore()
  }
})

it('retries a memory-only deletion after its lookup fails beside an older cancellation', async () => {
  const organisationId = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc'
  const oldId = '22222222-2222-4222-8222-222222222222'
  const newId = '33333333-3333-4333-8333-333333333333'
  const deletion = {
    id: newId,
    scope: 'workspace',
    kind: 'deletion',
    status: 'queued',
    requestedAt: '2026-11-13T12:00:00Z',
    updatedAt: '2026-11-13T12:00:00Z',
    expiresAt: null,
    purgeAfter: null,
    failureCode: null,
  } as const
  trackWorkspaceDeletion(organisationId, { ...deletion, id: oldId })
  apiMocks.getWorkspaceDeletion.mockResolvedValue({ ...deletion, id: oldId })
  apiMocks.requestWorkspaceDeletion.mockImplementation(async () => {
    trackWorkspaceDeletion(organisationId, deletion)
    return deletion
  })
  const refusal = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('Storage quota reached', 'QuotaExceededError')
  })
  vi.useFakeTimers()
  const { unmount } = render(
    <WorkspacePrivacyPanel org="acme-sa" organisationId={organisationId} role={ownerRole} />
  )
  try {
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    fireEvent.change(
      screen.getAllByLabelText('Saisissez « acme-sa » pour confirmer la suppression')[0]!,
      { target: { value: 'acme-sa' } }
    )
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: 'Confirmer la suppression de l’espace' }))
    })
    apiMocks.getWorkspaceDeletion.mockImplementation(async (_org, id) => {
      if (id === oldId) return { ...deletion, id: oldId, status: 'cancelled' }
      throw new Error('Transient lookup failure')
    })
    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000)
    })
    const count = apiMocks.getWorkspaceDeletion.mock.calls.length
    localStorage.removeItem(`kodera:workspace-deletion:${organisationId}:${oldId}`)
    apiMocks.getWorkspaceDeletion.mockResolvedValue({ ...deletion, status: 'completed' })
    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000)
    })
    expect(apiMocks.getWorkspaceDeletion.mock.calls.slice(count)).toEqual([[organisationId, newId]])
    expect(screen.getByText('Effacement terminé')).toBeVisible()
    const completedCount = apiMocks.getWorkspaceDeletion.mock.calls.length
    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000)
    })
    expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(completedCount)
  } finally {
    unmount()
    vi.useRealTimers()
    refusal.mockRestore()
  }
})

it.each(['failed', 'cancelled'])(
  'adopts another tab’s running cutoff request when the in-memory request becomes %s',
  async (terminalStatus) => {
    vi.useFakeTimers()
    const organisationId = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc'
    const oldId = '22222222-2222-4222-8222-222222222222'
    const cutoffId = '33333333-3333-4333-8333-333333333333'
    const deletion = {
      id: oldId,
      scope: 'workspace',
      kind: 'deletion',
      status: 'queued',
      requestedAt: '2026-11-13T12:00:00Z',
      updatedAt: '2026-11-13T12:00:00Z',
      expiresAt: null,
      purgeAfter: null,
      failureCode: null,
    } as const
    apiMocks.getWorkspaceDeletion.mockResolvedValueOnce(deletion)
    const { unmount } = render(
      <WorkspacePrivacyPanel
        org="acme-sa"
        organisationId={organisationId}
        role={ownerRole}
        initialWorkspaceDeletion={deletion}
      />
    )
    try {
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      // A is tracked in memory and storage; another tab subsequently persists B.
      trackWorkspaceDeletion(organisationId, { ...deletion, id: cutoffId })
      apiMocks.getWorkspaceDeletion.mockImplementation(async (_org, id) => {
        if (id === oldId) {
          localStorage.removeItem(`kodera:workspace-deletion:${organisationId}:${oldId}`)
          return { ...deletion, status: terminalStatus }
        }
        localStorage.clear() // The API's successful cutoff cleanup drops B's tracker too.
        return { ...deletion, id: cutoffId, status: 'running' }
      })
      await act(async () => {
        await vi.advanceTimersByTimeAsync(60_000)
      })
      expect(apiMocks.getWorkspaceDeletion.mock.calls.slice(1)).toEqual([
        [organisationId, oldId],
        [organisationId, cutoffId],
      ])
      expect(pendingWorkspaceDeletions()).toEqual([])
      const count = apiMocks.getWorkspaceDeletion.mock.calls.length
      await act(async () => {
        await vi.advanceTimersByTimeAsync(60_000)
      })
      expect(apiMocks.getWorkspaceDeletion.mock.calls.slice(count)).toEqual([
        [organisationId, cutoffId],
      ])
      apiMocks.getWorkspaceDeletion.mockResolvedValue({
        ...deletion,
        id: cutoffId,
        status: 'completed',
      })
      await act(async () => {
        await vi.advanceTimersByTimeAsync(60_000)
      })
      expect(screen.getByText('Effacement terminé')).toBeVisible()
      const completedCount = apiMocks.getWorkspaceDeletion.mock.calls.length
      await act(async () => {
        await vi.advanceTimersByTimeAsync(60_000)
      })
      expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(completedCount)
    } finally {
      unmount()
      vi.useRealTimers()
    }
  }
)

it.each(['running', 'retention_pending', 'completed'] as const)(
  'adopts a background focus recovery at %s before tracker cleanup and ignores a stale panel poll',
  async (status) => {
    vi.useFakeTimers()
    const organisationId = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc'
    const oldId = '22222222-2222-4222-8222-222222222222'
    const cutoffId = '33333333-3333-4333-8333-333333333333'
    const deletion = {
      id: oldId,
      scope: 'workspace',
      kind: 'deletion',
      status: 'queued',
      requestedAt: '2026-11-13T12:00:00Z',
      updatedAt: '2026-11-13T12:00:00Z',
      expiresAt: null,
      purgeAfter: null,
      failureCode: null,
    } as const
    let finishOldPoll!: (value: unknown) => void
    apiMocks.getWorkspaceDeletion.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          finishOldPoll = resolve
        })
    )
    const { unmount } = render(
      <WorkspacePrivacyPanel
        org="acme-sa"
        organisationId={organisationId}
        role={ownerRole}
        initialWorkspaceDeletion={deletion}
      />
    )
    let canRecover = false
    const stopRecovery = startWorkspaceDeletionRecovery(() => canRecover)
    try {
      trackWorkspaceDeletion(organisationId, { ...deletion, id: cutoffId })
      recoveryMocks.get.mockImplementation(async (_path, options) => ({
        data:
          options.params.path.request_id === oldId
            ? { ...deletion, status: 'failed' }
            : { ...deletion, id: cutoffId, status },
      }))
      canRecover = true
      await act(async () => {
        window.dispatchEvent(new Event('focus'))
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(recoveryMocks.get).toHaveBeenCalledTimes(2)
      expect(pendingWorkspaceDeletions()).toEqual([])
      await act(async () => {
        finishOldPoll({ ...deletion, status: 'failed' })
      })
      const expected =
        status === 'running'
          ? 'Purge en cours'
          : status === 'retention_pending'
            ? 'Contenu purgé · Rétention légale comptable active'
            : 'Effacement terminé'
      expect(screen.getByText(expected)).toBeVisible()
      const count = apiMocks.getWorkspaceDeletion.mock.calls.length
      apiMocks.getWorkspaceDeletion.mockResolvedValue({
        ...deletion,
        id: cutoffId,
        status: 'completed',
      })
      await act(async () => {
        await vi.advanceTimersByTimeAsync(60_000)
      })
      expect(apiMocks.getWorkspaceDeletion.mock.calls.slice(count)).toEqual(
        status === 'completed' ? [] : [[organisationId, cutoffId]]
      )
      expect(screen.getByText('Effacement terminé')).toBeVisible()
      const completedCount = apiMocks.getWorkspaceDeletion.mock.calls.length
      await act(async () => {
        await vi.advanceTimersByTimeAsync(60_000)
      })
      expect(apiMocks.getWorkspaceDeletion).toHaveBeenCalledTimes(completedCount)
    } finally {
      stopRecovery()
      unmount()
      vi.useRealTimers()
    }
  }
)

it('ignores a slower manual refresh after a cutoff request is published in-tab or via BroadcastChannel', async () => {
  vi.useFakeTimers()
  const organisationId = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
  const oldId = '22222222-2222-4222-8222-222222222222'
  const cutoffId = '33333333-3333-4333-8333-333333333333'
  const deletion = {
    id: oldId,
    scope: 'workspace',
    kind: 'deletion',
    status: 'queued',
    requestedAt: '2026-11-13T12:00:00Z',
    updatedAt: '2026-11-13T12:00:00Z',
    expiresAt: null,
    purgeAfter: null,
    failureCode: null,
  } as const
  let finishManual!: (value: unknown) => void
  apiMocks.getWorkspaceDeletion
    .mockResolvedValueOnce(deletion)
    .mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          finishManual = resolve
        })
    )
    .mockResolvedValue({ ...deletion, id: cutoffId, status: 'completed' })

  const { unmount } = render(
    <WorkspacePrivacyPanel
      org="acme-sa"
      organisationId={organisationId}
      role={ownerRole}
      initialWorkspaceDeletion={deletion}
    />
  )
  const sender =
    typeof BroadcastChannel !== 'undefined'
      ? new BroadcastChannel('kodera:workspace-deletion')
      : null
  try {
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: 'Actualiser l’état' }))
    })
    if (sender) {
      await act(async () => {
        sender.postMessage({
          organisationId,
          deletion: {
            ...deletion,
            id: cutoffId,
            status: 'running',
          },
        })
        await vi.advanceTimersByTimeAsync(0)
      })
    }
    await act(async () => {
      finishManual({ ...deletion, status: 'failed' })
    })
    if (sender) {
      expect(screen.getByText('Purge en cours')).toBeVisible()
      await act(async () => {
        await vi.advanceTimersByTimeAsync(60_000)
      })
      expect(screen.getByText('Effacement terminé')).toBeVisible()
      // Out-of-order older running event for the same request cannot regress completed state.
      await act(async () => {
        sender.postMessage({
          organisationId,
          deletion: {
            ...deletion,
            id: cutoffId,
            status: 'running',
            updatedAt: '2026-11-13T11:59:00Z',
          },
        })
        await vi.advanceTimersByTimeAsync(60_000)
      })
      expect(screen.getByText('Effacement terminé')).toBeVisible()
      // Stale manual/poll GET returning an older running or queued status cannot regress either.
      apiMocks.getWorkspaceDeletion.mockResolvedValueOnce({
        ...deletion,
        id: cutoffId,
        status: 'queued',
        updatedAt: '2026-11-13T11:58:00Z',
      })
      await act(async () => {
        await vi.advanceTimersByTimeAsync(60_000)
      })
      expect(screen.getByText('Effacement terminé')).toBeVisible()
    }
  } finally {
    sender?.close()
    unmount()
    vi.useRealTimers()
  }
})

it('rejects stale poll and delayed create responses when a newer request status was already observed', async () => {
  const organisationId = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
  const reqId = '77777777-7777-4777-8777-777777777777'
  const baseDeletion = {
    id: reqId,
    scope: 'workspace',
    kind: 'deletion',
    status: 'retention_pending',
    requestedAt: '2026-11-13T12:00:00Z',
    updatedAt: '2026-11-13T12:05:00Z',
    expiresAt: null,
    purgeAfter: null,
    failureCode: null,
  } as const
  apiMocks.getWorkspaceDeletion.mockResolvedValueOnce({
    ...baseDeletion,
    status: 'running',
    updatedAt: '2026-11-13T12:01:00Z',
  })
  const view = render(
    <WorkspacePrivacyPanel
      org="acme-sa"
      organisationId={organisationId}
      role={ownerRole}
      initialWorkspaceDeletion={baseDeletion}
    />
  )
  await act(async () => {
    await Promise.resolve()
  })
  expect(screen.getByText('Contenu purgé · Rétention légale comptable active')).toBeVisible()
  view.unmount()

  // Delayed POST create returning queued after BroadcastChannel already published completed.
  const sender =
    typeof BroadcastChannel !== 'undefined'
      ? new BroadcastChannel('kodera:workspace-deletion')
      : null
  const secondView = render(
    <WorkspacePrivacyPanel org="acme-sa" organisationId={organisationId} role={ownerRole} />
  )
  try {
    let resolveCreate!: (value: unknown) => void
    apiMocks.requestWorkspaceDeletion.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          resolveCreate = resolve
        })
    )
    const slugInputs = screen.getAllByLabelText(/acme-sa/i)
    fireEvent.change(slugInputs[0]!, { target: { value: 'acme-sa' } })
    const submitButtons = secondView.container.querySelectorAll('button[type="submit"]')
    fireEvent.click(submitButtons[0]!)
    if (sender) {
      await act(async () => {
        sender.postMessage({
          organisationId,
          deletion: {
            ...baseDeletion,
            status: 'completed',
            updatedAt: '2026-11-13T12:10:00Z',
          },
        })
        await new Promise((resolve) => setTimeout(resolve, 20))
      })
    }
    await act(async () => {
      resolveCreate({
        ...baseDeletion,
        id: '88888888-8888-4888-8888-888888888888',
        status: 'queued',
        updatedAt: '2026-11-13T12:00:00Z',
      })
      await Promise.resolve()
    })
    if (sender) {
      expect(screen.getByText('Effacement terminé')).toBeVisible()
      expect(pendingWorkspaceDeletions()).toEqual([])
    }
  } finally {
    sender?.close()
    secondView.unmount()
  }
})
