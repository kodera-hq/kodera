// Volet B — Paid VIP Servers & Channels via Stripe Connect + Annual DAC7 Summary panel.
// Web/Desktop Checkout only (0% mobile store commission), Linear Dark Precision tokens,
// zero inline style attributes, and strict Art. L221-28 B2C withdrawal waiver gating.

import { useId, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { formatMoney, formatPercent } from '../../i18n/format'
import { Button } from '../../ui/Button/Button'
import { Card, CardBody, CardHeader } from '../../ui/Card/Card'
import { Checkbox } from '../../ui/Checkbox/Checkbox'
import { DefinitionList } from '../../ui/DefinitionList/DefinitionList'
import { StatusPill, type StatusPillState } from '../../ui/StatusPill/StatusPill'
import { resolveBillingLocale } from './billingMessages'
import {
  boostVipCopy,
  computeCommunityVatQuote,
  evaluateDac7Status,
  SUPPORTED_BILLING_COUNTRIES,
} from './boostVipMessages'

export type ConnectOnboardingState =
  | 'intent_recorded'
  | 'account_created'
  | 'onboarding_link_issued'
  | 'restricted'
  | 'active'
  | 'outcome_unknown'
  | 'disabled'

export interface Dac7QuarterView {
  quarter: 'Q1' | 'Q2' | 'Q3' | 'Q4'
  transactionCount: number
  netConsiderationMinor: number
}

export interface Dac7CreatorSummaryView {
  reportingYear: number
  transactionCount: number
  netConsiderationMinor: number
  platformFeesMinor: number
  taxesWithheldMinor: number
  tinSealed: boolean
  reportable?: boolean | undefined
  quarters?: readonly Dac7QuarterView[] | undefined
}

export interface VipTierConfigDraft {
  id?: string | undefined
  name: string
  priceExclVatMinor: number
  grantedRoleName: string
  gatedChannels: readonly string[]
}

export interface PersistedVipTierOffer extends VipTierConfigDraft {
  id: string
}

export interface VipPassCheckoutIntent {
  tierId?: string | undefined
  tierName: string
  buyerCountry: string
  grossExclVatMinor: number
  vatRateBp: number
  vatMinor: number
  totalInclVatMinor: number
  applicationFeeMinor: number
  creatorNetMinor: number
  withdrawalWaiverAccepted: boolean
  withdrawalWaiverAt: string
  withdrawalWaiverStatement: string
}

export interface VipMonetizationPanelProps {
  connectState?: ConnectOnboardingState | undefined
  stripeConnectAccountId?: string | null | undefined
  platformFeeBps?: number | undefined
  negativeBalanceMinor?: number | undefined
  initialTier?: VipTierConfigDraft | undefined
  /**
   * Authoritative persisted VIP tier loaded from Core.
   * - `undefined`: standalone preview/test mode using `initialTier`.
   * - `null`: live workspace with no persisted VIP tier saved yet (blocks member checkout).
   * - object: binds member pass offer, VAT quote, and checkout strictly to this persisted tier.
   */
  persistedTier?: PersistedVipTierOffer | null | undefined
  canSaveVipTier?: boolean | undefined
  dac7Summary?: Dac7CreatorSummaryView | null | undefined
  dac7Unavailable?: boolean | undefined
  overviewLoadFailed?: boolean | undefined
  busyAction?: 'connect' | 'save-tier' | 'checkout' | 'dac7' | null | undefined
  actionError?: string | null | undefined
  defaultBuyerCountry?: string | undefined
  onResumeConnectOnboarding?: (() => void) | undefined
  onSaveVipTier?: ((tier: VipTierConfigDraft) => void) | undefined
  onStartVipCheckout?: ((intent: VipPassCheckoutIntent) => void) | undefined
  onDownloadDac7Report?: ((format: 'json' | 'xml') => void) | undefined
}

const DEFAULT_TIER: VipTierConfigDraft = {
  name: 'VIP Backstage Pass',
  priceExclVatMinor: 1000,
  grantedRoleName: 'vip-member',
  gatedChannels: ['vip-lounge', 'vip-stage-audio'],
}

const DEFAULT_DAC7: Dac7CreatorSummaryView = {
  reportingYear: 2026,
  transactionCount: 0,
  netConsiderationMinor: 0,
  platformFeesMinor: 0,
  taxesWithheldMinor: 0,
  tinSealed: false,
}

export function VipMonetizationPanel({
  connectState = 'intent_recorded',
  stripeConnectAccountId = null,
  platformFeeBps = 1000,
  negativeBalanceMinor = 0,
  initialTier = DEFAULT_TIER,
  persistedTier,
  canSaveVipTier = true,
  dac7Summary,
  dac7Unavailable = false,
  overviewLoadFailed = false,
  busyAction = null,
  actionError = null,
  defaultBuyerCountry = 'FR',
  onResumeConnectOnboarding,
  onSaveVipTier,
  onStartVipCheckout,
  onDownloadDac7Report,
}: VipMonetizationPanelProps) {
  const { i18n } = useTranslation()
  const locale = resolveBillingLocale(i18n.resolvedLanguage)
  const copy = boostVipCopy(i18n.resolvedLanguage)

  const tierNameId = useId()
  const tierPriceId = useId()
  const buyerCountryId = useId()

  const seededTier = persistedTier ?? initialTier
  const [tierName, setTierName] = useState<string>(seededTier.name ?? '')
  const [tierPriceMinor, setTierPriceMinor] = useState<number>(seededTier.priceExclVatMinor ?? 100)
  const [buyerCountry, setBuyerCountry] = useState<string>(defaultBuyerCountry.toUpperCase())
  const [waiverAccepted, setWaiverAccepted] = useState<boolean>(false)
  const [waiverAt, setWaiverAt] = useState<string | null>(null)

  const draftPriceInt = Number.isFinite(tierPriceMinor) ? Math.trunc(tierPriceMinor) : 0
  const isDraftPriceValid = Number.isInteger(draftPriceInt) && draftPriceInt >= 1
  const validDraftNetMinor = Math.max(1, draftPriceInt)
  // Authoritative member-pass pricing: when wired to Core (`persistedTier !== undefined`),
  // always quote and charge the persisted server tier — never unsaved draft edits, and
  // preserve sub-100-cent persisted prices without clamping them up to 100.
  const hasPersistedConstraint = persistedTier !== undefined
  const activeOfferTier: VipTierConfigDraft | null = hasPersistedConstraint
    ? persistedTier
    : {
        name: tierName.trim() || initialTier.name,
        priceExclVatMinor: validDraftNetMinor,
        grantedRoleName: initialTier.grantedRoleName,
        gatedChannels: initialTier.gatedChannels,
      }
  const hasUnsavedTierEdits =
    persistedTier != null &&
    (tierName.trim() !== persistedTier.name ||
      validDraftNetMinor !== persistedTier.priceExclVatMinor)

  const quoteNetMinor =
    persistedTier != null
      ? Math.max(1, Math.trunc(persistedTier.priceExclVatMinor))
      : Math.max(100, Math.trunc(activeOfferTier?.priceExclVatMinor ?? 100))
  const quote = computeCommunityVatQuote({
    netMinor: quoteNetMinor,
    country: buyerCountry,
    customerKind: 'b2c',
  })
  const platformFeeMinor = Math.floor((quote.netMinor * platformFeeBps) / 10_000)
  const creatorNetMinor = quote.netMinor - platformFeeMinor

  const resolvedDac7: Dac7CreatorSummaryView | null = dac7Unavailable
    ? null
    : dac7Summary === null
      ? null
      : (dac7Summary ?? DEFAULT_DAC7)
  const dac7Reportable =
    resolvedDac7 === null
      ? null
      : typeof resolvedDac7.reportable === 'boolean'
        ? resolvedDac7.reportable
        : evaluateDac7Status({
            transactionCount: resolvedDac7.transactionCount,
            netConsiderationMinor: resolvedDac7.netConsiderationMinor,
          }).reportable

  const connectPillState: StatusPillState =
    connectState === 'active'
      ? 'success'
      : connectState === 'restricted' || connectState === 'outcome_unknown'
        ? 'warning'
        : 'neutral'

  const isBusy = busyAction !== null
  const canAcceptCharges = connectState === 'active'
  const canCheckout =
    canAcceptCharges && activeOfferTier !== null && waiverAccepted && waiverAt !== null && !isBusy

  function handleWaiverChange(checked: boolean | 'indeterminate') {
    const next = checked === true
    setWaiverAccepted(next)
    setWaiverAt(next ? new Date().toISOString() : null)
  }

  return (
    <Card>
      <CardHeader>
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex flex-col gap-1">
            <h3 className="text-md font-semibold text-c-ink">{copy.voletBTitle}</h3>
            <p className="text-xs text-c-ink-3">{copy.voletBSubtitle}</p>
          </div>
          <StatusPill state="neutral">{copy.webCheckoutBadge}</StatusPill>
        </div>
      </CardHeader>

      <CardBody className="flex flex-col gap-4">
        {actionError ? (
          <p
            role="alert"
            data-testid="vip-monetization-error"
            className="rounded-md border border-c-bad/40 bg-c-bad-soft p-2 text-xs text-c-bad-ink"
          >
            {actionError}
          </p>
        ) : null}
        <section
          aria-label={copy.connectStatusLabel}
          className="flex flex-col gap-2 rounded-md border border-c-border-soft bg-c-sunken p-3"
        >
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-col gap-1">
              <span className="text-xs font-semibold text-c-ink-3">{copy.connectStatusLabel}</span>
              {stripeConnectAccountId ? (
                <span className="font-mono text-xs text-c-ink-2">{stripeConnectAccountId}</span>
              ) : null}
            </div>
            <StatusPill state={connectPillState}>{copy.connectStates[connectState]}</StatusPill>
          </div>

          {connectState === 'outcome_unknown' ? (
            <p className="rounded-md border border-c-border bg-c-warn-soft p-2 text-xs text-c-warn-ink">
              {copy.connectOutcomeUnknownWarning}
            </p>
          ) : null}

          {negativeBalanceMinor > 0 ? (
            <p className="rounded-md border border-c-border bg-c-bad-soft p-2 font-mono text-xs text-c-bad-ink">
              {copy.negativeBalanceWarning(
                formatMoney({ amount_minor: negativeBalanceMinor, currency: 'EUR' }, locale)
              )}
            </p>
          ) : null}

          {connectState !== 'active' ? (
            <div className="flex justify-end">
              <Button
                variant="secondary"
                disabled={
                  connectState === 'outcome_unknown' || connectState === 'disabled' || isBusy
                }
                onClick={() => onResumeConnectOnboarding?.()}
              >
                {copy.connectResumeCta}
              </Button>
            </div>
          ) : null}
        </section>

        <section
          aria-label={copy.tierConfigTitle}
          className="flex flex-col gap-3 rounded-md border border-c-border-soft bg-c-sunken p-3"
        >
          <h4 className="text-xs font-semibold text-c-ink-3">{copy.tierConfigTitle}</h4>
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div className="flex flex-col gap-1">
              <label htmlFor={tierNameId} className="text-xs font-medium text-c-ink-2">
                {copy.tierNameLabel}
              </label>
              <input
                id={tierNameId}
                type="text"
                value={tierName}
                onChange={(e) => setTierName(e.target.value)}
                className="rounded-md border border-c-border-input bg-c-surface p-2 text-sm text-c-ink"
              />
            </div>

            <div className="flex flex-col gap-1">
              <label htmlFor={tierPriceId} className="text-xs font-medium text-c-ink-2">
                {copy.tierPriceLabel}
              </label>
              <input
                id={tierPriceId}
                type="number"
                min={1}
                step={50}
                value={tierPriceMinor}
                onChange={(e) => setTierPriceMinor(Number(e.target.value))}
                className="rounded-md border border-c-border-input bg-c-surface p-2 font-mono text-sm text-c-ink"
              />
            </div>
          </div>

          <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-c-ink-3">
            <span>
              {copy.tierRoleLabel}:{' '}
              <strong className="font-mono text-c-ink">{seededTier.grantedRoleName}</strong>
            </span>
            <span>
              {copy.tierChannelsLabel}:{' '}
              <strong className="font-mono text-c-ink">
                {seededTier.gatedChannels.join(', ')}
              </strong>
            </span>
          </div>

          {!canSaveVipTier ? (
            <p
              data-testid="vip-tier-scope-required"
              className="rounded-md border border-c-border bg-c-surface p-2 text-xs text-c-ink-2"
            >
              {copy.errSaveTierMissingScope}
            </p>
          ) : null}

          <div className="flex justify-end">
            <Button
              variant="secondary"
              disabled={
                !canAcceptCharges ||
                !canSaveVipTier ||
                !isDraftPriceValid ||
                tierName.trim().length === 0 ||
                isBusy
              }
              onClick={() =>
                onSaveVipTier?.({
                  ...(persistedTier?.id ? { id: persistedTier.id } : {}),
                  name: tierName.trim(),
                  priceExclVatMinor: validDraftNetMinor,
                  grantedRoleName: seededTier.grantedRoleName,
                  gatedChannels: seededTier.gatedChannels,
                })
              }
            >
              {copy.saveTierCta}
            </Button>
          </div>
        </section>

        <section
          aria-label={copy.memberPassTitle}
          className="flex flex-col gap-3 rounded-md border border-c-border-soft bg-c-sunken p-3"
        >
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h4 className="text-xs font-semibold text-c-ink-3">
              {copy.memberPassTitle}
              {activeOfferTier ? ` · ${activeOfferTier.name}` : ''}
            </h4>
            <StatusPill state="neutral">{copy.regimeLabels[quote.regimeCode]}</StatusPill>
          </div>

          {activeOfferTier === null && !overviewLoadFailed ? (
            <p
              data-testid="vip-persisted-tier-required"
              className="rounded-md border border-c-border bg-c-surface p-2 text-xs text-c-ink-2"
            >
              {copy.persistedTierRequired}
            </p>
          ) : null}

          {hasUnsavedTierEdits ? (
            <p
              data-testid="vip-unsaved-tier-notice"
              className="rounded-md border border-c-border bg-c-warn-soft p-2 text-xs text-c-warn-ink"
            >
              {copy.unsavedTierNotice}
            </p>
          ) : null}

          <div className="flex flex-col gap-1">
            <label htmlFor={buyerCountryId} className="text-xs font-medium text-c-ink-2">
              {copy.countryLabel}
            </label>
            <select
              id={buyerCountryId}
              value={buyerCountry}
              onChange={(e) => setBuyerCountry(e.target.value)}
              className="rounded-md border border-c-border-input bg-c-surface p-2 text-sm text-c-ink"
            >
              {SUPPORTED_BILLING_COUNTRIES.map((code) => (
                <option key={code} value={code}>
                  {code}
                </option>
              ))}
            </select>
          </div>

          <DefinitionList
            items={[
              {
                term: copy.netExclVat,
                description: (
                  <span className="font-mono tabular-nums">
                    {formatMoney({ amount_minor: quote.netMinor, currency: 'EUR' }, locale)}
                  </span>
                ),
              },
              {
                term: copy.vatLine(formatPercent(quote.vatRateBp / 100, locale)),
                description: (
                  <span className="font-mono tabular-nums">
                    {formatMoney({ amount_minor: quote.vatMinor, currency: 'EUR' }, locale)}
                  </span>
                ),
              },
              {
                term: copy.totalInclVat,
                description: (
                  <span className="font-mono font-semibold text-c-ink tabular-nums">
                    {formatMoney({ amount_minor: quote.grossMinor, currency: 'EUR' }, locale)}
                  </span>
                ),
              },
              {
                term: `${copy.platformFeeLabel} (${formatPercent(platformFeeBps / 100, locale)})`,
                description: (
                  <span className="font-mono text-c-ink-2 tabular-nums">
                    {formatMoney({ amount_minor: platformFeeMinor, currency: 'EUR' }, locale)}
                  </span>
                ),
              },
              {
                term: copy.creatorNetLabel,
                description: (
                  <span className="font-mono font-medium text-c-ok-ink tabular-nums">
                    {formatMoney({ amount_minor: creatorNetMinor, currency: 'EUR' }, locale)}
                  </span>
                ),
              },
            ]}
          />

          {quote.legalMention ? <p className="text-xs text-c-ink-3">{quote.legalMention}</p> : null}

          <Checkbox
            checked={waiverAccepted}
            onCheckedChange={handleWaiverChange}
            label={copy.waiverLabel}
            help={copy.waiverHelp}
          />

          <div className="flex justify-end">
            <Button
              disabled={!canCheckout}
              onClick={() => {
                if (!waiverAccepted || waiverAt === null || activeOfferTier === null) return
                onStartVipCheckout?.({
                  ...(persistedTier?.id ? { tierId: persistedTier.id } : {}),
                  tierName: activeOfferTier.name,
                  buyerCountry,
                  grossExclVatMinor: quote.netMinor,
                  vatRateBp: quote.vatRateBp,
                  vatMinor: quote.vatMinor,
                  totalInclVatMinor: quote.grossMinor,
                  applicationFeeMinor: platformFeeMinor,
                  creatorNetMinor,
                  withdrawalWaiverAccepted: true,
                  withdrawalWaiverAt: waiverAt,
                  withdrawalWaiverStatement: copy.waiverLabel,
                })
              }}
            >
              {copy.vipCheckoutCta}
            </Button>
          </div>
        </section>

        <section
          aria-label={copy.dac7Title}
          className="flex flex-col gap-3 border-t border-c-border-soft pt-3"
        >
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-col gap-1">
              <h4 className="text-xs font-semibold text-c-ink">
                {copy.dac7Title}
                {resolvedDac7 !== null ? ` · ${resolvedDac7.reportingYear}` : ''}
              </h4>
              <p className="text-xs text-c-ink-3">{copy.dac7Subtitle}</p>
            </div>
            {resolvedDac7 !== null && dac7Reportable !== null ? (
              <div className="flex flex-wrap items-center gap-2">
                <StatusPill state={resolvedDac7.tinSealed ? 'success' : 'warning'}>
                  {resolvedDac7.tinSealed ? copy.dac7TinSealedBadge : copy.dac7TinMissingBadge}
                </StatusPill>
                <StatusPill state={dac7Reportable ? 'info' : 'neutral'}>
                  {dac7Reportable ? copy.dac7ReportableBadge : copy.dac7BelowThresholdBadge}
                </StatusPill>
              </div>
            ) : null}
          </div>

          {resolvedDac7 === null ? (
            <p
              role="status"
              data-testid="dac7-unavailable"
              className="rounded-md border border-c-border-soft bg-c-sunken p-2 text-xs text-c-ink-2"
            >
              {copy.dac7Unavailable}
            </p>
          ) : (
            <>
              <DefinitionList
                items={[
                  {
                    term: copy.dac7TransactionsLabel,
                    description: (
                      <span className="font-mono tabular-nums">
                        {resolvedDac7.transactionCount} / 30
                      </span>
                    ),
                  },
                  {
                    term: copy.dac7ConsiderationLabel,
                    description: (
                      <span className="font-mono tabular-nums">
                        {formatMoney(
                          { amount_minor: resolvedDac7.netConsiderationMinor, currency: 'EUR' },
                          locale
                        )}
                      </span>
                    ),
                  },
                  {
                    term: copy.dac7FeesLabel,
                    description: (
                      <span className="font-mono tabular-nums">
                        {formatMoney(
                          { amount_minor: resolvedDac7.platformFeesMinor, currency: 'EUR' },
                          locale
                        )}
                      </span>
                    ),
                  },
                  {
                    term: copy.dac7TaxesLabel,
                    description: (
                      <span className="font-mono tabular-nums">
                        {formatMoney(
                          { amount_minor: resolvedDac7.taxesWithheldMinor, currency: 'EUR' },
                          locale
                        )}
                      </span>
                    ),
                  },
                ]}
              />

              {resolvedDac7.quarters && resolvedDac7.quarters.length > 0 ? (
                <ul className="grid grid-cols-2 gap-2 sm:grid-cols-4">
                  {resolvedDac7.quarters.map((q) => (
                    <li
                      key={q.quarter}
                      className="rounded-md border border-c-border-soft bg-c-sunken p-2 font-mono text-xs text-c-ink-2 tabular-nums"
                    >
                      <span className="font-semibold text-c-ink">{q.quarter}</span> ·{' '}
                      {q.transactionCount} tx ·{' '}
                      {formatMoney(
                        { amount_minor: q.netConsiderationMinor, currency: 'EUR' },
                        locale
                      )}
                    </li>
                  ))}
                </ul>
              ) : null}
            </>
          )}

          <div className="flex flex-wrap justify-end gap-2">
            <Button
              variant="secondary"
              disabled={isBusy}
              onClick={() => onDownloadDac7Report?.('json')}
            >
              {copy.dac7DownloadJsonCta}
            </Button>
            <Button
              variant="secondary"
              disabled={isBusy}
              onClick={() => onDownloadDac7Report?.('xml')}
            >
              {copy.dac7DownloadXmlCta}
            </Button>
          </div>
        </section>
      </CardBody>
    </Card>
  )
}
