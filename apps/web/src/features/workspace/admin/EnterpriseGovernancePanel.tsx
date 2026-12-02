import { useEffect, useId, useRef, useState, type ReactNode } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useTranslation } from 'react-i18next'
import { Button } from '../../../ui/Button/Button'
import { CopyableField } from '../../../ui/CopyableField/CopyableField'
import * as api from './enterpriseGovernanceApi'
import { enterpriseGovernanceCopy } from './enterpriseGovernanceMessages'

const INPUT =
  'min-h-[44px] w-full rounded-md border border-c-border bg-c-surface px-3 py-2 text-sm text-c-ink focus-visible:ring focus-visible:outline-hidden'
const CARD = 'flex flex-col gap-4 rounded-lg border border-c-border bg-c-surface p-5'
type Copy = ReturnType<typeof enterpriseGovernanceCopy>

function Field({ label, children }: { label: string; children: ReactNode }) {
  return (
    <label className="flex flex-col gap-2 text-sm text-c-ink-2">
      <span>{label}</span>
      {children}
    </label>
  )
}
function CopyValue({ label, value, copy }: { label: string; value: string; copy: Copy }) {
  const [copied, setCopied] = useState(false)
  const [failed, setFailed] = useState(false)
  return (
    <div>
      <CopyableField
        label={label}
        value={value}
        status={copied ? 'copied' : 'idle'}
        copyLabel={copy.copy}
        copiedLabel={copy.copied}
        copyAccessibleLabel={`${copy.copy} ${label}`}
        onCopy={() => {
          void Promise.resolve()
            .then(() => navigator.clipboard.writeText(value))
            .then(
              () => {
                setCopied(true)
                setFailed(false)
              },
              () => setFailed(true)
            )
        }}
      />
      {failed && <p role="alert">{copy.error}</p>}
    </div>
  )
}
function QueryState({
  pending,
  error,
  retry,
  copy,
}: {
  pending: boolean
  error: boolean
  retry: () => void
  copy: Copy
}) {
  if (pending) return <p role="status">{copy.loading}</p>
  if (error)
    return (
      <div role="alert">
        <p>{copy.error}</p>
        <Button variant="secondary" onClick={retry}>
          {copy.retry}
        </Button>
      </div>
    )
  return null
}

