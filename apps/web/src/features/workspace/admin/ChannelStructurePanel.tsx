import { useRef, useState } from 'react'
import { Button } from '../../../ui/Button/Button'
import { ChannelCreateDialog } from '../ChannelCreateDialog'
import {
  ChannelManageDialog,
  useInvalidateStructure,
  useStructureCopy,
} from '../ChannelManageDialog'
import { isStale } from '../iamApi'
import {
  archiveWorkspaceChannel,
  isFinalStructureFailure,
  createWorkspaceCategory,
  createWorkspaceChannel,
  deleteWorkspaceCategory,
  getChannelAccess,
  getWorkspaceAdministration,
  patchChannelAccess,
  patchWorkspaceCategory,
  patchWorkspaceChannel,
  unarchiveWorkspaceChannel,
  type AdminCategory,
  type Administration,
} from '../structureApi'
import { Panel } from './shared'

const inputClass =
  'rounded-md border border-c-border-input bg-c-surface p-2 text-sm text-c-ink focus-visible:ring'
export function ChannelStructurePanel({
  organisationId,
  administration,
}: {
  organisationId: string
  administration: Administration
}) {
  const copy = useStructureCopy()
  const invalidate = useInvalidateStructure(organisationId)
  const [name, setName] = useState('')
  const categoryCreation = useRef<{ name: string; key: string } | null>(null)
  const [createdChannelId, setCreatedChannelId] = useState<string>()
  const [categoryId, setCategoryId] = useState('')
  const [create, setCreate] = useState(false)
  const creation = useRef<{
    signature: string
    key: string
    channelId?: string
    createdDraft?: { category_id: string | null; name: string; topic: string }
    needsRestriction?: boolean
  } | null>(null)
  const [editId, setEditId] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<unknown>(null)
  const channels = [
    ...administration.categories.flatMap((category) => category.channels),
    ...administration.uncategorised_channels,
  ]
  async function run(action: () => Promise<unknown>) {
    if (busy) return
    setBusy(true)
    setError(null)
    try {
      await action()
      await invalidate()
    } catch (failure) {
      setError(failure)
    } finally {
      setBusy(false)
    }
  }
  return (
    <Panel title={copy.structure}>
      <form
        className="flex flex-wrap items-end gap-2"
        onSubmit={(event) => {
          event.preventDefault()
          void run(async () => {
            if (categoryCreation.current?.name !== name.trim())
              categoryCreation.current = { name: name.trim(), key: crypto.randomUUID() }
            try {
              await createWorkspaceCategory(
                organisationId,
                { name: name.trim() },
                categoryCreation.current.key
              )
            } catch (error) {
              if (isFinalStructureFailure(error)) categoryCreation.current = null
              throw error
            }
            categoryCreation.current = null
            setName('')
          })
        }}
      >
        <label className="flex flex-col gap-1 text-sm">
          {copy.categoryName}
          <input
            className={inputClass}
            value={name}
            onChange={(event) => setName(event.target.value)}
            required
            maxLength={100}
          />
        </label>
        <Button type="submit" disabled={busy || !name.trim()}>
          {copy.createCategory}
        </Button>
      </form>
      {administration.categories.map((category, index) => (
        <CategoryRow
          key={`${category.id}:${category.etag}`}
          category={category}
          busy={busy}
          first={index === 0}
          last={index === administration.categories.length - 1}
          run={run}
          organisationId={organisationId}
        />
      ))}
      <div className="flex flex-wrap items-end gap-2">
        <label className="flex flex-col gap-1 text-sm">
          {copy.category}
          <select
            className={inputClass}
            value={categoryId}
            onChange={(event) => setCategoryId(event.target.value)}
          >
            <option value="">{copy.uncategorised}</option>
            {administration.categories.map((category) => (
              <option key={category.id} value={category.id}>
                {category.name}
              </option>
            ))}
          </select>
        </label>
        <Button disabled={busy} onClick={() => setCreate(true)}>
          {copy.createChannel}
        </Button>
      </div>
      <ul className="flex flex-col gap-2">
        {channels
          .filter((channel) => channel.lifecycle === 'active')
          .map((channel) => (
            <li key={channel.id} className="flex items-center justify-between gap-2 text-sm">
              <span>
                {channel.kind === 'audio' ? '🔊' : '#'} {channel.name}
              </span>
              <Button
                variant="secondary"
                size="sm"
                onClick={() => setEditId(channel.id)}
                aria-label={`${copy.editChannel} · ${channel.name}`}
              >
                {copy.editChannel}
              </Button>
            </li>
          ))}
      </ul>
      <h3 className="text-sm font-semibold">{copy.archived}</h3>
      <ul className="flex flex-col gap-2">
        {channels
          .filter((channel) => channel.lifecycle === 'archived')
          .map((channel) => (
            <li key={channel.id} className="flex items-center justify-between gap-2 text-sm">
              <span>{channel.name}</span>
              <Button
                variant="secondary"
                size="sm"
                onClick={() => setEditId(channel.id)}
                aria-label={`${copy.editChannel} · ${channel.name}`}
              >
                {copy.editChannel}
              </Button>
              <Button
                variant="secondary"
                size="sm"
                disabled={busy}
                onClick={() =>
                  void run(() => unarchiveWorkspaceChannel(organisationId, channel.id))
                }
                aria-label={`${copy.unarchive} · ${channel.name}`}
              >
                {copy.unarchive}
              </Button>
            </li>
          ))}
      </ul>
      {error ? <p role="alert">{isStale(error) ? copy.stale : copy.error}</p> : null}
      {isStale(error) ? (
        <Button variant="secondary" onClick={() => void invalidate()}>
          {copy.reload}
        </Button>
      ) : null}
      {editId ? (
        <ChannelManageDialog
          organisationId={organisationId}
          channelId={editId}
          onClose={() => setEditId(null)}
        />
      ) : null}
      {create ? (
        <ChannelCreateDialog
          open
          live
          category={
            administration.categories
              .filter((category) => category.id === categoryId)
              .map((category) => ({
                id: category.id,
                name: category.name,
                template_key: category.template_key,
                channels: [],
              }))[0] ?? null
          }
          existingNames={channels
            .filter((channel) => channel.id !== createdChannelId)
            .map((channel) => channel.name)}
          onClose={() => {
            const abandoned =
              creation.current?.needsRestriction && creation.current.channelId
                ? creation.current.channelId
                : undefined
            creation.current = null
            setCreatedChannelId(undefined)
            setCreate(false)
            if (abandoned) {
              void archiveWorkspaceChannel(organisationId, abandoned).finally(() => invalidate())
            }
          }}
          onCreate={async (channelName, kind, options) => {
            const draft = {
              category_id: categoryId || null,
              name: channelName,
              kind,
              topic: options.topic,
              confidential: options.confidential === true,
            }
            const signature = JSON.stringify({ ...draft, access: options.access })
            if (!creation.current?.channelId && creation.current?.signature !== signature)
              creation.current = { signature, key: crypto.randomUUID() }
            const intention = creation.current!
            if (!intention.channelId) {
              try {
                intention.channelId = (
                  await createWorkspaceChannel(organisationId, draft, intention.key)
                ).id
                intention.createdDraft = {
                  category_id: draft.category_id,
                  name: draft.name,
                  topic: draft.topic,
                }
                intention.needsRestriction = options.access === 'invite'
                setCreatedChannelId(intention.channelId)
              } catch (error) {
                if (isFinalStructureFailure(error)) creation.current = null
                throw error
              }
            } else if (
              intention.createdDraft &&
              (intention.createdDraft.name !== draft.name ||
                intention.createdDraft.topic !== draft.topic ||
                intention.createdDraft.category_id !== draft.category_id)
            ) {
              const admin = await getWorkspaceAdministration(organisationId)
              const current = [
                ...admin.categories.flatMap((category) => category.channels),
                ...admin.uncategorised_channels,
              ].find((entry) => entry.id === intention.channelId)
              if (current) {
                await patchWorkspaceChannel(
                  organisationId,
                  intention.channelId,
                  {
                    name: draft.name,
                    topic: draft.topic,
                    category_id: draft.category_id,
                  },
                  current.etag
                )
                intention.createdDraft = {
                  category_id: draft.category_id,
                  name: draft.name,
                  topic: draft.topic,
                }
              }
            }
            intention.needsRestriction = options.access === 'invite'
            try {
              if (options.access === 'invite') {
                const access = await getChannelAccess(organisationId, intention.channelId)
                await patchChannelAccess(
                  organisationId,
                  intention.channelId,
                  { mode: 'explicit', policy: { ...access, visibility: 'restricted' } },
                  access.etag
                )
                intention.needsRestriction = false
              }
              creation.current = null
              setCreatedChannelId(undefined)
              setCreate(false)
            } finally {
              await invalidate()
            }
          }}
        />
      ) : null}
    </Panel>
  )
}
function CategoryRow({
  category,
  organisationId,
  busy,
  first,
  last,
  run,
}: {
  category: AdminCategory
  organisationId: string
  busy: boolean
  first: boolean
  last: boolean
  run: (action: () => Promise<unknown>) => Promise<void>
}) {
  const copy = useStructureCopy()
  const [name, setName] = useState(category.name)
  return (
    <section
      aria-label={category.name}
      className="flex flex-wrap items-end gap-2 rounded-md border border-c-border-soft p-3"
    >
      <form
        className="flex flex-wrap items-end gap-2"
        onSubmit={(event) => {
          event.preventDefault()
          void run(() =>
            patchWorkspaceCategory(
              organisationId,
              category.id,
              { name: name.trim() },
              category.etag
            )
          )
        }}
      >
        <label className="flex flex-col gap-1 text-sm">
          {copy.categoryName}
          <input
            className={inputClass}
            value={name}
            onChange={(event) => setName(event.target.value)}
            required
            maxLength={100}
          />
        </label>
        <Button
          type="submit"
          variant="secondary"
          disabled={busy || !name.trim() || name.trim() === category.name}
        >
          {copy.renameCategory}
        </Button>
      </form>
      <Button
        variant="secondary"
        disabled={busy || first}
        onClick={() =>
          void run(() =>
            patchWorkspaceCategory(
              organisationId,
              category.id,
              { position: category.position - 1 },
              category.etag
            )
          )
        }
      >
        {copy.up}
      </Button>
      <Button
        variant="secondary"
        disabled={busy || last}
        onClick={() =>
          void run(() =>
            patchWorkspaceCategory(
              organisationId,
              category.id,
              { position: category.position + 1 },
              category.etag
            )
          )
        }
      >
        {copy.down}
      </Button>
      <Button
        variant="secondary"
        disabled={busy || category.channels.length > 0}
        onClick={() =>
          void run(() => deleteWorkspaceCategory(organisationId, category.id, category.etag))
        }
      >
        {copy.deleteCategory}
      </Button>
    </section>
  )
}
