import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import i18n from '../../../i18n'
import { http, HttpResponse } from 'msw'
import { server } from '../../../mocks/server'
import { setTokenProvider } from '../../../api/client'
import { EnterpriseGovernancePanel } from './EnterpriseGovernancePanel'
import { QueryClientProvider } from '@tanstack/react-query'
import { renderPanel } from './test-support'

const base = 'http://localhost:8000/api/v1/ee'
const org = 'sample-workspace'
beforeAll(() => server.listen({ onUnhandledFrame: 'error' }))
afterEach(() => {
  server.resetHandlers()
  setTokenProvider(() => undefined)
  vi.unstubAllEnvs()
})
afterAll(() => server.close())

let requests: { method: string; path: string; body: Record<string, unknown> }[]
beforeEach(async () => {
  vi.stubEnv('VITE_CORE_API_URL', 'http://localhost:8000/api/v1')
  vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:test-export')
  vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => undefined)
  requests = []
  await i18n.changeLanguage('en')
  setTokenProvider(() => 'synthetic-session-token')
  const providers: Record<string, unknown>[] = []
  const tokenRecords = [
    {
      token_id: 'token-one',
      description: 'Directory',
      scopes: ['scim:read'],
      revoked_at: null as string | null,
      expires_at: null,
    },
    {
      token_id: 'token-revoked',
      description: 'Old directory',
      scopes: ['scim:read'],
      revoked_at: '2026-01-01T00:00:00Z' as string | null,
      expires_at: null,
    },
  ]
  server.use(
    http.all(`${base}/*`, async ({ request }) => {
      expect(request.headers.get('Authorization')).toBe('Bearer synthetic-session-token')
      const path = new URL(request.url).pathname
      const body =
        request.method === 'POST' ? ((await request.json()) as Record<string, unknown>) : {}
      requests.push({ method: request.method, path, body })
      if (path.endsWith('/status')) return HttpResponse.json({ enterprise_enabled: true })
      if (path.endsWith('/domain-challenges'))
        return HttpResponse.json({
          domain: 'partner.example',
          dns_record_name: '_kodera-challenge.partner.example',
          txt_value: 'test-challenge',
          verified: request.method === 'POST',
        })
      if (path.endsWith('/providers')) {
        if (request.method === 'POST') {
          providers.push(body)
          return HttpResponse.json(body, { status: 201 })
        }
        return HttpResponse.json({ providers })
      }
      if (path.endsWith('/Tokens')) {
        if (request.method === 'GET') return HttpResponse.json({ tokens: tokenRecords })
        const record = {
          token_id: `token-issued-${tokenRecords.length}`,
          description: String(body['description']),
          scopes: body['scopes'] as string[],
          revoked_at: null,
          expires_at: null,
        }
        tokenRecords.push(record)
        return HttpResponse.json({ ...record, token: 'one-time-synthetic-token' }, { status: 201 })
      }
      if (request.method === 'DELETE') {
        const record = tokenRecords.find((t) => path.endsWith(`/Tokens/${t.token_id}`))
        if (record) record.revoked_at = '2026-01-02T00:00:00Z'
        return new HttpResponse(null, { status: 204 })
      }
      if (path.endsWith('/verify')) return HttpResponse.json({ verified: true })
      if (path.endsWith('/audit-exports'))
        return HttpResponse.json({
          bundle_id: 'bundle-one',
          payload: '{"seq":1}\n',
          manifest: { tenant_slug: org, signature: 'synthetic' },
        })
      return new HttpResponse(null, { status: 404 })
    })
  )
})

async function open(role = 'org_owner') {
  renderPanel(<EnterpriseGovernancePanel org={org} role={role} />)
  await screen.findByRole('tab', { name: 'SAML 2.0 SSO' })
  return userEvent.setup()
}

