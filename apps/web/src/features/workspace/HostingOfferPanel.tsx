import type { ClaimedWorkspace } from '../onboarding/instantClaimClient'
import { CommunityAccess } from '../docs/CommunityAccess'
import { SUPPORT_EMAIL } from '../../app/supportContact'
import { LinkButton } from '../../ui/LinkButton/LinkButton'
import { lazy, Suspense, useEffect, useRef, useState } from 'react'
import { cx } from '../../ui/cx'
import { useTranslation } from 'react-i18next'
import { Button } from '../../ui/Button/Button'
import { resolveBillingLocale } from '../billing/billingMessages'
import { boostVipCopy } from '../billing/boostVipMessages'
import { isAllowedCheckoutRedirectUrl, isAllowedConnectOnboardingUrl } from '../billing/checkoutUrl'
import {
  createVipPassCheckoutSession,
  createWorkspaceBoostCheckoutSession,
  createWorkspaceVipTierOffer,
  exportWorkspaceDac7Report,
  fetchWorkspaceMonetization,
  startCreatorConnectOnboardingSession,
  type WorkspaceMonetizationOverview,
} from '../billing/monetizationClient'
import type { BoostCheckoutIntent } from '../billing/WorkspaceBoostPanel'
import type {
  ConnectOnboardingState,
  Dac7CreatorSummaryView,
  Dac7QuarterView,
  PersistedVipTierOffer,
  VipPassCheckoutIntent,
  VipTierConfigDraft,
} from '../billing/VipMonetizationPanel'
import { onboardingCopy } from '../onboarding/onboardingMessages'

const LazyWorkspaceBoostPanel = lazy(async () => {
  const mod = await import('../billing/WorkspaceBoostPanel')
  return { default: mod.WorkspaceBoostPanel }
})

const LazyVipMonetizationPanel = lazy(async () => {
  const mod = await import('../billing/VipMonetizationPanel')
  return { default: mod.VipMonetizationPanel }
})

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

export interface MigrationWorkspaceSummary {
  channels: readonly { name: string; kind: string }[]
  enabledConnectors?: readonly string[]
  payload?: { templateId?: string; themeId?: string; enabledConnectors?: readonly string[] }
}

const migrationCopy = {
  fr: {
    subject: 'Kodera — demande de migration assistée',
    greeting: 'Bonjour, je souhaite être accompagné pour migrer mon espace.',
    organisation: 'Organisation',
    current: 'Hébergement actuel',
    target: 'Hébergement souhaité',
    channels: 'Salons',
    connectors: 'Connecteurs activés',
    unspecified: 'Non précisé',
    loadingMonetization: 'Chargement du module de monétisation…',
  },
  en: {
    subject: 'Kodera — assisted hosting migration',
    greeting: 'Hello, I would like assistance migrating my workspace.',
    organisation: 'Organisation',
    current: 'Current hosting',
    target: 'Requested hosting',
    channels: 'Channels',
    connectors: 'Enabled connectors',
    unspecified: 'Not specified',
    loadingMonetization: 'Loading monetization module…',
  },
} as const

export type HostingMode = 'community' | 'cloud-shared' | 'cloud-dedicated'

export function publicMigrationConfiguration(
  workspace: MigrationWorkspaceSummary | ClaimedWorkspace
) {
  return {
    templateId: workspace.payload?.templateId,
    themeId: workspace.payload?.themeId,
    channels: workspace.channels.map((c) => ({ name: c.name, kind: c.kind })),
    enabledConnectors: workspace.enabledConnectors ?? [],
  }
}