function SamlPanel({ org, copy }: { org: string; copy: Copy }) {
  const client = useQueryClient()
  const key = ['enterprise', org, 'providers'] as const
  const providers = useQuery({
    queryKey: key,
    queryFn: ({ signal }) => api.listProviders(org, signal),
    retry: false,
  })
  const [domain, setDomain] = useState('')
  const [challenge, setChallenge] = useState<api.DomainChallenge | null>(null)
  const [verified, setVerified] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(false)
  const [saved, setSaved] = useState(false)
  const [form, setForm] = useState({
    idp_id: '',
    idp_entity_id: '',
    idp_sso_url: '',
    public_key_pem: '',
    domains: '',
  })
  async function run(action: () => Promise<void>) {
    setBusy(true)
    setError(false)
    try {
      await action()
    } catch {
      setError(true)
    } finally {
      setBusy(false)
    }
  }
  return (
    <div className="flex flex-col gap-5">
      <CopyValue
        label={copy.metadata}
        value={api.enterpriseUrl(`${api.samlPath(org)}/metadata`)}
        copy={copy}
      />
      <CopyValue
        label={copy.acs}
        value={api.enterpriseUrl(`${api.samlPath(org)}/acs`)}
        copy={copy}
      />
      <form
        className={CARD}
        onSubmit={(event) => {
          event.preventDefault()
          void run(async () => {
            setChallenge(null)
            setVerified(false)
            setChallenge(await api.issueDomainChallenge(org, domain.trim()))
          })
        }}
      >
        <Field label={copy.domain}>
          <input
            className={INPUT}
            required
            value={domain}
            onChange={(event) => {
              setDomain(event.target.value)
              setChallenge(null)
              setVerified(false)
            }}
          />
        </Field>
        <Button type="submit" disabled={busy}>
          {copy.issueChallenge}
        </Button>
        {challenge && (
          <>
            <CopyValue label={copy.dnsName} value={challenge.dns_record_name} copy={copy} />
            <CopyValue label={copy.dnsValue} value={challenge.txt_value} copy={copy} />
            <Button
              type="button"
              variant="secondary"
              disabled={busy}
              onClick={() =>
                void run(async () => {
                  await api.verifyDomain(org, challenge.domain)
                  setVerified(true)
                })
              }
            >
              {copy.verifyDomain}
            </Button>
          </>
        )}
        {verified && (
          <p role="status" className="text-c-ok-ink">
            {copy.verified}
          </p>
        )}
      </form>
      <section className={CARD} aria-label={copy.providers}>
        <h3 className="font-semibold text-c-ink">{copy.providers}</h3>
        <QueryState
          pending={providers.isPending}
          error={providers.isError}
          retry={() => void providers.refetch()}
          copy={copy}
        />
        {providers.data?.length === 0 && <p className="text-sm text-c-ink-2">{copy.noProviders}</p>}
        <ul className="flex flex-col gap-2">
          {providers.data?.map((provider) => (
            <li key={provider.idp_id} className="rounded-md bg-c-muted p-3 text-sm text-c-ink">
              <strong>{provider.idp_id}</strong>
              <p className="break-all">{provider.idp_entity_id}</p>
              <p>{provider.verified_domains.join(', ')}</p>
            </li>
          ))}
        </ul>
        <form
          className="flex flex-col gap-4"
          onSubmit={(event) => {
            event.preventDefault()
            void run(async () => {
              setSaved(false)
              await api.registerProvider(org, {
                idp_id: form.idp_id.trim(),
                idp_entity_id: form.idp_entity_id.trim(),
                idp_sso_url: form.idp_sso_url.trim(),
                public_key_pem: form.public_key_pem,
                verified_domains: form.domains
                  .split(',')
                  .map((d) => d.trim())
                  .filter(Boolean),
              })
              setSaved(true)
              await client.invalidateQueries({ queryKey: key })
            })
          }}
        >
          <Field label={copy.providerId}>
            <input
              className={INPUT}
              required
              maxLength={128}
              value={form.idp_id}
              onChange={(event) => setForm({ ...form, idp_id: event.target.value })}
            />
          </Field>
          <Field label={copy.entityId}>
            <input
              className={INPUT}
              required
              value={form.idp_entity_id}
              onChange={(event) => setForm({ ...form, idp_entity_id: event.target.value })}
            />
          </Field>
          <Field label={copy.ssoUrl}>
            <input
              className={INPUT}
              type="url"
              required
              value={form.idp_sso_url}
              onChange={(event) => setForm({ ...form, idp_sso_url: event.target.value })}
            />
          </Field>
          <Field label={copy.certificate}>
            <textarea
              className={INPUT}
              required
              rows={5}
              value={form.public_key_pem}
              onChange={(event) => setForm({ ...form, public_key_pem: event.target.value })}
            />
          </Field>
          <Field label={copy.domains}>
            <input
              className={INPUT}
              required
              value={form.domains}
              onChange={(event) => setForm({ ...form, domains: event.target.value })}
            />
          </Field>
          <Button type="submit" disabled={busy}>
            {copy.register}
          </Button>
          {saved && <p role="status">{copy.providerSaved}</p>}
        </form>
      </section>
      {error && (
        <p role="alert" className="text-c-bad-ink">
          {copy.error}
        </p>
      )}
    </div>
  )
}

