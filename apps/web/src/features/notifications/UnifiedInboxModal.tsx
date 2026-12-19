import { useId, useMemo, useRef, useState, useSyncExternalStore, type RefObject } from 'react'
import { useTranslation } from 'react-i18next'
import { Button } from '../../ui/Button/Button'
import { cx } from '../../ui/cx'
import { Dialog } from '../../ui/Dialog/Dialog'
import { TOUCH_TARGET } from '../../ui/touchTarget'
import type { ChannelDoc } from '../docs/ChannelDocsEditor'
import type { ConfidentialChannelFlags } from '../command-palette/omniboxIndex'
import { defaultDocumentCommentsStore } from '../docs/documentCommentsStore'
import type { EspaceStoreLike } from '../espace/liveViewModel'
import type { InviteView } from '../espace/matrix/store'
import { defaultNotificationFeed } from './NotificationCenter'
import type { Notification, NotificationFeed } from './notificationFeed'
import { defaultRemindersStore, type RemindersStore } from './remindersStore'
import { getUnifiedInboxCopy } from './unifiedInboxMessages'
import {
  buildUnifiedInboxItems,
  type UnifiedInboxCategory,
  type UnifiedInboxItem,
} from './unifiedInboxModel'

const noSub = () => () => undefined
const noSnap = () => undefined
const TABS = ['all', 'mentions', 'threads', 'reminders', 'docs'] as const
const NO_INVITES: readonly InviteView[] = []

export interface UnifiedInboxModalProps {
  readonly orgSlug?: string | undefined
  readonly documents?: readonly Pick<ChannelDoc, 'id' | 'channelId'>[] | undefined
  readonly channelsById?: ReadonlyMap<string, ConfidentialChannelFlags> | undefined
  readonly returnFocusTo?: RefObject<HTMLElement | null> | undefined
  readonly open: boolean
  readonly initialTab?: UnifiedInboxCategory | undefined
  readonly onOpenChange: (open: boolean) => void
  readonly source?: NotificationFeed | undefined
  readonly remindersStore?: RemindersStore | undefined
  readonly store?: EspaceStoreLike | undefined
  readonly viewerId?: string | null | undefined
  readonly channelsByRoomId?: ReadonlyMap<string, ConfidentialChannelFlags> | undefined
  readonly onOpenRoom?: ((roomId: string, threadRootEventId?: string) => void) | undefined
  readonly onSelectInvite?: ((roomId: string) => void) | undefined
  readonly onOpenNotification?: ((item: Notification) => void) | undefined
  readonly onOpenDocumentId?: ((documentId: string) => void) | undefined
}