export function HostingOfferPanel({
  mode,
  workspace,
  organisation,
  organisationId,
  defaultVipTierId,
  defaultVipRoleId,
  defaultVipChannelIds,
  onNavigateExternalUrl,
  compact = false,
  initiallyExpanded = false,
  monetizationInitiallyExpanded = false,
}: {
  initiallyExpanded?: boolean
  monetizationInitiallyExpanded?: boolean
  compact?: boolean
  organisation?: string | undefined
  organisationId?: string | undefined
  defaultVipTierId?: string | undefined
  defaultVipRoleId?: string | undefined
  defaultVipChannelIds?: readonly string[] | undefined
  onNavigateExternalUrl?: ((url: string) => void) | undefined
  mode?: HostingMode | undefined
  workspace?: MigrationWorkspaceSummary | ClaimedWorkspace | undefined
}) {
  const { i18n } = useTranslation()
  const locale = resolveBillingLocale(i18n.resolvedLanguage)
  const copy = onboardingCopy(i18n.resolvedLanguage)
  const monetization = boostVipCopy(i18n.resolvedLanguage)
  const [expanded, setExpanded] = useState(initiallyExpanded)
  const [monetizationOpen, setMonetizationOpen] = useState(monetizationInitiallyExpanded)
  const [target, setTarget] = useState<HostingMode>('cloud-dedicated')
  const [overviewState, setOverviewState] = useState<{
    orgId: string
    data: WorkspaceMonetizationOverview | null
    error: string | null
  } | null>(null)
  const [selectedTierState, setSelectedTierState] = useState<{
    orgId: string
    tierId: string
  } | null>(null)
  const [overviewReloadTick, setOverviewReloadTick] = useState(0)
  const [actionErrorState, setActionErrorState] = useState<{
    orgId: string
    message: string
  } | null>(null)
  const [busyState, setBusyState] = useState<{
    scope: string
    action: 'connect' | 'save-tier' | 'checkout' | 'dac7'
  } | null>(null)

  const resolvedOrgId =
    organisationId ?? (organisation && UUID_PATTERN.test(organisation) ? organisation : undefined)
  const lifecycleScope = `${expanded}:${monetizationOpen}:${resolvedOrgId ?? ''}`
  const busyAction = busyState?.scope === lifecycleScope ? busyState.action : null
  const overview =
    resolvedOrgId !== undefined && overviewState?.orgId === resolvedOrgId
      ? overviewState.data
      : null
  const overviewError =
    resolvedOrgId !== undefined && overviewState?.orgId === resolvedOrgId
      ? overviewState.error
      : null
  const actionError =
    resolvedOrgId !== undefined && actionErrorState?.orgId === resolvedOrgId
      ? actionErrorState.message
      : null
  const selectedTierId =
    resolvedOrgId !== undefined && selectedTierState?.orgId === resolvedOrgId
      ? selectedTierState.tierId
      : undefined

  // Monotonic lifecycle epoch incremented on unmount, org switch, or panel collapse so stale
  // checkout, Connect, save, or DAC7 completions never navigate or mutate another context.
  const lifecycleEpochRef = useRef(0)
  useEffect(() => {
    lifecycleEpochRef.current += 1
    return () => {
      lifecycleEpochRef.current += 1
    }
  }, [expanded, monetizationOpen, resolvedOrgId])

  useEffect(() => {
    if (!expanded || !monetizationOpen || !resolvedOrgId) return
    let cancelled = false
    const orgId = resolvedOrgId
    void fetchWorkspaceMonetization(orgId)
      .then((loaded) => {
        if (!cancelled) {
          setOverviewState({ orgId, data: loaded, error: null })
        }
      })
      .catch(() => {
        if (!cancelled) {
          setOverviewState({ orgId, data: null, error: monetization.errOverviewLoad })
        }
      })
    return () => {
      cancelled = true
    }
  }, [expanded, monetizationOpen, resolvedOrgId, overviewReloadTick, monetization.errOverviewLoad])

  const openExternal = (url: unknown, kind: 'checkout' | 'connect', orgId: string) => {
    const isValid =
      kind === 'connect' ? isAllowedConnectOnboardingUrl(url) : isAllowedCheckoutRedirectUrl(url)
    if (!isValid || typeof url !== 'string') {
      setActionErrorState({ orgId, message: monetization.errUntrustedRedirect })
      return
    }
    setActionErrorState(null)
    if (onNavigateExternalUrl) {
      onNavigateExternalUrl(url)
      return
    }
    window.location.assign(url)
  }

  const labels = {
    community: copy.community,
    'cloud-shared': copy.shared,
    'cloud-dedicated': copy.dedicated,
  }
  const currentMode = mode ?? 'community'
  const migration = migrationCopy[locale]
  const configuration = workspace
    ? publicMigrationConfiguration(workspace)
    : { organisation, hostingMode: currentMode }
  const separator = locale === 'en' ? ': ' : '\u00a0: '
  const body = [
    migration.greeting,
    '',
    `${migration.organisation}${separator}${organisation ?? migration.unspecified}`,
    `${migration.current}${separator}${labels[currentMode]}`,
    `${migration.target}${separator}${labels[target]}`,
    `${migration.channels}${separator}${workspace?.channels.map((channel) => channel.name).join(', ') || migration.unspecified}`,
    `${migration.connectors}${separator}${workspace?.enabledConnectors?.join(', ') || migration.unspecified}`,
  ].join('\n')

  const activeTierRecord =
    (selectedTierId ? overview?.vip_tiers.find((tier) => tier.id === selectedTierId) : undefined) ??
    (defaultVipTierId
      ? overview?.vip_tiers.find((tier) => tier.id === defaultVipTierId)
      : undefined) ??
    overview?.vip_tiers[0]

  const effectiveSaveRoleId = defaultVipRoleId ?? activeTierRecord?.granted_workspace_role_id
  const effectiveSaveChannelIds =
    defaultVipChannelIds ?? activeTierRecord?.granted_channel_ids ?? []
  const canSaveVipTierScope = Boolean(effectiveSaveRoleId && effectiveSaveChannelIds.length > 0)

  const handleStartBoostCheckout = (intent: BoostCheckoutIntent) => {
    if (!resolvedOrgId || busyAction !== null) return
    const orgId = resolvedOrgId
    const epoch = lifecycleEpochRef.current
    setBusyState({ scope: lifecycleScope, action: 'checkout' })
    setActionErrorState(null)
    void createWorkspaceBoostCheckoutSession(orgId, {
      pack_code: intent.packCode,
      customer_kind: intent.customerKind,
      customer_country: intent.country,
      return_url: window.location.href,
      locale,
      withdrawal_waiver_accepted: intent.withdrawalWaiverAccepted,
      withdrawal_waiver_at: intent.withdrawalWaiverAt,
      withdrawal_waiver_statement: intent.withdrawalWaiverStatement,
    })
      .then((result) => {
        if (lifecycleEpochRef.current !== epoch) return
        openExternal(result.checkout_url, 'checkout', orgId)
      })
      .catch(() => {
        if (lifecycleEpochRef.current !== epoch) return
        setActionErrorState({ orgId, message: monetization.errCheckout })
      })
      .finally(() => {
        if (lifecycleEpochRef.current === epoch) setBusyState(null)
      })
  }

  const handleResumeConnect = () => {
    if (!resolvedOrgId || busyAction !== null) return
    const orgId = resolvedOrgId
    const epoch = lifecycleEpochRef.current
    setBusyState({ scope: lifecycleScope, action: 'connect' })
    setActionErrorState(null)
    void startCreatorConnectOnboardingSession(orgId, {
      seller_legal_name: organisation ?? 'Kodera Creator',
      tax_residence_country: 'FR',
      refresh_url: window.location.href,
      return_url: window.location.href,
    })
      .then((result) => {
        if (lifecycleEpochRef.current !== epoch) return
        openExternal(result.onboarding_url, 'connect', orgId)
      })
      .catch(() => {
        if (lifecycleEpochRef.current !== epoch) return
        setActionErrorState({ orgId, message: monetization.errConnect })
      })
      .finally(() => {
        if (lifecycleEpochRef.current === epoch) setBusyState(null)
      })
  }

  const handleSaveVipTier = (draft: VipTierConfigDraft) => {
    if (!resolvedOrgId || busyAction !== null) return
    const orgId = resolvedOrgId
    const epoch = lifecycleEpochRef.current
    if (!effectiveSaveRoleId || effectiveSaveChannelIds.length === 0) {
      setActionErrorState({ orgId, message: monetization.errSaveTierMissingScope })
      return
    }
    const baseSlug =
      draft.name
        .toLowerCase()
        .replace(/[^a-z0-9]+/g, '-')
        .replace(/^-|-$/g, '')
        .slice(0, 36) || 'vip-pass'
    const existingCodes = new Set((overview?.vip_tiers ?? []).map((tier) => tier.code))
    let slugCode = baseSlug
    if (existingCodes.has(slugCode)) {
      slugCode = `${baseSlug}-${draft.priceExclVatMinor}`
      let suffix = 2
      while (existingCodes.has(slugCode)) {
        slugCode = `${baseSlug}-${draft.priceExclVatMinor}-${suffix}`
        suffix += 1
      }
    }
    setBusyState({ scope: lifecycleScope, action: 'save-tier' })
    setActionErrorState(null)
    void createWorkspaceVipTierOffer(orgId, {
      code: slugCode.slice(0, 48),
      name: draft.name,
      billing_period: 'monthly',
      price_excl_vat_minor: draft.priceExclVatMinor,
      granted_workspace_role_id: effectiveSaveRoleId,
      granted_channel_ids: [...effectiveSaveChannelIds],
    })
      .then(async (created) => {
        const refreshed = await fetchWorkspaceMonetization(orgId)
        if (lifecycleEpochRef.current !== epoch) return
        setSelectedTierState({ orgId, tierId: created.id })
        setOverviewState({ orgId, data: refreshed, error: null })
      })
      .catch(() => {
        if (lifecycleEpochRef.current !== epoch) return
        setActionErrorState({ orgId, message: monetization.errSaveTier })
      })
      .finally(() => {
        if (lifecycleEpochRef.current === epoch) setBusyState(null)
      })
  }

  const handleStartVipCheckout = (intent: VipPassCheckoutIntent) => {
    const tierId = intent.tierId ?? activeTierRecord?.id
    if (!resolvedOrgId || !tierId || busyAction !== null) return
    const orgId = resolvedOrgId
    const epoch = lifecycleEpochRef.current
    setBusyState({ scope: lifecycleScope, action: 'checkout' })
    setActionErrorState(null)
    void createVipPassCheckoutSession(orgId, {
      tier_id: tierId,
      customer_kind: 'b2c',
      buyer_country: intent.buyerCountry,
      return_url: window.location.href,
      locale,
      withdrawal_waiver_accepted: intent.withdrawalWaiverAccepted,
      withdrawal_waiver_at: intent.withdrawalWaiverAt,
      withdrawal_waiver_statement: intent.withdrawalWaiverStatement,
    })
      .then((result) => {
        if (lifecycleEpochRef.current !== epoch) return
        openExternal(result.checkout_url, 'checkout', orgId)
      })
      .catch(() => {
        if (lifecycleEpochRef.current !== epoch) return
        setActionErrorState({ orgId, message: monetization.errCheckout })
      })
      .finally(() => {
        if (lifecycleEpochRef.current === epoch) setBusyState(null)
      })
  }

  const handleDownloadDac7 = (format: 'json' | 'xml') => {
    if (!resolvedOrgId || busyAction !== null) return
    const orgId = resolvedOrgId
    const epoch = lifecycleEpochRef.current
    setBusyState({ scope: lifecycleScope, action: 'dac7' })
    setActionErrorState(null)
    void exportWorkspaceDac7Report(orgId, format)
      .then((content) => {
        if (lifecycleEpochRef.current !== epoch) return
        const mime = format === 'xml' ? 'application/xml' : 'application/json'
        const url = URL.createObjectURL(new Blob([content], { type: mime }))
        const anchor = document.createElement('a')
        anchor.href = url
        anchor.download = `kodera-dac7.${format}`
        anchor.click()
        setTimeout(() => URL.revokeObjectURL(url), 1000)
      })
      .catch(() => {
        if (lifecycleEpochRef.current !== epoch) return
        setActionErrorState({ orgId, message: monetization.errDac7Export })
      })
      .finally(() => {
        if (lifecycleEpochRef.current === epoch) setBusyState(null)
      })
  }

  const rawConnect = overview?.connect_account as Record<string, unknown> | null | undefined
  const connectState =
    typeof rawConnect?.['onboarding_state'] === 'string'
      ? (rawConnect['onboarding_state'] as ConnectOnboardingState)
      : undefined
  const connectAcctId =
    typeof rawConnect?.['stripe_connect_account_id'] === 'string'
      ? rawConnect['stripe_connect_account_id']
      : undefined
  const platformFeeBps =
    typeof rawConnect?.['platform_fee_bps'] === 'number'
      ? rawConnect['platform_fee_bps']
      : undefined
  const negativeBalanceMinor =
    typeof rawConnect?.['negative_balance_minor'] === 'number'
      ? rawConnect['negative_balance_minor']
      : undefined
  const connectTinSealed =
    typeof rawConnect?.['tin_sealed'] === 'boolean' ? rawConnect['tin_sealed'] : false

  const persistedVipTier: PersistedVipTierOffer | null | undefined = resolvedOrgId
    ? activeTierRecord
      ? {
          id: activeTierRecord.id,
          name: activeTierRecord.name,
          priceExclVatMinor: activeTierRecord.price_excl_vat_minor,
          grantedRoleName: activeTierRecord.granted_workspace_role_id,
          gatedChannels: activeTierRecord.granted_channel_ids,
        }
      : null
    : undefined

  const rawDac7 = overview?.dac7_summary as Record<string, unknown> | null | undefined
  const hasCompleteDac7Numbers =
    rawDac7 !== null &&
    rawDac7 !== undefined &&
    typeof rawDac7['reporting_year'] === 'number' &&
    typeof rawDac7['transaction_count'] === 'number' &&
    typeof rawDac7['net_consideration_minor'] === 'number' &&
    typeof rawDac7['platform_fees_minor'] === 'number' &&
    typeof rawDac7['taxes_withheld_minor'] === 'number'
  const parsedQuarters: Dac7QuarterView[] | undefined = Array.isArray(rawDac7?.['quarters'])
    ? (rawDac7['quarters'] as unknown[]).flatMap((entry) => {
        if (typeof entry !== 'object' || entry === null) return []
        const rec = entry as Record<string, unknown>
        const q = rec['quarter']
        if (
          (q !== 'Q1' && q !== 'Q2' && q !== 'Q3' && q !== 'Q4') ||
          typeof rec['transaction_count'] !== 'number' ||
          typeof rec['net_consideration_minor'] !== 'number'
        ) {
          return []
        }
        return [
          {
            quarter: q,
            transactionCount: rec['transaction_count'],
            netConsiderationMinor: rec['net_consideration_minor'],
          },
        ]
      })
    : undefined
  const mappedDac7Summary: Dac7CreatorSummaryView | null | undefined = resolvedOrgId
    ? hasCompleteDac7Numbers
      ? {
          reportingYear: rawDac7['reporting_year'] as number,
          transactionCount: rawDac7['transaction_count'] as number,
          netConsiderationMinor: rawDac7['net_consideration_minor'] as number,
          platformFeesMinor: rawDac7['platform_fees_minor'] as number,
          taxesWithheldMinor: rawDac7['taxes_withheld_minor'] as number,
          tinSealed:
            typeof rawDac7['tin_present'] === 'boolean' ? rawDac7['tin_present'] : connectTinSealed,
          ...(typeof rawDac7['reportable'] === 'boolean'
            ? { reportable: rawDac7['reportable'] }
            : {}),
          ...(parsedQuarters && parsedQuarters.length > 0 ? { quarters: parsedQuarters } : {}),
        }
      : null
    : undefined
  const dac7Unavailable = Boolean(
    resolvedOrgId && (overviewError !== null || mappedDac7Summary === null)
  )

  return (
    <details
      open={expanded}
      onToggle={(event) => {
        const nextOpen = event.currentTarget.open
        setExpanded(nextOpen)
        setBusyState(null)
      }}
      className={cx('min-w-0 rounded-lg border border-c-border', compact ? 'p-2 text-xs' : 'p-4')}
    >
      <summary className="cursor-pointer font-semibold">{copy.hosting}</summary>
      {expanded ? (
        <div className="mt-3 flex flex-col gap-3">
          <p>
            {copy.current}
            {separator}
            {labels[currentMode]}
          </p>
          <p className="text-sm text-c-ink-2">{copy.comparison}</p>
          <CommunityAccess />
          <section
            aria-label={copy.architecture}
            className={cx('grid grid-cols-1 gap-3', !compact && 'md:grid-cols-3')}
          >
            {[
              [copy.community, copy.communityArchitecture],
              [copy.shared, copy.sharedArchitecture],
              [copy.dedicated, copy.dedicatedArchitecture],
            ].map(([title, description]) => (
              <article key={title} className="rounded-md border border-c-border p-3">
                <h3 className="text-sm font-semibold">{title}</h3>
                <p className="mt-2 text-xs text-c-ink-2">{description}</p>
              </article>
            ))}
          </section>
          <label>
            {copy.target}
            <select
              className="w-full min-w-0 rounded-md border border-c-border bg-c-surface p-3 text-c-ink"
              value={target}
              onChange={(e) => setTarget(e.target.value as HostingMode)}
            >
              {Object.entries(labels).map(([id, label]) => (
                <option key={id} value={id}>
                  {label}
                </option>
              ))}
            </select>
          </label>
          <h3>{copy.connectors}</h3>
          {!workspace ? <p>{copy.unknown}</p> : null}
          <ul>
            {(workspace?.payload?.enabledConnectors ?? []).map((id) => (
              <li key={id}>
                {id === 'frameio-review-bridge' ? 'Frame.io Review Bridge' : id} ·{' '}
                {workspace?.enabledConnectors?.includes(id) ? copy.enabled : copy.pending}
              </li>
            ))}
          </ul>
          <LinkButton
            inline
            className="text-sm"
            href={`mailto:${SUPPORT_EMAIL}?subject=${encodeURIComponent(migration.subject)}&body=${encodeURIComponent(body)}`}
          >
            {copy.migration}
          </LinkButton>
          <Button
            disabled={!configuration}
            onClick={() => {
              if (!configuration) return
              const url = URL.createObjectURL(
                new Blob([JSON.stringify(configuration, null, 2)], { type: 'application/json' })
              )
              const anchor = document.createElement('a')
              anchor.href = url
              anchor.download = 'kodera-workspace-configuration.json'
              anchor.click()
              setTimeout(() => URL.revokeObjectURL(url), 1000)
            }}
          >
            {copy.export}
          </Button>
          <details
            open={monetizationOpen}
            onToggle={(event) => {
              const nextOpen = event.currentTarget.open
              setMonetizationOpen(nextOpen)
              setBusyState(null)
            }}
            className="mt-2 rounded-md border border-c-border-soft bg-c-sunken p-3"
          >
            <summary className="cursor-pointer text-sm font-semibold text-c-ink">
              {monetization.hostingMonetizationSummary}
            </summary>
            {monetizationOpen ? (
              <Suspense
                fallback={
                  <p className="mt-3 text-xs text-c-ink-2">{migration.loadingMonetization}</p>
                }
              >
                <div className="mt-3 flex flex-col gap-4">
                  {overviewError ? (
                    <div
                      role="alert"
                      data-testid="monetization-overview-error"
                      className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-c-bad/40 bg-c-bad-soft p-2 text-xs text-c-bad-ink"
                    >
                      <span>{overviewError}</span>
                      <Button
                        type="button"
                        variant="secondary"
                        size="sm"
                        onClick={() => {
                          setOverviewState(null)
                          setOverviewReloadTick((n) => n + 1)
                        }}
                      >
                        {monetization.retryLoadCta}
                      </Button>
                    </div>
                  ) : null}
                  {actionError ? (
                    <p
                      role="alert"
                      data-testid="monetization-action-error"
                      className="rounded-md border border-c-bad/40 bg-c-bad-soft p-2 text-xs text-c-bad-ink"
                    >
                      {actionError}
                    </p>
                  ) : null}
                  <LazyWorkspaceBoostPanel
                    onStartBoostCheckout={resolvedOrgId ? handleStartBoostCheckout : undefined}
                  />
                  <LazyVipMonetizationPanel
                    key={`${resolvedOrgId ?? 'preview'}:${persistedVipTier?.id ?? 'no-persisted-tier'}`}
                    connectState={connectState}
                    stripeConnectAccountId={connectAcctId}
                    platformFeeBps={platformFeeBps}
                    negativeBalanceMinor={negativeBalanceMinor}
                    persistedTier={persistedVipTier}
                    canSaveVipTier={resolvedOrgId ? canSaveVipTierScope : true}
                    dac7Summary={mappedDac7Summary}
                    dac7Unavailable={dac7Unavailable}
                    overviewLoadFailed={overviewError !== null}
                    busyAction={busyAction}
                    onResumeConnectOnboarding={resolvedOrgId ? handleResumeConnect : undefined}
                    onSaveVipTier={resolvedOrgId ? handleSaveVipTier : undefined}
                    onStartVipCheckout={resolvedOrgId ? handleStartVipCheckout : undefined}
                    onDownloadDac7Report={resolvedOrgId ? handleDownloadDac7 : undefined}
                  />
                </div>
              </Suspense>
            ) : null}
          </details>
        </div>
      ) : null}
    </details>
  )
}
