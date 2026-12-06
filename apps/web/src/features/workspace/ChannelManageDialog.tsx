import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Button } from '../../ui/Button/Button'
import { Dialog } from '../../ui/Dialog/Dialog'
import { isIamUnsupported, isStale } from './iamApi'
import {
  archiveWorkspaceChannel,
  deleteWorkspaceChannel,
  getChannelAccess,
  getWorkspaceAdministration,
  patchChannelAccess,
  patchWorkspaceChannel,
  type AdminChannel,
  type Administration,
  type ChannelAccess,
} from './structureApi'
import { structureMessages } from './structureMessages'

export const administrationKey = (organisationId: string) =>
  ['workspace-iam', organisationId, 'administration'] as const
export const accessKey = (organisationId: string, channelId: string) =>
  ['workspace-iam', organisationId, 'access', channelId] as const
export const adminChannels = (value: Administration) => [
  ...value.categories.flatMap((category) => category.channels),
  ...value.uncategorised_channels,
]
export function useStructureCopy() {
  const { i18n } = useTranslation()
  return structureMessages[i18n.resolvedLanguage === 'en' ? 'en' : 'fr']
}
export function useInvalidateStructure(organisationId: string) {
  const client = useQueryClient()
  return async () => {
    await Promise.all([
      client.invalidateQueries({ queryKey: ['workspace', organisationId] }),
      client.invalidateQueries({ queryKey: ['workspace-iam', organisationId] }),
    ])
  }
}
const inputClass =
  'rounded-md border border-c-border-input bg-c-surface p-2 text-sm text-c-ink focus-visible:ring'

