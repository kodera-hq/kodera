import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import i18n from '../../i18n'
import { HostingOfferPanel, publicMigrationConfiguration } from './HostingOfferPanel'
afterEach(async () => {
  await act(async () => {
    await i18n.changeLanguage('fr')
  })
})
it('defaults missing hosting mode and can export an optional workspace summary', async () => {
  const user = userEvent.setup()
  const create = vi.fn(() => 'blob:configuration')
  URL.createObjectURL = create
  URL.revokeObjectURL = vi.fn()
  const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
  render(
    <HostingOfferPanel
      initiallyExpanded
      organisation="Sample workspace"
      workspace={{ channels: [{ name: 'general', kind: 'text' }] }}
    />
  )
  expect(screen.getByText(/Mode actuel/)).toHaveTextContent('Community')
  await user.click(screen.getByRole('button', { name: /Exporter/ }))
  expect(create).toHaveBeenCalledOnce()
  expect(click).toHaveBeenCalledOnce()
  expect(
    publicMigrationConfiguration({ channels: [{ name: 'general', kind: 'text' }] })
  ).toMatchObject({ channels: [{ name: 'general', kind: 'text' }], enabledConnectors: [] })
})
it.each(['fr', 'en'])('creates a human-readable migration request in %s', async (language) => {
  await act(async () => {
    await i18n.changeLanguage(language)
  })
  render(
    <HostingOfferPanel
      initiallyExpanded
      organisation="Sample workspace"
      workspace={{ channels: [{ name: 'general', kind: 'text' }], enabledConnectors: ['calendar'] }}
    />
  )
  const link = screen.getByRole('link', {
    name: language === 'fr' ? /migration assistée/ : /assisted migration/,
  })
  const url = new URL(link.getAttribute('href')!)
  expect(url.searchParams.get('subject')).toContain(
    language === 'fr' ? 'demande de migration assistée' : 'assisted hosting migration'
  )
  expect(url.searchParams.get('body')).toContain(language === 'fr' ? 'Bonjour' : 'Hello')
  expect(url.searchParams.get('body')).toContain('Sample workspace')
  expect(url.searchParams.get('body')).toContain('general')
  expect(url.searchParams.get('body')).not.toContain('{')
  expect(url.searchParams.get('body')).not.toContain('undefined')
})
it('still renders a useful export and request without workspace metadata', () => {
  render(<HostingOfferPanel initiallyExpanded />)
  expect(screen.getByRole('button', { name: /Exporter/ })).toBeEnabled()
  const link = screen.getByRole('link', { name: /migration assistée/ })
  expect(new URL(link.getAttribute('href')!).searchParams.get('body')).toContain('Non précisé')
})

it('lazy-loads Boost and VIP panels under Suspense and dispatches Core API checkout when organisationId is provided', async () => {
  vi.stubEnv('VITE_CORE_API_URL', 'https://api.kodera.invalid/api/v1')
  const user = userEvent.setup()
  const navigatedUrls: string[] = []
  const orgId = '00000000-0000-7000-8000-000000000099'
  const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
    const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
    if (url.endsWith('/workspace/monetization/boosts/checkout')) {
      return new Response(
        JSON.stringify({
          boost_grant_id: '00000000-0000-7000-8000-000000000021',
          invoice_id: '00000000-0000-7000-8000-000000000022',
          invoice_number: 'KODERA-2026-00001',
          vat_regime: 'fr_standard',
          vat_rate_bp: 2000,
          net_amount_minor: 2900,
          vat_amount_minor: 580,
          gross_amount_minor: 3480,
          checkout_session_id: 'cs_fake_000001',
          checkout_url: 'https://checkout.stripe.com/c/pay/cs_fake_000001',
        }),
        { status: 201, headers: { 'Content-Type': 'application/json' } }
      )
    }
    return new Response(
      JSON.stringify({
        workspace_id: '00000000-0000-7000-8000-000000000010',
        boost_packs: [],
        hosting_credits: [],
        vip_tiers: [],
        connect_account: null,
        dac7_summary: null,
      }),
      { status: 200, headers: { 'Content-Type': 'application/json' } }
    )
  })
  try {
    render(
      <HostingOfferPanel
        initiallyExpanded
        monetizationInitiallyExpanded
        organisationId={orgId}
        onNavigateExternalUrl={(url) => navigatedUrls.push(url)}
      />
    )
    const boostButton = await screen.findByRole('button', {
      name: /Régler et activer le Boost sur le Web/,
    })
    const checkboxes = await screen.findAllByRole('checkbox')
    await user.click(checkboxes[0]!)
    await user.click(boostButton)
    await vi.waitFor(() => {
      expect(navigatedUrls).toContain('https://checkout.stripe.com/c/pay/cs_fake_000001')
    })
  } finally {
    fetchSpy.mockRestore()
    vi.unstubAllEnvs()
  }
})