function ScimPanel({ org, copy }: { org: string; copy: Copy }) {
  const client = useQueryClient()
  const key = ['enterprise', org, 'tokens'] as const
  const tokens = useQuery({
    queryKey: key,
    queryFn: ({ signal }) => api.listScimTokens(org, signal),
    retry: false,
  })
  const [description, setDescription] = useState('')
  const [ttl, setTtl] = useState(30)
  const [scopes, setScopes] = useState<string[]>([])
  // The plaintext secret stays outside the query cache and is discarded on tab/tenant changes.
  const [secret, setSecret] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(false)
  async function revoke(id: string) {
    setBusy(true)
    setError(false)
    setSecret(null)
    try {
      await api.revokeScimToken(org, id)
      await client.invalidateQueries({ queryKey: key })
    } catch {
      setError(true)
    } finally {
      setBusy(false)
    }
  }
  return (
    <div className="flex flex-col gap-5">
      <CopyValue label={copy.scimBase} value={api.enterpriseUrl(api.scimPath(org))} copy={copy} />
      <section className={CARD} aria-label={copy.tokens}>
        <h3 className="font-semibold text-c-ink">{copy.tokens}</h3>
        <QueryState
          pending={tokens.isPending}
          error={tokens.isError}
          retry={() => void tokens.refetch()}
          copy={copy}
        />
        {tokens.data?.length === 0 && <p>{copy.noTokens}</p>}
        <ul className="flex flex-col gap-3">
          {tokens.data?.map((token) => (
            <li
              key={token.token_id}
              className="flex flex-wrap items-center gap-3 rounded-md bg-c-muted p-3 text-sm text-c-ink"
            >
              <div className="min-w-0 flex-1">
                <p>{token.description || token.token_id}</p>
                <p className="break-all text-c-ink-2">{token.scopes.join(', ')}</p>
                <p>
                  {token.revoked_at ? copy.revoked : copy.active} · {copy.expires}:{' '}
                  {token.expires_at ?? copy.noExpiry}
                </p>
              </div>
              {!token.revoked_at && (
                <Button
                  variant="secondary"
                  disabled={busy}
                  aria-label={`${copy.revoke} ${token.description || token.token_id}`}
                  onClick={() => void revoke(token.token_id)}
                >
                  {copy.revoke}
                </Button>
              )}
            </li>
          ))}
        </ul>
      </section>
      <form
        className={CARD}
        onSubmit={(event) => {
          event.preventDefault()
          setBusy(true)
          setError(false)
          setSecret(null)
          void api
            .issueScimToken(org, { description: description.trim(), scopes, expires_in_days: ttl })
            .then(async (result) => {
              setSecret(result.token)
              await client.invalidateQueries({ queryKey: key })
            })
            .catch(() => setError(true))
            .finally(() => setBusy(false))
        }}
      >
        <Field label={copy.description}>
          <input
            className={INPUT}
            maxLength={255}
            required
            value={description}
            onChange={(event) => setDescription(event.target.value)}
          />
        </Field>
        <fieldset className="flex flex-col gap-2">
          <legend className="mb-2 text-sm text-c-ink-2">{copy.scopes}</legend>
          {api.SCIM_SCOPES.map((scope) => (
            <label key={scope} className="flex min-h-[44px] items-center gap-2 text-sm text-c-ink">
              <input
                type="checkbox"
                checked={scopes.includes(scope)}
                onChange={(event) =>
                  setScopes(
                    event.target.checked ? [...scopes, scope] : scopes.filter((s) => s !== scope)
                  )
                }
              />
              {scope}
            </label>
          ))}
        </fieldset>
        <Field label={copy.ttl}>
          <input
            className={INPUT}
            type="number"
            required
            min={1}
            max={365}
            step={1}
            value={ttl}
            onChange={(event) => setTtl(Number(event.target.value))}
          />
        </Field>
        <Button type="submit" disabled={busy || scopes.length === 0}>
          {copy.issueToken}
        </Button>
      </form>
      {secret && (
        <div role="status" className={CARD}>
          <p>{copy.tokenOnce}</p>
          <CopyValue label={copy.tokens} value={secret} copy={copy} />
          <Button variant="secondary" onClick={() => setSecret(null)}>
            {copy.dismissToken}
          </Button>
        </div>
      )}
      {error && (
        <p role="alert" className="text-c-bad-ink">
          {copy.error}
        </p>
      )}
    </div>
  )
}