describe('enterprise governance', () => {
  it.each([403, 200])(
    'shows Community Edition when enterprise is unavailable (%s)',
    async (status) => {
      server.use(
        http.get(`${base}/status`, () =>
          HttpResponse.json(
            status === 403
              ? { code: 'enterprise_edition_required' }
              : { enterprise_enabled: false },
            { status }
          )
        )
      )
      renderPanel(<EnterpriseGovernancePanel org={org} {...{ role: 'org_owner' }} />)
      expect(await screen.findByText('Community Edition')).toBeVisible()
      expect(screen.getByText(/KODERA_EDITION=enterprise/)).toBeVisible()
      expect(screen.queryByRole('tab')).not.toBeInTheDocument()
    }
  )

  it('issues and verifies DNS challenges and registers an IdP', async () => {
    const user = await open()
    await user.type(screen.getByLabelText('Domain'), 'partner.example')
    await user.click(screen.getByRole('button', { name: 'Issue DNS challenge' }))
    expect(await screen.findByText('_kodera-challenge.partner.example')).toBeVisible()
    await user.click(screen.getByRole('button', { name: 'Verify domain' }))
    expect(await screen.findByText('Domain verified')).toBeVisible()
    await user.type(screen.getByLabelText('Provider ID'), 'partner')
    await user.type(screen.getByLabelText('Entity ID'), 'https://identity.partner.example/entity')
    await user.type(screen.getByLabelText('SSO URL'), 'https://identity.partner.example/sso')
    await user.type(screen.getByLabelText('Signing certificate (PEM)'), 'synthetic-certificate')
    await user.type(screen.getByLabelText('Verified domains (comma separated)'), 'partner.example')
    await user.click(screen.getByRole('button', { name: 'Register provider' }))
    await waitFor(() =>
      expect(
        requests.some(
          (r) =>
            r.method === 'POST' &&
            r.path.endsWith('/providers') &&
            (r.body['verified_domains'] as string[])[0] === 'partner.example'
        )
      ).toBe(true)
    )
    expect(await screen.findByText('Identity provider registered')).toBeVisible()
    expect(await screen.findByText('partner', { selector: 'strong' })).toBeVisible()
    expect(screen.getByText(`${base}/sso/saml/${org}/metadata`)).toBeVisible()
  })

  it('issues scoped tokens once and revokes existing tokens', async () => {
    const user = await open()
    await user.click(screen.getByRole('tab', { name: 'SCIM 2.0' }))
    await user.type(screen.getByLabelText('Description'), 'New directory')
    await user.click(screen.getByLabelText('scim:users:read'))
    await user.click(screen.getByRole('button', { name: 'Issue token' }))
    expect(await screen.findByText('one-time-synthetic-token')).toBeVisible()
    expect(
      requests.find((r) => r.method === 'POST' && r.path.endsWith('/Tokens'))?.body
    ).toMatchObject({
      description: 'New directory',
      expires_in_days: 30,
      scopes: ['scim:users:read'],
    })
    expect(screen.getByText('Old directory')).toBeVisible()
    expect(screen.queryByRole('button', { name: 'Revoke Old directory' })).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Dismiss token' }))
    expect(screen.queryByText('one-time-synthetic-token')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Issue token' }))
    await screen.findByText('one-time-synthetic-token')
    await user.click(screen.getByRole('button', { name: 'Revoke Directory' }))
    await waitFor(() =>
      expect(
        requests.some((r) => r.method === 'DELETE' && r.path.endsWith('/Tokens/token-one'))
      ).toBe(true)
    )
    expect(screen.queryByText('one-time-synthetic-token')).not.toBeInTheDocument()
  })

  it.each(['org_owner', 'org_admin'])(
    'exports and verifies a signed bundle with role guard for %s',
    async (role) => {
      const user = await open(role)
      await user.click(screen.getByRole('tab', { name: 'SIEM Audit Export' }))
      const redact = screen.getByRole('switch', { name: 'Redact personal data' })
      if (role === 'org_admin') expect(redact).toBeDisabled()
      else {
        expect(redact).toBeEnabled()
        await user.click(redact)
      }
      await user.click(screen.getByRole('button', { name: 'Generate signed bundle' }))
      expect(await screen.findByRole('link', { name: 'Download bundle' })).toHaveAttribute(
        'download',
        'audit-bundle-one.json'
      )
      expect(requests.find((r) => r.path.endsWith('/audit-exports'))?.body).toMatchObject({
        tenant_slug: org,
        framework: 'SOC2',
        format: 'ndjson',
        signing_algorithm: 'ed25519',
        redact_pii: role !== 'org_owner',
      })
      fireEvent.change(screen.getByLabelText('JSON bundle'), {
        target: { value: '{"payload":"","manifest":{}}' },
      })
      await user.click(screen.getByRole('button', { name: 'Verify bundle' }))
      expect(await screen.findByText('Signature and hash chain verified')).toBeVisible()
    }
  )

  it('scopes audit export and verification to the active workspace after switching', async () => {
    const user = userEvent.setup()
    const view = renderPanel(<EnterpriseGovernancePanel org={org} {...{ role: 'org_owner' }} />)
    for (const activeOrg of [org, 'second-workspace']) {
      if (activeOrg !== org) {
        view.rerender(
          <QueryClientProvider client={view.client}>
            <EnterpriseGovernancePanel org={activeOrg} {...{ role: 'org_owner' }} />
          </QueryClientProvider>
        )
      }
      await user.click(await screen.findByRole('tab', { name: 'SIEM Audit Export' }))
      await user.click(screen.getByRole('button', { name: 'Generate signed bundle' }))
      await screen.findByRole('link', { name: 'Download bundle' })
      expect(requests.filter((r) => r.path.endsWith('/audit-exports')).at(-1)?.body).toMatchObject({
        tenant_slug: activeOrg,
      })
      fireEvent.change(screen.getByLabelText('JSON bundle'), {
        target: { value: JSON.stringify({ payload: '', manifest: { tenant_slug: org } }) },
      })
      await user.click(screen.getByRole('button', { name: 'Verify bundle' }))
      await screen.findByText('Signature and hash chain verified')
      expect(
        requests.filter((r) => r.path.endsWith('/audit-exports/verify')).at(-1)?.body
      ).toMatchObject({ tenant_slug: activeOrg })
    }
  })

  it('navigates tabs by keyboard without emitting inline styles', async () => {
    const user = await open()
    screen.getByRole('tab', { name: 'SAML 2.0 SSO' }).focus()
    await user.keyboard('{ArrowRight}')
    expect(screen.getByRole('tab', { name: 'SCIM 2.0' })).toHaveFocus()
    expect(screen.getByRole('tabpanel')).toHaveAccessibleName('SCIM 2.0')
    await user.keyboard('{End}')
    expect(screen.getByRole('tab', { name: 'SIEM Audit Export' })).toHaveFocus()
    await user.keyboard('{Home}')
    expect(screen.getByRole('tab', { name: 'SAML 2.0 SSO' })).toHaveFocus()
    expect(document.querySelector('[style]')).toBeNull()
  })

  it('clears the plaintext token on tenant changes and never caches it', async () => {
    const user = userEvent.setup()
    const view = renderPanel(<EnterpriseGovernancePanel org={org} {...{ role: 'org_owner' }} />)
    await user.click(await screen.findByRole('tab', { name: 'SCIM 2.0' }))
    await user.type(screen.getByLabelText('Description'), 'Directory')
    await user.click(screen.getByLabelText('scim:read'))
    await user.click(screen.getByRole('button', { name: 'Issue token' }))
    await screen.findByText('one-time-synthetic-token')
    expect(
      JSON.stringify(
        view.client
          .getQueryCache()
          .getAll()
          .map((q) => q.state.data)
      )
    ).not.toContain('one-time-synthetic-token')
    view.rerender(
      <QueryClientProvider client={view.client}>
        <EnterpriseGovernancePanel org="other-workspace" {...{ role: 'org_owner' }} />
      </QueryClientProvider>
    )
    await screen.findByRole('tab', { name: 'SAML 2.0 SSO' })
    expect(screen.queryByText('one-time-synthetic-token')).not.toBeInTheDocument()
  })

  it('shows recoverable authorization failures without treating them as Community Edition', async () => {
    server.use(
      http.get(`${base}/status`, () =>
        HttpResponse.json({ code: 'insufficient_role' }, { status: 403 })
      )
    )
    renderPanel(<EnterpriseGovernancePanel org={org} {...{ role: 'org_admin' }} />)
    expect(await screen.findByRole('alert')).toHaveTextContent(
      'This operation could not be completed'
    )
    expect(screen.queryByText('Community Edition')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Retry' })).toBeVisible()
  })

  it('does not request enterprise data for members', async () => {
    renderPanel(<EnterpriseGovernancePanel org={org} {...{ role: 'org_member' }} />)
    expect(
      screen.getByText('Only workspace owners and administrators can manage enterprise governance.')
    ).toBeVisible()
    expect(requests).toEqual([])
  })

  it('handles malformed JSON and a rejected verification without unhandled errors', async () => {
    const user = await open()
    await user.click(screen.getByRole('tab', { name: 'SIEM Audit Export' }))
    fireEvent.change(screen.getByLabelText('JSON bundle'), { target: { value: '{broken' } })
    await user.click(screen.getByRole('button', { name: 'Verify bundle' }))
    expect(await screen.findByRole('alert')).toBeVisible()
    expect(requests.some((r) => r.path.endsWith('/verify'))).toBe(false)
    server.use(
      http.post(`${base}/compliance/audit-exports/verify`, () =>
        HttpResponse.json({ verified: false }, { status: 422 })
      )
    )
    fireEvent.change(screen.getByLabelText('JSON bundle'), {
      target: { value: '{"payload":"","manifest":{}}' },
    })
    await user.click(screen.getByRole('button', { name: 'Verify bundle' }))
    expect(
      await screen.findByText(
        'Bundle verification failed. Check the signature, tenant and payload.'
      )
    ).toBeVisible()
  })
})