it('blocks untrusted checkout redirect URLs with role="alert" instead of navigating', async () => {
  vi.stubEnv('VITE_CORE_API_URL', 'https://api-redirect.kodera.invalid/api/v1')
  const user = userEvent.setup()
  const navigatedUrls: string[] = []
  const orgId = '00000000-0000-7000-8000-000000000098'
  const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
    const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
    if (url.endsWith('/workspace/monetization/boosts/checkout')) {
      return new Response(
        JSON.stringify({
          boost_grant_id: '00000000-0000-7000-8000-000000000021',
          invoice_id: '00000000-0000-7000-8000-000000000022',
          invoice_number: 'KODERA-2026-00001',
          vat_regime: 'fr_standard',
          vat_rate_bp: 2000,
          net_amount_minor: 2900,
          vat_amount_minor: 580,
          gross_amount_minor: 3480,
          checkout_session_id: 'cs_evil_000001',
          checkout_url: 'https://evil.example.com/phish',
        }),
        { status: 201, headers: { 'Content-Type': 'application/json' } }
      )
    }
    return new Response(
      JSON.stringify({
        workspace_id: '00000000-0000-7000-8000-000000000010',
        boost_packs: [],
        hosting_credits: [],
        vip_tiers: [],
        connect_account: null,
        dac7_summary: null,
      }),
      { status: 200, headers: { 'Content-Type': 'application/json' } }
    )
  })
  try {
    render(
      <HostingOfferPanel
        initiallyExpanded
        monetizationInitiallyExpanded
        organisationId={orgId}
        onNavigateExternalUrl={(url) => navigatedUrls.push(url)}
      />
    )
    const boostButton = await screen.findByRole('button', {
      name: /Régler et activer le Boost sur le Web/,
    })
    const checkboxes = await screen.findAllByRole('checkbox')
    await user.click(checkboxes[0]!)
    await user.click(boostButton)
    const alert = await screen.findByTestId('monetization-action-error')
    expect(alert).toHaveAttribute('role', 'alert')
    expect(navigatedUrls).toEqual([])
  } finally {
    fetchSpy.mockRestore()
    vi.unstubAllEnvs()
  }
})