function SiemPanel({ org, role, copy }: { org: string; role: string; copy: Copy }) {
  const id = useId()
  const [options, setOptions] = useState<api.ExportOptions>({
    framework: 'SOC2',
    format: 'ndjson',
    signing_algorithm: 'ed25519',
    redact_pii: true,
  })
  const [download, setDownload] = useState<{ filename: string; url: string } | null>(null)
  const downloadUrl = useRef<string | null>(null)
  const live = useRef(true)
  useEffect(() => {
    live.current = true
    return () => {
      live.current = false
      if (downloadUrl.current) URL.revokeObjectURL(downloadUrl.current)
    }
  }, [])
  const [input, setInput] = useState('')
  const [result, setResult] = useState<boolean | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(false)
  return (
    <div className="flex flex-col gap-5">
      <form
        className={CARD}
        onSubmit={(event) => {
          event.preventDefault()
          setBusy(true)
          setError(false)
          setDownload(null)
          if (downloadUrl.current) URL.revokeObjectURL(downloadUrl.current)
          downloadUrl.current = null
          void api
            .exportAudit(org, {
              ...options,
              redact_pii: role === 'org_owner' ? options.redact_pii : true,
            })
            .then((bundle) => {
              if (!live.current) return
              // Keep the manifest alongside the payload so downloads can be independently verified.
              const url = URL.createObjectURL(
                new Blob([JSON.stringify(bundle, null, 2)], { type: 'application/json' })
              )
              downloadUrl.current = url
              setDownload({
                url,
                filename: `audit-${bundle.bundle_id.replace(/[^A-Za-z0-9_-]/g, '')}.json`,
              })
            })
            .catch(() => setError(true))
            .finally(() => setBusy(false))
        }}
      >
        <Field label={copy.framework}>
          <select
            className={INPUT}
            value={options.framework}
            onChange={(event) =>
              setOptions({
                ...options,
                framework: event.target.value as api.ExportOptions['framework'],
              })
            }
          >
            {['SOC2', 'ISO27001', 'GDPR', 'HIPAA'].map((f) => (
              <option key={f}>{f}</option>
            ))}
          </select>
        </Field>
        <Field label={copy.format}>
          <select
            className={INPUT}
            value={options.format}
            onChange={(event) =>
              setOptions({ ...options, format: event.target.value as api.ExportOptions['format'] })
            }
          >
            {['ndjson', 'csv'].map((f) => (
              <option key={f}>{f}</option>
            ))}
          </select>
        </Field>
        <Field label={copy.algorithm}>
          <select
            className={INPUT}
            value={options.signing_algorithm}
            onChange={(event) =>
              setOptions({
                ...options,
                signing_algorithm: event.target.value as api.ExportOptions['signing_algorithm'],
              })
            }
          >
            {['ed25519', 'hmac-sha256'].map((f) => (
              <option key={f}>{f}</option>
            ))}
          </select>
        </Field>
        <label className="flex min-h-[44px] items-center gap-2 text-sm text-c-ink">
          <input
            role="switch"
            type="checkbox"
            aria-describedby={`${id}-redact-hint`}
            checked={role !== 'org_owner' || options.redact_pii}
            disabled={role !== 'org_owner'}
            onChange={(event) => setOptions({ ...options, redact_pii: event.target.checked })}
          />
          {copy.redact}
        </label>
        <p id={`${id}-redact-hint`} className="text-xs text-c-ink-2">
          {copy.redactHint}
        </p>
        <Button type="submit" disabled={busy}>
          {copy.export}
        </Button>
        {download && (
          <a
            className="inline-flex min-h-[44px] items-center rounded-md px-3 py-2 text-sm font-medium text-c-accent-ink hover:underline focus-visible:ring"
            href={download.url}
            download={download.filename}
          >
            {copy.download}
          </a>
        )}
      </form>
      <form
        className={CARD}
        onSubmit={(event) => {
          event.preventDefault()
          setBusy(true)
          setError(false)
          setResult(null)
          void api
            .verifyAudit(org, input)
            .then(setResult)
            .catch(() => setError(true))
            .finally(() => setBusy(false))
        }}
      >
        <Field label={copy.bundle}>
          <textarea
            className={INPUT}
            rows={8}
            required
            maxLength={2000000}
            value={input}
            onChange={(event) => {
              setInput(event.target.value)
              setResult(null)
            }}
          />
        </Field>
        <Button type="submit" disabled={busy}>
          {copy.verify}
        </Button>
        {result !== null && (
          <p
            role={result ? 'status' : 'alert'}
            className={result ? 'text-c-ok-ink' : 'text-c-bad-ink'}
          >
            {result ? copy.verifiedBundle : copy.invalidBundle}
          </p>
        )}
      </form>
      {error && (
        <p role="alert" className="text-c-bad-ink">
          {copy.error}
        </p>
      )}
    </div>
  )
}