export function ChannelBaseAccess({
  organisationId,
  channelId,
  kind,
}: {
  organisationId: string
  channelId: string
  kind: 'text' | 'audio'
}) {
  const copy = useStructureCopy()
  const [saved, setSaved] = useState(false)
  const access = useQuery({
    queryKey: accessKey(organisationId, channelId),
    queryFn: () => getChannelAccess(organisationId, channelId),
    retry: false,
  })
  return access.data ? (
    <AccessEditor
      key={`${channelId}:${access.data.etag}`}
      organisationId={organisationId}
      access={access.data}
      kind={kind}
      saved={saved}
      onSaved={() => setSaved(true)}
      onDirty={() => setSaved(false)}
    />
  ) : (
    <p role={access.isError ? 'alert' : 'status'}>
      {access.isError
        ? isIamUnsupported(access.error)
          ? copy.unavailable
          : copy.error
        : copy.loading}
    </p>
  )
}
function AccessEditor({
  organisationId,
  access,
  kind,
  saved,
  onSaved,
  onDirty,
}: {
  organisationId: string
  access: ChannelAccess
  kind: 'text' | 'audio'
  saved: boolean
  onSaved: () => void
  onDirty: () => void
}) {
  const copy = useStructureCopy()
  const client = useQueryClient()
  const invalidate = useInvalidateStructure(organisationId)
  const [mode, setMode] = useState(access.mode)
  const [visibility, setVisibility] = useState(access.visibility)
  const [readOnly, setReadOnly] = useState(access.read_only)
  const [listenOnly, setListenOnly] = useState(access.listen_only)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<unknown>(null)
  return (
    <form
      className="flex flex-col gap-3"
      onSubmit={(event) => {
        event.preventDefault()
        if (busy) return
        setBusy(true)
        setError(null)
        onDirty()
        void patchChannelAccess(
          organisationId,
          access.channel_id,
          {
            mode,
            policy: {
              visibility,
              allow_members: access.allow_members,
              deny_members: access.deny_members,
              read_only: readOnly,
              listen_only: kind === 'audio' && listenOnly,
            },
          },
          access.etag
        )
          .then(async (value) => {
            onSaved()
            client.setQueryData(accessKey(organisationId, access.channel_id), value)
            await invalidate()
          })
          .catch((failure: unknown) => setError(failure))
          .finally(() => setBusy(false))
      }}
    >
      <h3 className="text-sm font-semibold">{copy.access}</h3>
      {mode === 'inherit' ? <p className="text-xs text-c-ink-3">{copy.inherit}</p> : null}
      <label className="flex flex-col gap-1 text-sm">
        {copy.visibility}
        <select
          className={inputClass}
          value={visibility}
          disabled={busy}
          onChange={(event) => {
            onDirty()
            setMode('explicit')
            setVisibility(event.target.value === 'restricted' ? 'restricted' : 'organisation')
          }}
        >
          <option value="organisation">{copy.public}</option>
          <option value="restricted">{copy.restricted}</option>
        </select>
      </label>
      <label className="flex items-center gap-2 text-sm">
        <input
          type="checkbox"
          checked={readOnly}
          disabled={busy}
          onChange={(event) => {
            onDirty()
            setMode('explicit')
            setReadOnly(event.target.checked)
          }}
        />
        {copy.readOnly}
      </label>
      {kind === 'audio' ? (
        <label className="flex items-center gap-2 text-sm">
          <input
            type="checkbox"
            checked={listenOnly}
            disabled={busy}
            onChange={(event) => {
              onDirty()
              setMode('explicit')
              setListenOnly(event.target.checked)
            }}
          />
          {copy.listenOnly}
        </label>
      ) : null}
      <Button type="submit" loading={busy} disabled={isStale(error)}>
        {copy.saveAccess}
      </Button>
      {saved ? <p role="status">{copy.saved}</p> : null}
      {error ? <p role="alert">{isStale(error) ? copy.stale : copy.error}</p> : null}
      {isStale(error) ? (
        <Button
          variant="secondary"
          onClick={() =>
            void client.invalidateQueries({
              queryKey: accessKey(organisationId, access.channel_id),
            })
          }
        >
          {copy.reload}
        </Button>
      ) : null}
    </form>
  )
}
export function ChannelEditor({
  organisationId,
  channel,
  administration,
  onSaved,
  onArchived,
}: {
  organisationId: string
  channel: AdminChannel
  administration: Administration
  onSaved?: (() => void) | undefined
  onArchived?: ((channelId: string) => void | Promise<void>) | undefined
}) {
  const copy = useStructureCopy()
  const invalidate = useInvalidateStructure(organisationId)
  const client = useQueryClient()
  const [name, setName] = useState(channel.name)
  const [topic, setTopic] = useState(channel.topic)
  const [categoryId, setCategoryId] = useState(channel.category_id ?? '')
  const [position, setPosition] = useState(channel.position)
  const [confirm, setConfirm] = useState(false)
  const [confirmDelete, setConfirmDelete] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<unknown>(null)
  const [saved, setSaved] = useState(false)
  async function run(action: () => Promise<unknown>, archived = false) {
    if (busy) return
    setBusy(true)
    setError(null)
    try {
      await action()
      await invalidate()
      if (archived) {
        if (onArchived) await onArchived(channel.id)
        else
          window.dispatchEvent(
            new CustomEvent('kodera:workspace-channel-archived', {
              detail: { channelId: channel.id },
            })
          )
      } else {
        setSaved(true)
        onSaved?.()
      }
    } catch (failure) {
      setError(failure)
    } finally {
      setBusy(false)
    }
  }
  return (
    <section className="flex flex-col gap-4">
      <form
        className="flex flex-col gap-3"
        onSubmit={(event) => {
          event.preventDefault()
          void run(() =>
            patchWorkspaceChannel(
              organisationId,
              channel.id,
              {
                name: name.trim(),
                topic: topic.trim(),
                ...(categoryId !== (channel.category_id ?? '')
                  ? { category_id: categoryId || null }
                  : {}),
                ...(position !== channel.position ? { position } : {}),
              },
              channel.etag
            )
          )
        }}
      >
        <label className="flex flex-col gap-1 text-sm">
          {copy.name}
          <input
            className={inputClass}
            value={name}
            required
            maxLength={80}
            onChange={(event) => setName(event.target.value)}
          />
        </label>
        <label className="flex flex-col gap-1 text-sm">
          {copy.topic}
          <textarea
            className={inputClass}
            value={topic}
            maxLength={500}
            onChange={(event) => setTopic(event.target.value)}
          />
        </label>
        <label className="flex flex-col gap-1 text-sm">
          {copy.category}
          <select
            className={inputClass}
            value={categoryId}
            onChange={(event) => {
              setCategoryId(event.target.value)
              setPosition(0)
            }}
          >
            <option value="">{copy.uncategorised}</option>
            {administration.categories.map((category) => (
              <option key={category.id} value={category.id}>
                {category.name}
              </option>
            ))}
          </select>
        </label>
        <label className="flex flex-col gap-1 text-sm">
          {copy.position}
          <input
            className={inputClass}
            type="number"
            min={0}
            step={1}
            required
            value={position}
            onChange={(event) => setPosition(Number(event.target.value))}
          />
        </label>
        <Button type="submit" loading={busy} disabled={!name.trim() || isStale(error)}>
          {copy.save}
        </Button>
      </form>
      <ChannelBaseAccess
        organisationId={organisationId}
        channelId={channel.id}
        kind={channel.kind}
      />
      {channel.lifecycle === 'active' ? (
        <div className="flex flex-col gap-2">
          {confirm ? (
            <>
              <p>{copy.archiveHint}</p>
              <div className="flex gap-2">
                <Button
                  loading={busy}
                  onClick={() =>
                    void run(() => archiveWorkspaceChannel(organisationId, channel.id), true)
                  }
                >
                  {copy.confirmArchive}
                </Button>
                <Button variant="secondary" disabled={busy} onClick={() => setConfirm(false)}>
                  {copy.cancel}
                </Button>
              </div>
            </>
          ) : (
            <Button variant="secondary" disabled={busy} onClick={() => setConfirm(true)}>
              {copy.archive}
            </Button>
          )}
        </div>
      ) : null}
      <div className="flex flex-col gap-2">
        {confirmDelete ? (
          <>
            <p>{copy.deleteHint}</p>
            <div className="flex gap-2">
              <Button
                variant="destructive"
                loading={busy}
                disabled={isStale(error)}
                onClick={() =>
                  void run(
                    () => deleteWorkspaceChannel(organisationId, channel.id, channel.etag),
                    true
                  )
                }
              >
                {copy.confirmDelete}
              </Button>
              <Button variant="secondary" disabled={busy} onClick={() => setConfirmDelete(false)}>
                {copy.cancel}
              </Button>
            </div>
          </>
        ) : (
          <Button variant="destructive" disabled={busy} onClick={() => setConfirmDelete(true)}>
            {copy.deleteChannel}
          </Button>
        )}
      </div>
      {saved ? <p role="status">{copy.saved}</p> : null}
      {error ? <p role="alert">{isStale(error) ? copy.stale : copy.error}</p> : null}
      {isStale(error) ? (
        <Button
          variant="secondary"
          onClick={() =>
            void client.invalidateQueries({ queryKey: administrationKey(organisationId) })
          }
        >
          {copy.reload}
        </Button>
      ) : null}
    </section>
  )
}
export function ChannelManageDialog({
  organisationId,
  channelId,
  onClose,
  onArchived,
}: {
  organisationId: string
  channelId: string
  onClose: () => void
  onArchived?: ((channelId: string) => void | Promise<void>) | undefined
}) {
  const copy = useStructureCopy()
  const administration = useQuery({
    queryKey: administrationKey(organisationId),
    queryFn: () => getWorkspaceAdministration(organisationId),
    retry: false,
  })
  const channel =
    administration.data && adminChannels(administration.data).find((row) => row.id === channelId)
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose()
      }}
      title={copy.settings}
      closeLabel={copy.cancel}
    >
      {channel && administration.data ? (
        <ChannelEditor
          key={`${channel.id}:${channel.etag}`}
          organisationId={organisationId}
          channel={channel}
          administration={administration.data}
          onSaved={onClose}
          onArchived={async (id) => {
            if (onArchived) await onArchived(id)
            else
              window.dispatchEvent(
                new CustomEvent('kodera:workspace-channel-archived', { detail: { channelId: id } })
              )
            onClose()
          }}
        />
      ) : (
        <p role={administration.isError ? 'alert' : 'status'}>
          {administration.isError
            ? isIamUnsupported(administration.error)
              ? copy.unavailable
              : copy.error
            : copy.loading}
        </p>
      )}
    </Dialog>
  )
}