it('maps persisted VIP tier and full Core DAC7 summary and surfaces overview load errors with retry', async () => {
  vi.stubEnv('VITE_CORE_API_URL', 'https://api-dac7.kodera.invalid/api/v1')
  const user = userEvent.setup()
  const orgId = '00000000-0000-7000-8000-000000000097'
  let overviewCalls = 0
  const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
    const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
    if (url.endsWith('/workspace/monetization')) {
      overviewCalls += 1
      if (overviewCalls === 1) {
        return new Response(JSON.stringify({ detail: 'upstream error' }), {
          status: 503,
          headers: { 'Content-Type': 'application/json' },
        })
      }
      return new Response(
        JSON.stringify({
          workspace_id: '00000000-0000-7000-8000-000000000010',
          boost_packs: [],
          hosting_credits: [],
          vip_tiers: [
            {
              id: '00000000-0000-7000-8000-000000000555',
              code: 'studio-vip',
              name: 'Studio VIP Persisted',
              billing_period: 'monthly',
              price_excl_vat_minor: 2500,
              granted_workspace_role_id: 'role-vip-1',
              granted_channel_ids: ['ch-vip-1'],
              active: true,
            },
          ],
          connect_account: {
            onboarding_state: 'active',
            stripe_connect_account_id: 'acct_live_99',
            platform_fee_bps: 800,
            negative_balance_minor: 0,
            tin_sealed: true,
          },
          dac7_summary: {
            reporting_year: 2026,
            transaction_count: 34,
            net_consideration_minor: 245000,
            platform_fees_minor: 19600,
            taxes_withheld_minor: 49000,
            reportable: true,
            tin_present: true,
          },
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    }
    return new Response(JSON.stringify({}), { status: 200 })
  })
  try {
    render(
      <HostingOfferPanel initiallyExpanded monetizationInitiallyExpanded organisationId={orgId} />
    )
    const err = await screen.findByTestId('monetization-overview-error')
    expect(err).toHaveAttribute('role', 'alert')
    expect(await screen.findByTestId('dac7-unavailable')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: /Réessayer le chargement/ }))
    expect(await screen.findByText('acct_live_99')).toBeInTheDocument()
    expect(screen.getByText('34 / 30')).toBeInTheDocument()
    expect(screen.getByText(/Studio VIP Persisted/)).toBeInTheDocument()
  } finally {
    fetchSpy.mockRestore()
    vi.unstubAllEnvs()
  }
})

it('switches active VIP offer and checkout tier_id to a newly saved more-expensive tier', async () => {
  vi.stubEnv('VITE_CORE_API_URL', 'https://api-save-tier.kodera.invalid/api/v1')
  const user = userEvent.setup()
  const orgId = '00000000-0000-7000-8000-000000000096'
  const navigatedUrls: string[] = []
  let checkoutBody: Record<string, unknown> | null = null
  const tiers: Record<string, unknown>[] = [
    {
      id: 'tier-cheap-1',
      code: 'club',
      name: 'Club',
      billing_period: 'monthly',
      price_excl_vat_minor: 1500,
      granted_workspace_role_id: 'role-vip-1',
      granted_channel_ids: ['ch-vip-1'],
      active: true,
    },
  ]
  const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
    const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
    if (url.endsWith('/workspace/monetization/vip-tiers')) {
      const reqBody = (
        input instanceof Request
          ? await input.clone().json()
          : JSON.parse(String(init?.body ?? '{}'))
      ) as Record<string, unknown>
      const created = {
        id: 'tier-gold-2',
        code: reqBody['code'],
        name: reqBody['name'],
        billing_period: 'monthly',
        price_excl_vat_minor: reqBody['price_excl_vat_minor'],
        granted_workspace_role_id: reqBody['granted_workspace_role_id'],
        granted_channel_ids: reqBody['granted_channel_ids'],
        active: true,
      }
      tiers.push(created)
      return new Response(JSON.stringify(created), {
        status: 201,
        headers: { 'Content-Type': 'application/json' },
      })
    }
    if (url.endsWith('/workspace/monetization/vip-passes/checkout')) {
      checkoutBody = (
        input instanceof Request
          ? await input.clone().json()
          : JSON.parse(String(init?.body ?? '{}'))
      ) as Record<string, unknown>
      return new Response(
        JSON.stringify({
          checkout_url: 'https://checkout.stripe.com/c/pay/cs_vip_gold_2',
        }),
        { status: 201, headers: { 'Content-Type': 'application/json' } }
      )
    }
    return new Response(
      JSON.stringify({
        workspace_id: '00000000-0000-7000-8000-000000000010',
        boost_packs: [],
        hosting_credits: [],
        vip_tiers: tiers,
        connect_account: {
          onboarding_state: 'active',
          stripe_connect_account_id: 'acct_live_save',
          platform_fee_bps: 1000,
          negative_balance_minor: 0,
          tin_sealed: true,
        },
        dac7_summary: null,
      }),
      { status: 200, headers: { 'Content-Type': 'application/json' } }
    )
  })
  try {
    render(
      <HostingOfferPanel
        initiallyExpanded
        monetizationInitiallyExpanded
        organisationId={orgId}
        onNavigateExternalUrl={(url) => navigatedUrls.push(url)}
      />
    )
    expect(await screen.findByText('acct_live_save')).toBeInTheDocument()

    const nameInput = screen.getByLabelText(/Nom du palier VIP/)
    const priceInput = screen.getByLabelText(/Prix mensuel HT/)
    await user.clear(nameInput)
    await user.type(nameInput, 'Club Gold')
    await user.clear(priceInput)
    await user.type(priceInput, '2500')

    await user.click(screen.getByRole('button', { name: /Enregistrer le palier VIP/ }))
    expect(await screen.findByText(/Club Gold/)).toBeInTheDocument()

    const checkboxes = screen.getAllByRole('checkbox')
    await user.click(checkboxes[checkboxes.length - 1]!)
    await user.click(screen.getByRole('button', { name: /Souscrire au Pass VIP sur le Web/ }))

    await vi.waitFor(() => {
      expect(navigatedUrls).toContain('https://checkout.stripe.com/c/pay/cs_vip_gold_2')
    })
    expect(checkoutBody).toMatchObject({ tier_id: 'tier-gold-2' })
  } finally {
    fetchSpy.mockRestore()
    vi.unstubAllEnvs()
  }
})

