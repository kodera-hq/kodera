import { useEffect, useMemo, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Button } from '@/ui/Button/Button'
import { CopyableField } from '@/ui/CopyableField/CopyableField'
import {
  AGENT_SCOPES,
  agentPrincipalsTransport,
  demoAgentPrincipalsTransport,
  type AgentPrincipal,
  type AgentPrincipalsTransport,
  type AgentScope,
  type AutomationChannel,
} from './agentPrincipalsApi'
import { agentPrincipalsCopy } from './agentPrincipalsMessages'

const INPUT =
  'min-h-12 w-full rounded-md border border-c-border bg-c-surface px-3 py-2 text-sm text-c-ink focus-visible:ring focus-visible:outline-hidden'
const CARD = 'flex flex-col gap-4 rounded-lg border border-c-border bg-c-surface p-5'
interface PanelProps {
  organisationId?: string | undefined
  channels?: readonly AutomationChannel[] | undefined
  transport?: AgentPrincipalsTransport | undefined
}
export default function AgentPrincipalsPanel(props: PanelProps) {
  return <PanelContent key={props.organisationId ?? 'local'} {...props} />
}
function PanelContent({ organisationId, channels = [], transport }: PanelProps) {
  const { i18n } = useTranslation()
  const copy = agentPrincipalsCopy(i18n.resolvedLanguage)
  const api = useMemo(
    () =>
      transport ??
      (organisationId && navigator.onLine
        ? agentPrincipalsTransport(organisationId)
        : demoAgentPrincipalsTransport()),
    [organisationId, transport]
  )
  const [rows, setRows] = useState<AgentPrincipal[]>([])
  const [loading, setLoading] = useState(true)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(false)
  const [token, setToken] = useState<{ id: string; value: string } | null>(null)
  const [copied, setCopied] = useState(false)
  const [name, setName] = useState('')
  const [slug, setSlug] = useState('')
  const [description, setDescription] = useState('')
  const [scopes, setScopes] = useState<AgentScope[]>(['messages:write'])
  const [selected, setSelected] = useState<string[]>([])
  const [rate, setRate] = useState(60)
  useEffect(() => {
    let live = true
    void api.list().then(
      (data) => {
        if (live) {
          setRows(data)
          setLoading(false)
        }
      },
      () => {
        if (live) {
          setError(true)
          setLoading(false)
        }
      }
    )
    return () => {
      live = false
    }
  }, [api])
  async function run(action: () => Promise<void>) {
    setBusy(true)
    setError(false)
    try {
      await action()
      setRows(await api.list())
    } catch {
      setError(true)
    } finally {
      setBusy(false)
    }
  }
  function showToken(id: string, value: string) {
    setCopied(false)
    setToken({ id, value })
  }
  return (
    <section className="flex flex-col gap-5" aria-label={copy.title}>
      <h2 className="text-lg font-medium text-c-ink">{copy.title}</h2>
      <p className="text-sm text-c-ink-2">{copy.description}</p>
      {api.demo && (
        <p role="status" className="text-sm text-c-ink-2">
          {copy.demo}
        </p>
      )}
      {error && <p role="alert">{copy.error}</p>}
      <Button variant="secondary" disabled={busy} onClick={() => void run(async () => {})}>
        {copy.retry}
      </Button>
      {token && (
        <div className={CARD} role="status">
          <p>{copy.oneTime}</p>
          <CopyableField
            label={copy.token}
            value={token.value}
            status={copied ? 'copied' : 'idle'}
            copyLabel={copy.copy}
            copiedLabel={copy.copied}
            onCopy={() => {
              void navigator.clipboard.writeText(token.value).then(
                () => setCopied(true),
                () => setError(true)
              )
            }}
          />
          <Button variant="tertiary" onClick={() => setToken(null)}>
            {copy.dismiss}
          </Button>
        </div>
      )}
      <form
        className={CARD}
        aria-label={copy.create}
        onSubmit={(event) => {
          event.preventDefault()
          void run(async () => {
            setToken(null)
            const result = await api.create({
              slug,
              displayName: name,
              description,
              allowedScopes: scopes,
              allowedChannelIds: selected,
              rateLimitPerMinute: rate,
            })
            showToken(result.id, result.accessToken)
          })
        }}
      >
        <label className="text-sm text-c-ink-2">
          {copy.name}
          <input
            className={INPUT}
            required
            maxLength={80}
            value={name}
            onChange={(event) => setName(event.target.value)}
          />
        </label>
        <label className="text-sm text-c-ink-2">
          {copy.slug}
          <input
            className={`${INPUT} font-mono`}
            required
            pattern="[a-z0-9][a-z0-9-]{0,61}[a-z0-9]"
            maxLength={63}
            value={slug}
            onChange={(event) => setSlug(event.target.value)}
          />
        </label>
        <label className="text-sm text-c-ink-2">
          {copy.descriptionLabel}
          <input
            className={INPUT}
            maxLength={280}
            value={description}
            onChange={(event) => setDescription(event.target.value)}
          />
        </label>
        <fieldset className="flex flex-wrap gap-3">
          <legend className="text-sm text-c-ink-2">{copy.scopes}</legend>
          {AGENT_SCOPES.map((scope) => (
            <label key={scope} className="flex min-h-12 items-center gap-2 font-mono text-xs">
              <input
                type="checkbox"
                checked={scopes.includes(scope)}
                onChange={(event) =>
                  setScopes(
                    event.target.checked
                      ? [...scopes, scope]
                      : scopes.filter((item) => item !== scope)
                  )
                }
              />
              {scope}
            </label>
          ))}
        </fieldset>
        <fieldset className="flex flex-wrap gap-3">
          <legend className="text-sm text-c-ink-2">{copy.channels}</legend>
          {channels
            .filter((channel) => !channel.isConfidential)
            .map((channel) => (
              <label key={channel.id} className="flex min-h-12 items-center gap-2 text-sm">
                <input
                  type="checkbox"
                  checked={selected.includes(channel.id)}
                  onChange={(event) =>
                    setSelected(
                      event.target.checked
                        ? [...selected, channel.id]
                        : selected.filter((id) => id !== channel.id)
                    )
                  }
                />
                {channel.label}
              </label>
            ))}
        </fieldset>
        <label className="text-sm text-c-ink-2">
          {copy.rate}
          <input
            className={INPUT}
            required
            type="number"
            min={1}
            max={600}
            value={rate}
            onChange={(event) => setRate(event.target.valueAsNumber)}
          />
        </label>
        <Button
          type="submit"
          disabled={busy || scopes.length === 0 || selected.length === 0 || selected.length > 50}
        >
          {copy.create}
        </Button>
      </form>
      {loading ? (
        <p role="status">{copy.loading}</p>
      ) : rows.length === 0 ? (
        <p className="text-sm text-c-ink-2">{copy.empty}</p>
      ) : (
        <ul className="flex flex-col gap-3">
          {rows.map((row) => (
            <li className={CARD} key={row.id}>
              <div className="flex flex-wrap items-center justify-between gap-2">
                <h3 className="font-medium text-c-ink">
                  {row.displayName}{' '}
                  <span className="font-mono text-sm text-c-ink-2">{row.slug}</span>
                </h3>
                <span className="rounded-md bg-c-muted px-2 py-1 text-xs">
                  {row.revokedAt ? copy.revoked : copy.active}
                </span>
              </div>
              <p className="text-xs text-c-ink-2">
                {copy.sponsor}: <span className="font-mono">{row.sponsorMembershipId}</span>
              </p>
              <div className="flex flex-wrap gap-2">
                {row.allowedScopes.map((scope) => (
                  <span className="rounded-md bg-c-muted px-2 py-1 font-mono text-xs" key={scope}>
                    {scope}
                  </span>
                ))}
              </div>
              <p className="text-sm text-c-ink-2">
                {row.allowedChannelIds.length} {copy.count} · {row.rateLimitPerMinute} {copy.limit}{' '}
                · {copy.lastUsed}: {row.lastUsedAt ?? copy.never}
              </p>
              {!row.revokedAt && (
                <div className="flex flex-wrap gap-2">
                  <Button
                    variant="secondary"
                    disabled={busy}
                    onClick={() =>
                      void run(async () => {
                        setToken(null)
                        const result = await api.rotate(row.id)
                        showToken(result.id, result.accessToken)
                      })
                    }
                  >
                    {copy.rotate}
                  </Button>
                  <Button
                    variant="destructive"
                    disabled={busy}
                    onClick={() =>
                      void run(async () => {
                        if (token?.id === row.id) setToken(null)
                        await api.revoke(row.id)
                      })
                    }
                  >
                    {copy.revoke}
                  </Button>
                </div>
              )}
            </li>
          ))}
        </ul>
      )}
    </section>
  )
}