function EnabledPanel({ org, role, copy }: { org: string; role: string; copy: Copy }) {
  const id = useId()
  const tabs = ['saml', 'scim', 'siem'] as const
  type Tab = (typeof tabs)[number]
  const [active, setActive] = useState<Tab>('saml')
  const triggers = useRef<Partial<Record<Tab, HTMLButtonElement | null>>>({})
  return (
    <div className="flex flex-col gap-5">
      <div
        role="tablist"
        aria-label={copy.title}
        className="flex flex-wrap gap-2 border-b border-c-border pb-3"
      >
        {tabs.map((tab, index) => (
          <button
            key={tab}
            type="button"
            role="tab"
            id={`${id}-${tab}-tab`}
            aria-controls={`${id}-${tab}-panel`}
            aria-selected={active === tab}
            tabIndex={active === tab ? 0 : -1}
            ref={(element) => {
              triggers.current[tab] = element
            }}
            className="min-h-[44px] rounded-md px-4 py-2 text-sm text-c-ink-2 focus-visible:ring focus-visible:outline-hidden aria-selected:bg-c-muted aria-selected:text-c-ink"
            onClick={() => setActive(tab)}
            onKeyDown={(event) => {
              const nextIndex =
                event.key === 'ArrowRight'
                  ? (index + 1) % tabs.length
                  : event.key === 'ArrowLeft'
                    ? (index + tabs.length - 1) % tabs.length
                    : event.key === 'Home'
                      ? 0
                      : event.key === 'End'
                        ? tabs.length - 1
                        : null
              if (nextIndex === null) return
              event.preventDefault()
              const next = tabs[nextIndex]
              if (next) {
                setActive(next)
                triggers.current[next]?.focus()
              }
            }}
          >
            {copy[tab]}
          </button>
        ))}
      </div>
      {tabs.map((tab) => (
        <div
          key={tab}
          role="tabpanel"
          id={`${id}-${tab}-panel`}
          aria-labelledby={`${id}-${tab}-tab`}
          tabIndex={0}
          hidden={active !== tab}
        >
          {active === tab &&
            (tab === 'saml' ? (
              <SamlPanel org={org} copy={copy} />
            ) : tab === 'scim' ? (
              <ScimPanel org={org} copy={copy} />
            ) : (
              <SiemPanel org={org} role={role} copy={copy} />
            ))}
        </div>
      ))}
    </div>
  )
}

export function EnterpriseGovernancePanel({ org, role }: { org: string; role: string }) {
  const { i18n } = useTranslation()
  const copy = enterpriseGovernanceCopy(i18n.language)
  const canManage = role === 'org_owner' || role === 'org_admin'
  const status = useQuery({
    queryKey: ['enterprise', org, 'status'],
    queryFn: ({ signal }) => api.enterpriseStatus(signal),
    enabled: canManage,
    retry: false,
  })
  if (!canManage) return <p>{copy.restricted}</p>
  return (
    <section className="flex flex-col gap-5 text-c-ink" aria-label={copy.title}>
      <header>
        <h2 className="text-lg font-semibold">{copy.title}</h2>
        <p className="mt-2 text-sm text-c-ink-2">{copy.subtitle}</p>
      </header>
      <QueryState
        pending={status.isPending}
        error={status.isError}
        retry={() => void status.refetch()}
        copy={copy}
      />
      {status.data === false && (
        <div className={CARD}>
          <h3 className="font-semibold">{copy.community}</h3>
          <p className="text-sm text-c-ink-2">{copy.communityHint}</p>
        </div>
      )}
      {status.data === true && (
        <EnabledPanel key={`${org}:${role}`} org={org} role={role} copy={copy} />
      )}
    </section>
  )
}

export default EnterpriseGovernancePanel