it('clears busy state and ignores stale checkout redirect if monetization is collapsed and reopened mid-flight', async () => {
  vi.stubEnv('VITE_CORE_API_URL', 'https://api-collapse.kodera.invalid/api/v1')
  const user = userEvent.setup()
  const orgId = '00000000-0000-7000-8000-000000000095'
  const navigatedUrls: string[] = []
  let checkoutAttempts = 0
  let resolveFirstCheckout!: (res: Response) => void
  const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
    const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
    if (url.endsWith('/workspace/monetization/boosts/checkout')) {
      checkoutAttempts += 1
      if (checkoutAttempts === 1) {
        return new Promise<Response>((resolve) => {
          resolveFirstCheckout = resolve
        })
      }
      return new Response(
        JSON.stringify({
          checkout_url: 'https://checkout.stripe.com/c/pay/cs_second_attempt',
        }),
        { status: 201, headers: { 'Content-Type': 'application/json' } }
      )
    }
    return new Response(
      JSON.stringify({
        workspace_id: '00000000-0000-7000-8000-000000000010',
        boost_packs: [],
        hosting_credits: [],
        vip_tiers: [],
        connect_account: null,
        dac7_summary: null,
      }),
      { status: 200, headers: { 'Content-Type': 'application/json' } }
    )
  })
  try {
    render(
      <HostingOfferPanel
        initiallyExpanded
        monetizationInitiallyExpanded
        organisationId={orgId}
        onNavigateExternalUrl={(url) => navigatedUrls.push(url)}
      />
    )
    const boostButton = await screen.findByRole('button', {
      name: /Régler et activer le Boost sur le Web/,
    })
    const checkboxes = await screen.findAllByRole('checkbox')
    await user.click(checkboxes[0]!)
    await user.click(boostButton)
    expect(checkoutAttempts).toBe(1)

    // Collapse and reopen the monetization section while attempt 1 is still in flight.
    const summary = screen.getByText(/Boosts communautaires et salons VIP/)
    await user.click(summary)
    await user.click(summary)

    // Stale attempt 1 resolves now — must NOT navigate.
    resolveFirstCheckout(
      new Response(
        JSON.stringify({
          checkout_url: 'https://checkout.stripe.com/c/pay/cs_stale_ignored',
        }),
        { status: 201, headers: { 'Content-Type': 'application/json' } }
      )
    )
    await Promise.resolve()
    expect(navigatedUrls).toEqual([])

    // Fresh attempt 2 must NOT be locked by stale busyState.
    const boostButton2 = await screen.findByRole('button', {
      name: /Régler et activer le Boost sur le Web/,
    })
    const checkboxes2 = await screen.findAllByRole('checkbox')
    await user.click(checkboxes2[0]!)
    await user.click(boostButton2)
    await vi.waitFor(() => {
      expect(navigatedUrls).toEqual(['https://checkout.stripe.com/c/pay/cs_second_attempt'])
    })
  } finally {
    fetchSpy.mockRestore()
    vi.unstubAllEnvs()
  }
})