export function UnifiedInboxModal({
  orgSlug,
  documents,
  channelsById,
  returnFocusTo,
  open,
  initialTab = 'all',
  onOpenChange,
  source = defaultNotificationFeed,
  remindersStore = defaultRemindersStore,
  store,
  viewerId,
  channelsByRoomId,
  onOpenRoom,
  onSelectInvite,
  onOpenNotification,
  onOpenDocumentId,
}: UnifiedInboxModalProps) {
  const { t, i18n } = useTranslation()
  const copy = getUnifiedInboxCopy(i18n.resolvedLanguage)
  const [tab, setTab] = useState<UnifiedInboxCategory>(initialTab)
  const tabsId = useId()
  const tabRefs = useRef(new Map<UnifiedInboxCategory, HTMLButtonElement>())
  const [query, setQuery] = useState('')
  const [reminderTitle, setReminderTitle] = useState('')
  const [dueMinutes, setDueMinutes] = useState<60 | 1440>(60)

  const feedSnapshot = useSyncExternalStore(source.subscribe, source.getSnapshot)
  const matrixSnapshot = useSyncExternalStore(
    store?.subscribe ?? noSub,
    store?.getSnapshot ?? noSnap
  )
  const reminders = useSyncExternalStore(remindersStore.subscribe, remindersStore.getSnapshot)
  const docCommentsVersion = useSyncExternalStore(
    defaultDocumentCommentsStore.subscribe,
    defaultDocumentCommentsStore.getVersion
  )

  const items = useMemo(() => {
    void matrixSnapshot
    void docCommentsVersion
    return buildUnifiedInboxItems({
      orgSlug,
      documents,
      channelsById,
      store,
      viewerId,
      channelsByRoomId,
      notifications: feedSnapshot.items,
      invites: matrixSnapshot?.invites ?? NO_INVITES,
      reminders,
      docComments: defaultDocumentCommentsStore.listUnresolved(),
      copy,
      notificationLabelOf: (kind) =>
        ({
          mention: t('console.workspace.notifications.kind-mention'),
          invitation: t('console.workspace.notifications.kind-invitation'),
          moderation: t('console.workspace.notifications.kind-moderation'),
          document: t('console.workspace.notifications.kind-document'),
          reminder: t('console.workspace.notifications.kind-reminder'),
        })[kind],
    })
  }, [
    orgSlug,
    documents,
    channelsById,
    channelsByRoomId,
    copy,
    docCommentsVersion,
    feedSnapshot.items,
    matrixSnapshot,
    reminders,
    store,
    t,
    viewerId,
  ])

  const filtered = useMemo(() => {
    const needle = query.trim().toLowerCase()
    return items.filter((item) => {
      if (tab !== 'all' && item.category !== tab) return false
      if (!needle) return true
      return `${item.title} ${item.snippet}`.toLowerCase().includes(needle)
    })
  }, [items, query, tab])

  const activateItem = (item: UnifiedInboxItem) => {
    if (item.notification) {
      void source.markRead([item.notification.id])
      if (item.notification.kind === 'reminder') {
        setTab('reminders')
        return
      }
      if (onOpenNotification) {
        onOpenChange(false)
        onOpenNotification(item.notification)
      }
      return
    }
    if (item.id.startsWith('invite:') && item.roomId && onSelectInvite) {
      onOpenChange(false)
      onSelectInvite(item.roomId)
      return
    }
    if (item.documentId && onOpenDocumentId) {
      onOpenChange(false)
      onOpenDocumentId(item.documentId)
      return
    }
    if (item.roomId && onOpenRoom) {
      onOpenChange(false)
      onOpenRoom(item.roomId, item.threadRootEventId)
    }
  }

  return (
    <Dialog
      {...(returnFocusTo ? { returnFocusTo } : {})}
      open={open}
      onOpenChange={onOpenChange}
      title={copy.title}
      closeLabel={copy.close}
    >
      <div data-testid="unified-inbox-modal" className="flex flex-col gap-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <p className="text-xs text-c-ink-2">{copy.subtitle}</p>
          <Button
            size="sm"
            variant="secondary"
            disabled={feedSnapshot.unread === 0}
            onClick={() => void source.markAllRead()}
          >
            {copy.markAllRead}
          </Button>
        </div>

        <input
          type="search"
          data-testid="unified-inbox-search"
          value={query}
          onChange={(event) => setQuery(event.target.value)}
          placeholder={copy.searchPlaceholder}
          aria-label={copy.searchPlaceholder}
          className="min-h-10 rounded-md border border-c-border-input bg-c-sunken px-3 text-sm text-c-ink focus-visible:border-c-accent-ink focus-visible:ring focus-visible:outline-hidden"
        />

        <div
          role="tablist"
          aria-label={copy.filterLabel}
          className="flex flex-wrap items-center gap-1"
        >
          {TABS.map((key, index) => {
            const count =
              key === 'all' ? items.length : items.filter((entry) => entry.category === key).length
            const selected = tab === key
            return (
              <button
                key={key}
                type="button"
                role="tab"
                id={`${tabsId}-tab-${key}`}
                aria-controls={`${tabsId}-panel`}
                tabIndex={selected ? 0 : -1}
                ref={(element) => {
                  if (element) tabRefs.current.set(key, element)
                  else tabRefs.current.delete(key)
                }}
                onKeyDown={(event) => {
                  const nextIndex =
                    event.key === 'Home'
                      ? 0
                      : event.key === 'End'
                        ? TABS.length - 1
                        : event.key === 'ArrowRight'
                          ? (index + 1) % TABS.length
                          : event.key === 'ArrowLeft'
                            ? (index + TABS.length - 1) % TABS.length
                            : null
                  if (nextIndex === null) return
                  event.preventDefault()
                  const next = TABS[nextIndex]!
                  setTab(next)
                  tabRefs.current.get(next)?.focus()
                }}
                aria-selected={selected}
                data-testid={`unified-inbox-tab-${key}`}
                onClick={() => setTab(key)}
                className={cx(
                  'inline-flex min-h-8 items-center gap-1 rounded-full border px-3 py-1 text-xs font-semibold focus-visible:ring focus-visible:outline-hidden',
                  TOUCH_TARGET,
                  selected
                    ? 'border-c-accent-ink bg-c-accent-soft text-c-accent-ink'
                    : 'border-c-border-soft bg-c-surface text-c-ink-2 hover:bg-c-muted hover:text-c-ink'
                )}
              >
                <span>{copy.tabs[key]}</span>
                <span className="font-mono text-xs tabular-nums">{count}</span>
              </button>
            )
          })}
        </div>

        <form
          className="flex flex-wrap items-center gap-2 rounded-md border border-c-border-soft bg-c-sunken p-2"
          onSubmit={(event) => {
            event.preventDefault()
            if (!reminderTitle.trim()) return
            remindersStore.add({ title: reminderTitle, dueInMinutes: dueMinutes })
            setReminderTitle('')
          }}
        >
          <input
            type="text"
            data-testid="unified-inbox-reminder-input"
            maxLength={200}
            value={reminderTitle}
            onChange={(event) => setReminderTitle(event.target.value)}
            placeholder={copy.reminderInputPlaceholder}
            aria-label={copy.reminderInputPlaceholder}
            className="min-h-8 min-w-[180px] flex-1 rounded-md border border-c-border-input bg-c-surface px-2 text-xs text-c-ink focus-visible:border-c-accent-ink focus-visible:ring focus-visible:outline-hidden"
          />
          <select
            value={String(dueMinutes)}
            aria-label={copy.badges.reminder}
            onChange={(event) => setDueMinutes(event.target.value === '1440' ? 1440 : 60)}
            className="h-8 rounded-md border border-c-border-input bg-c-surface px-2 text-xs text-c-ink focus-visible:ring focus-visible:outline-hidden"
          >
            <option value="60">{copy.reminderDue1h}</option>
            <option value="1440">{copy.reminderDueTomorrow}</option>
          </select>
          <Button size="sm" type="submit" disabled={!reminderTitle.trim()}>
            {copy.reminderAdd}
          </Button>
        </form>

        <div
          role="tabpanel"
          id={`${tabsId}-panel`}
          aria-labelledby={`${tabsId}-tab-${tab}`}
          tabIndex={0}
        >
          {filtered.length === 0 ? (
            <p data-testid="unified-inbox-empty" className="py-6 text-center text-sm text-c-ink-3">
              {items.length === 0 ? copy.emptyAll : copy.emptyFiltered}
            </p>
          ) : (
            <ul
              data-testid="unified-inbox-list"
              className="flex max-h-[360px] flex-col divide-y divide-c-border-soft overflow-y-auto rounded-md border border-c-border-soft bg-c-surface"
            >
              {filtered.map((item) => {
                const canJump =
                  (item.notification !== undefined && onOpenNotification !== undefined) ||
                  (item.id.startsWith('invite:') && onSelectInvite !== undefined) ||
                  (item.documentId !== undefined && onOpenDocumentId !== undefined) ||
                  (item.roomId !== undefined && onOpenRoom !== undefined)

                return (
                  <li
                    key={item.id}
                    data-testid={`unified-inbox-item-${item.id}`}
                    className="flex shrink-0 items-center justify-between gap-2 px-3 py-2"
                  >
                    {canJump ? (
                      <button
                        type="button"
                        onClick={() => activateItem(item)}
                        className={cx(
                          'flex min-w-0 flex-1 flex-col gap-1 rounded-sm py-1 text-left hover:bg-c-muted focus-visible:ring focus-visible:outline-hidden',
                          TOUCH_TARGET
                        )}
                      >
                        <span className="flex items-center gap-2">
                          <span className="rounded-full bg-c-muted px-2 py-[2px] font-mono text-xs font-medium text-c-ink-2">
                            {item.badge}
                          </span>
                          <span
                            className={cx(
                              'min-w-0 flex-1 truncate text-sm',
                              item.unread ? 'font-semibold text-c-ink' : 'text-c-ink-2'
                            )}
                          >
                            {item.title}
                          </span>
                        </span>
                        {item.snippet ? (
                          <span className="truncate text-xs text-c-ink-3">{item.snippet}</span>
                        ) : null}
                      </button>
                    ) : (
                      <div className="flex min-w-0 flex-1 flex-col gap-1 py-1">
                        <span className="flex items-center gap-2">
                          <span className="rounded-full bg-c-muted px-2 py-[2px] font-mono text-xs font-medium text-c-ink-2">
                            {item.badge}
                          </span>
                          <span
                            className={cx(
                              'min-w-0 flex-1 truncate text-sm',
                              item.unread ? 'font-semibold text-c-ink' : 'text-c-ink-2'
                            )}
                          >
                            {item.title}
                          </span>
                        </span>
                        {item.snippet ? (
                          <span className="truncate text-xs text-c-ink-3">{item.snippet}</span>
                        ) : null}
                      </div>
                    )}

                    {item.reminderId ? (
                      <div className="flex shrink-0 items-center gap-1">
                        <Button
                          size="sm"
                          variant="secondary"
                          onClick={() => remindersStore.toggleComplete(item.reminderId!)}
                        >
                          {copy.reminderDone}
                        </Button>
                        <Button
                          size="sm"
                          variant="tertiary"
                          onClick={() => remindersStore.remove(item.reminderId!)}
                        >
                          {copy.reminderDismiss}
                        </Button>
                      </div>
                    ) : null}
                  </li>
                )
              })}
            </ul>
          )}
        </div>
      </div>
    </Dialog>
  )
}

export default UnifiedInboxModal
