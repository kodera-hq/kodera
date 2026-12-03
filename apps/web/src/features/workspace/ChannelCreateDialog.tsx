import { useId, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Button } from '../../ui/Button/Button'
import { Dialog } from '../../ui/Dialog/Dialog'
import { defaultE2eeForConversationSurface } from '../espace/encryptionTiers'
import type { WorkspaceCategory } from './workspace'
import { channelCreationMessages } from './channelCreationMessages'

export interface ChannelCreateOptions {
  topic: string
  access: 'members' | 'invite'
  confidential?: boolean | undefined
}

export function channelSlug(value: string): string {
  return value
    .normalize('NFKD')
    .replace(/[\u0300-\u036f]/gu, '')
    .toLowerCase()
    .replace(/[^a-z0-9]+/gu, '-')
    .replace(/^-|-$/gu, '')
    .slice(0, 80)
    .replace(/-$/u, '')
}

export function ChannelCreateDialog({
  open,
  category,
  existingNames,
  onClose,
  onCreate,
  live = false,
  busy = false,
  errorMessage,
  canAdminister = true,
}: {
  readonly open: boolean
  readonly category: WorkspaceCategory | null
  readonly existingNames: readonly string[]
  readonly onClose: () => void
  readonly live?: boolean
  readonly busy?: boolean
  readonly errorMessage?: string | null
  readonly canAdminister?: boolean
  readonly onCreate: (
    name: string,
    kind: 'text' | 'audio',
    options: ChannelCreateOptions
  ) => void | Promise<void>
}) {
  const { i18n } = useTranslation()
  const copy = channelCreationMessages[i18n.resolvedLanguage === 'en' ? 'en' : 'fr']
  const nameId = useId()
  const kindId = useId()
  const errorId = useId()
  const [name, setName] = useState('')
  const [kind, setKind] = useState<'text' | 'audio'>('text')
  const [topic, setTopic] = useState('')
  const [access, setAccess] = useState<'members' | 'invite'>('members')
  const [confidential, setConfidential] = useState(() =>
    defaultE2eeForConversationSurface('team_channel')
  )
  const [invalid, setInvalid] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [failed, setFailed] = useState(false)
  const pending = busy || submitting
  const submit = async () => {
    if (pending) return
    const trimmed = channelSlug(name)
    if (
      !trimmed ||
      trimmed.length > 80 ||
      [...trimmed].some(
        (character) => character.charCodeAt(0) < 32 || character.charCodeAt(0) === 127
      ) ||
      existingNames.some((entry) => channelSlug(entry) === trimmed)
    ) {
      setInvalid(true)
      return
    }
    setSubmitting(true)
    setFailed(false)
    try {
      await onCreate(trimmed, kind, {
        topic: topic.trim(),
        access: live && !canAdminister ? 'members' : access,
        ...(kind === 'text' && confidential && (!live || canAdminister)
          ? { confidential: true }
          : {}),
      })
    } catch {
      setFailed(true)
    } finally {
      setSubmitting(false)
    }
  }
  return (
    <Dialog
      open={open}
      onOpenChange={(next) => {
        if (!next && !pending) onClose()
      }}
      title={category ? `${copy.title} · ${category.name}` : copy.title}
      closeLabel={copy.cancel}
      footer={
        <>
          <Button variant="secondary" disabled={pending} onClick={onClose}>
            {copy.cancel}
          </Button>
          <Button loading={pending} onClick={() => void submit()}>
            {copy.create}
          </Button>
        </>
      }
    >
      <form
        className="flex flex-col gap-3"
        onSubmit={(event) => {
          event.preventDefault()
          void submit()
        }}
      >
        <label htmlFor={nameId} className="text-sm font-medium text-c-ink">
          {copy.name}
        </label>
        <input
          id={nameId}
          disabled={pending}
          value={name}
          onChange={(event) => {
            setName(event.target.value)
            setInvalid(false)
          }}
          maxLength={80}
          aria-invalid={invalid}
          aria-describedby={invalid ? errorId : undefined}
          className="h-10 rounded-md border border-c-border-input bg-c-surface px-3 text-c-ink focus-visible:ring"
        />
        {channelSlug(name) ? <p className="text-xs text-c-ink-3">#{channelSlug(name)}</p> : null}
        <label htmlFor={kindId} className="text-sm font-medium text-c-ink">
          {copy.kind}
        </label>
        <select
          id={kindId}
          disabled={pending}
          value={kind}
          onChange={(event) => setKind(event.target.value === 'audio' ? 'audio' : 'text')}
          className="h-10 rounded-md border border-c-border-input bg-c-surface px-3 text-c-ink"
        >
          <option value="text"># {copy.text}</option>
          <option value="audio">{copy.audio}</option>
        </select>
        <label className="flex flex-col gap-2 text-sm font-medium text-c-ink">
          {copy.topic}
          <textarea
            value={topic}
            disabled={pending}
            maxLength={500}
            onChange={(event) => setTopic(event.target.value)}
            className="rounded-md border border-c-border-input bg-c-surface p-3 text-c-ink focus-visible:ring"
          />
        </label>
        {!live || canAdminister ? (
          <label className="flex flex-col gap-2 text-sm font-medium text-c-ink">
            {copy.access}
            <select
              value={access}
              disabled={pending}
              onChange={(event) =>
                setAccess(event.target.value === 'invite' ? 'invite' : 'members')
              }
              className="h-10 rounded-md border border-c-border-input bg-c-surface px-3 text-c-ink"
            >
              <option value="members">{copy.members}</option>
              <option value="invite">{copy.invite}</option>
            </select>
          </label>
        ) : null}
        {access === 'invite' && !live ? (
          <p className="text-xs text-c-ink-3">{copy.invitePreview}</p>
        ) : null}
        {kind === 'text' && (!live || canAdminister) ? (
          <div className="flex flex-col gap-1 rounded-md border border-c-border-soft p-3">
            <label className="flex items-center gap-2 text-sm font-medium text-c-ink">
              <input
                type="checkbox"
                disabled={pending}
                checked={confidential}
                onChange={(event) => setConfidential(event.target.checked)}
                className="h-4 w-4 rounded-sm border-c-border-input"
              />
              <span>{copy.confidential}</span>
            </label>
            <p className="text-xs text-c-ink-3">{copy.confidentialHint}</p>
          </div>
        ) : null}
        {invalid ? (
          <p id={errorId} role="alert" className="text-sm text-c-bad-ink">
            {copy.invalid}
          </p>
        ) : null}
        {errorMessage || failed ? (
          <p role="alert" className="text-sm text-c-bad-ink">
            {errorMessage || copy.error}
          </p>
        ) : null}
        {!live ? <p className="text-xs text-c-ink-3">{copy.local}</p> : null}
      </form>
    </Dialog>
  )
}
