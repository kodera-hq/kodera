import { useEffect, useMemo, useState, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { Button } from '@/ui/Button/Button'
import type { AutomationChannel } from '../workspace/admin/agentPrincipalsApi'
import {
  communityAutomationTransport,
  demoCommunityAutomationTransport,
  type AutomationKind,
  type AutomationInput,
  type AutomationList,
  type AutomationEvaluation,
  type EvaluationInput,
  type CommunityAutomationTransport,
} from './communityAutomationApi'
import { communityAutomationCopy } from './communityAutomationMessages'

const INPUT =
  'min-h-12 w-full rounded-md border border-c-border bg-c-surface px-3 py-2 text-sm text-c-ink focus-visible:ring focus-visible:outline-hidden'
const CARD = 'flex flex-col gap-4 rounded-lg border border-c-border bg-c-surface p-5'
const lines = (value: string) =>
  value
    .split('\n')
    .map((item) => item.trim())
    .filter(Boolean)
function Field({ label, children }: { label: string; children: ReactNode }) {
  return (
    <label className="flex flex-col gap-2 text-sm text-c-ink-2">
      <span>{label}</span>
      {children}
    </label>
  )
}
interface PanelProps {
  organisationId?: string | undefined
  channels?: readonly AutomationChannel[] | undefined
  transport?: CommunityAutomationTransport | undefined
}
export default function CommunityAutomationPanel(props: PanelProps) {
  return <PanelContent key={props.organisationId ?? 'local'} {...props} />
}
function PanelContent({ organisationId, channels = [], transport }: PanelProps) {
  const { i18n } = useTranslation()
  const copy = communityAutomationCopy(i18n.resolvedLanguage)
  const api = useMemo(
    () =>
      transport ??
      (organisationId && navigator.onLine
        ? communityAutomationTransport(organisationId)
        : demoCommunityAutomationTransport()),
    [organisationId, transport]
  )
  const publicChannels = channels.filter((channel) => !channel.isConfidential)
  const [list, setList] = useState<AutomationList | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(false)
  const [kind, setKind] = useState<AutomationKind>('onboarding')
  const [name, setName] = useState('')
  const [channel, setChannel] = useState('')
  const [welcome, setWelcome] = useState('')
  const [checklist, setChecklist] = useState('')
  const [terms, setTerms] = useState('')
  const [domains, setDomains] = useState('')
  const [links, setLinks] = useState(5)
  const [mentions, setMentions] = useState(5)
  const [action, setAction] = useState<'flag' | 'quarantine' | 'reject'>('flag')
  const [cadence, setCadence] = useState<'daily' | 'weekly'>('weekly')
  const [hour, setHour] = useState(9)
  const [headline, setHeadline] = useState('')
  const [sources, setSources] = useState<string[]>([])
  const [command, setCommand] = useState('')
  const [description, setDescription] = useState('')
  const [response, setResponse] = useState('')
  const [ephemeral, setEphemeral] = useState(true)
  const [eventType, setEventType] = useState<EvaluationInput['eventType']>('message_posted')
  const [testChannel, setTestChannel] = useState('')
  const [message, setMessage] = useState('')
  const [testCommand, setTestCommand] = useState('')
  const [evaluation, setEvaluation] = useState<AutomationEvaluation | null>(null)
  useEffect(() => {
    let live = true
    void api.list().then(
      (data) => {
        if (live) setList(data)
      },
      () => {
        if (live) setError(true)
      }
    )
    return () => {
      live = false
    }
  }, [api])
  async function run(effect: () => Promise<void>, refresh = true) {
    setBusy(true)
    setError(false)
    try {
      await effect()
      if (refresh) setList(await api.list())
    } catch {
      setError(true)
    } finally {
      setBusy(false)
    }
  }
  function config(): AutomationInput['config'] {
    if (kind === 'onboarding')
      return { welcomeTemplate: welcome, checklistItems: lines(checklist), assignableRoleIds: [] }
    if (kind === 'moderation')
      return {
        blockedTerms: lines(terms).map((item) => item.toLowerCase()),
        blockedDomains: lines(domains).map((item) => item.toLowerCase()),
        maxLinksPerMessage: links,
        maxMentionsPerMessage: mentions,
        action,
      }
    if (kind === 'scheduled_digest')
      return { cadence, hourUtc: hour, headline, includeChannelIds: sources }
    return { command, description, responseTemplate: response, ephemeral }
  }
  const quota = list?.entitlement
  return (
    <section className="flex flex-col gap-5" aria-label={copy.title}>
      <h2 className="text-lg font-medium text-c-ink">{copy.title}</h2>
      <p className="text-sm text-c-ink-2">{copy.description}</p>
      {api.demo && (
        <p role="status" className="text-sm text-c-ink-2">
          {copy.demo}
        </p>
      )}
      {quota && (
        <p role="status" className="rounded-md bg-c-muted px-3 py-2 text-sm">
          {quota.hostedBillingEnabled
            ? quota.unlimitedUnlocked
              ? copy.unlocked
              : copy.hosted
            : copy.community}{' '}
          ·{' '}
          <span className="font-mono">
            {quota.activeCount}/
            {quota.hostedBillingEnabled && !quota.unlimitedUnlocked
              ? quota.starterLimit
              : quota.maxRules}
          </span>{' '}
          {copy.active}
        </p>
      )}
      {error && <p role="alert">{copy.error}</p>}
      <Button variant="secondary" disabled={busy} onClick={() => void run(async () => {})}>
        {copy.retry}
      </Button>
      {!list && !error && <p role="status">{copy.loading}</p>}
      <form
        className={CARD}
        aria-label={copy.create}
        onSubmit={(event) => {
          event.preventDefault()
          void run(async () => {
            await api.create({ name, kind, config: config(), channelId: channel || null })
            setEvaluation(null)
          })
        }}
      >
        <Field label={copy.name}>
          <input
            className={INPUT}
            required
            maxLength={80}
            value={name}
            onChange={(event) => setName(event.target.value)}
          />
        </Field>
        <Field label={copy.kind}>
          <select
            className={INPUT}
            value={kind}
            onChange={(event) => setKind(event.target.value as AutomationKind)}
          >
            {Object.entries(copy.kinds).map(([key, label]) => (
              <option value={key} key={key}>
                {label}
              </option>
            ))}
          </select>
        </Field>
        <Field label={copy.channel}>
          <select
            className={INPUT}
            value={channel}
            onChange={(event) => setChannel(event.target.value)}
          >
            <option value="">{copy.allChannels}</option>
            {publicChannels.map((item) => (
              <option key={item.id} value={item.id}>
                {item.label}
              </option>
            ))}
          </select>
        </Field>
        {kind === 'onboarding' && (
          <>
            <Field label={copy.welcome}>
              <textarea
                className={INPUT}
                required
                maxLength={1000}
                value={welcome}
                onChange={(event) => setWelcome(event.target.value)}
              />
            </Field>
            <Field label={copy.checklist}>
              <textarea
                className={INPUT}
                value={checklist}
                onChange={(event) => setChecklist(event.target.value)}
              />
            </Field>
          </>
        )}
        {kind === 'moderation' && (
          <>
            <Field label={copy.terms}>
              <textarea
                className={INPUT}
                value={terms}
                onChange={(event) => setTerms(event.target.value)}
              />
            </Field>
            <Field label={copy.domains}>
              <textarea
                className={INPUT}
                value={domains}
                onChange={(event) => setDomains(event.target.value)}
              />
            </Field>
            <Field label={copy.links}>
              <input
                className={INPUT}
                type="number"
                required
                min={0}
                max={20}
                value={links}
                onChange={(event) => setLinks(event.target.valueAsNumber)}
              />
            </Field>
            <Field label={copy.mentions}>
              <input
                className={INPUT}
                type="number"
                required
                min={0}
                max={20}
                value={mentions}
                onChange={(event) => setMentions(event.target.valueAsNumber)}
              />
            </Field>
            <Field label={copy.action}>
              <select
                className={INPUT}
                value={action}
                onChange={(event) => setAction(event.target.value as typeof action)}
              >
                {(['flag', 'quarantine', 'reject'] as const).map((item) => (
                  <option key={item} value={item}>
                    {copy[item]}
                  </option>
                ))}
              </select>
            </Field>
          </>
        )}
        {kind === 'scheduled_digest' && (
          <>
            <Field label={copy.cadence}>
              <select
                className={INPUT}
                value={cadence}
                onChange={(event) => setCadence(event.target.value as typeof cadence)}
              >
                <option value="daily">{copy.daily}</option>
                <option value="weekly">{copy.weekly}</option>
              </select>
            </Field>
            <Field label={copy.hour}>
              <input
                className={INPUT}
                type="number"
                required
                min={0}
                max={23}
                value={hour}
                onChange={(event) => setHour(event.target.valueAsNumber)}
              />
            </Field>
            <Field label={copy.headline}>
              <input
                className={INPUT}
                required
                maxLength={140}
                value={headline}
                onChange={(event) => setHeadline(event.target.value)}
              />
            </Field>
            <fieldset className="flex flex-col gap-2">
              <legend>{copy.sources}</legend>
              {publicChannels.map((item) => (
                <label key={item.id} className="flex min-h-12 items-center gap-2">
                  <input
                    type="checkbox"
                    checked={sources.includes(item.id)}
                    onChange={(event) =>
                      setSources(
                        event.target.checked
                          ? [...sources, item.id]
                          : sources.filter((id) => id !== item.id)
                      )
                    }
                  />
                  {item.label}
                </label>
              ))}
            </fieldset>
          </>
        )}
        {kind === 'slash_command' && (
          <>
            <Field label={copy.command}>
              <input
                className={`${INPUT} font-mono`}
                required
                pattern="/[a-z][a-z0-9-]{1,31}"
                value={command}
                onChange={(event) => setCommand(event.target.value)}
              />
            </Field>
            <Field label={copy.descriptionLabel}>
              <input
                className={INPUT}
                required
                maxLength={140}
                value={description}
                onChange={(event) => setDescription(event.target.value)}
              />
            </Field>
            <Field label={copy.response}>
              <textarea
                className={INPUT}
                required
                maxLength={1000}
                value={response}
                onChange={(event) => setResponse(event.target.value)}
              />
            </Field>
            <label className="flex min-h-12 items-center gap-2 text-sm">
              <input
                type="checkbox"
                checked={ephemeral}
                onChange={(event) => setEphemeral(event.target.checked)}
              />
              {copy.ephemeral}
            </label>
          </>
        )}
        <Button
          type="submit"
          disabled={
            busy ||
            (kind === 'scheduled_digest' && (sources.length === 0 || sources.length > 20)) ||
            (quota !== undefined && quota.activeCount >= quota.maxRules)
          }
        >
          {copy.create}
        </Button>
      </form>
      <ul className="flex flex-col gap-3">
        {list?.rules.map((row) => (
          <li className={CARD} key={row.id}>
            <h3 className="font-medium text-c-ink">{row.name}</h3>
            <p className="text-sm text-c-ink-2">
              {copy.kinds[row.kind]}
              {row.revokedAt ? ` · ${copy.revoked}` : ''}
            </p>
            {!row.revokedAt && (
              <div className="flex flex-wrap gap-2">
                <Button
                  variant="secondary"
                  disabled={busy}
                  onClick={() =>
                    void run(async () => {
                      await api.update(row.id, { enabled: !row.enabled })
                      setEvaluation(null)
                    })
                  }
                >
                  {row.enabled ? copy.disable : copy.enable}
                </Button>
                <Button
                  variant="destructive"
                  disabled={busy}
                  onClick={() =>
                    void run(async () => {
                      await api.revoke(row.id)
                      setEvaluation(null)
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
      <form
        className={CARD}
        aria-label={copy.simulator}
        onSubmit={(event) => {
          event.preventDefault()
          setEvaluation(null)
          void run(async () => {
            setEvaluation(
              await api.evaluate({
                eventType,
                channelId: testChannel || null,
                messageBody: message,
                slashCommand: testCommand,
              })
            )
          }, false)
        }}
      >
        <h3 className="font-medium text-c-ink">{copy.simulator}</h3>
        <p className="text-sm text-c-ink-2">{copy.simulatorHint}</p>
        <Field label={copy.event}>
          <select
            className={INPUT}
            value={eventType}
            onChange={(event) => {
              setEventType(event.target.value as typeof eventType)
              setEvaluation(null)
            }}
          >
            {Object.entries(copy.events).map(([key, label]) => (
              <option value={key} key={key}>
                {label}
              </option>
            ))}
          </select>
        </Field>
        <Field label={copy.channel}>
          <select
            className={INPUT}
            value={testChannel}
            onChange={(event) => {
              setTestChannel(event.target.value)
              setEvaluation(null)
            }}
          >
            <option value="">{copy.allChannels}</option>
            {publicChannels.map((item) => (
              <option key={item.id} value={item.id}>
                {item.label}
              </option>
            ))}
          </select>
        </Field>
        {eventType === 'message_posted' && (
          <Field label={copy.message}>
            <textarea
              className={INPUT}
              maxLength={4000}
              value={message}
              onChange={(event) => {
                setMessage(event.target.value)
                setEvaluation(null)
              }}
            />
          </Field>
        )}
        {eventType === 'slash_command' && (
          <Field label={copy.command}>
            <input
              className={`${INPUT} font-mono`}
              maxLength={33}
              value={testCommand}
              onChange={(event) => {
                setTestCommand(event.target.value)
                setEvaluation(null)
              }}
            />
          </Field>
        )}
        <Button type="submit" disabled={busy}>
          {copy.evaluate}
        </Button>
        {evaluation && (
          <div role="status" className="flex flex-col gap-2">
            <p className="font-medium">{copy[evaluation.decision]}</p>
            {evaluation.matchedRules.length === 0 && <p>{copy.empty}</p>}
            <ul>
              {evaluation.matchedRules.map((row) => (
                <li key={row.id}>
                  {row.name} · {copy[row.action]}
                </li>
              ))}
            </ul>
            {evaluation.onboardingPreview.map((row) => (
              <div key={row.ruleId}>
                <p>{row.welcomeTemplate}</p>
                <ul>
                  {row.checklistItems.map((item, index) => (
                    <li key={index}>{item}</li>
                  ))}
                </ul>
              </div>
            ))}
            {evaluation.commandResponse && <p>{evaluation.commandResponse.body}</p>}
          </div>
        )}
      </form>
    </section>
  )
}
