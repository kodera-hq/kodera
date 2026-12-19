// The member's notifications, as Core keeps them (Core API `listNotifications`): one small
// store per page, read by the notification center with `useSyncExternalStore`. It asks Core
// when the center mounts, every minute while the page is shown, on explicit `loadMore`, and
// after marking read. What Core returns is checked item by item; unknown kinds are dropped.

import { coreApi } from '../../api/client'
import { mutate } from '../../api/mutations'
import type { components } from '../../api/schema'

export type Notification = components['schemas']['Notification']

const NOTIFICATION_KIND_RECORD = {
  mention: true,
  invitation: true,
  moderation: true,
  document: true,
  reminder: true,
} as const satisfies Record<Notification['kind'], true>

export const NOTIFICATION_KINDS = Object.keys(
  NOTIFICATION_KIND_RECORD
) as readonly Notification['kind'][]
export const POLL_MS = 60_000
const PAGE = 50
const MARK_READ_CHUNK = 200
export const MAX_LOADED_ITEMS = 500

export interface FeedSnapshot {
  status: 'loading' | 'ready' | 'unavailable'
  items: readonly Notification[]
  unread: number
  hasMore: boolean
  loadingMore: boolean
  loadMoreFailed: boolean
}

function dedupeById(items: readonly Notification[]): Notification[] {
  const seen = new Set<string>()
  const out: Notification[] = []
  for (const item of items) {
    if (seen.has(item.id)) continue
    seen.add(item.id)
    out.push(item)
  }
  return out
}

function checked(value: unknown): Notification | null {
  if (value === null || typeof value !== 'object') return null
  const item = value as Record<string, unknown>
  if (typeof item['id'] !== 'string' || typeof item['resourceId'] !== 'string') return null
  if (!(NOTIFICATION_KINDS as readonly unknown[]).includes(item['kind'])) return null
  if (typeof item['createdAt'] !== 'string' || Number.isNaN(Date.parse(item['createdAt'])))
    return null
  if (item['readAt'] !== null && typeof item['readAt'] !== 'string') return null
  return item as unknown as Notification
}

interface ParsedPage {
  items: Notification[]
  nextCursor: string | null
  hasMore: boolean
}

function parsePage(raw: unknown): ParsedPage {
  const page = raw as { data?: unknown; next_cursor?: unknown; has_more?: unknown } | undefined
  const items = Array.isArray(page?.data)
    ? page.data.flatMap((value) => {
        const item = checked(value)
        return item === null ? [] : [item]
      })
    : []
  const nextCursor =
    typeof page?.next_cursor === 'string' && page.next_cursor.length > 0 ? page.next_cursor : null
  const hasMore = page?.has_more === true && nextCursor !== null
  return { items, nextCursor: hasMore ? nextCursor : null, hasMore }
}

type List = (cursor?: string) => Promise<unknown>
type MarkRead = (ids: string[]) => Promise<unknown>

export class NotificationFeed {
  #snapshot: FeedSnapshot = {
    status: 'loading',
    items: [],
    unread: 0,
    hasMore: false,
    loadingMore: false,
    loadMoreFailed: false,
  }
  #listeners = new Set<() => void>()
  #list: List
  #markRead: MarkRead
  #refreshSerial = 0
  #paginationEpoch = 0
  #loadMoreSeq = 0
  #mutationSeq = 0
  #resetGeneration = 0
  #hasLoadedOlderPages = false
  #nextCursor: string | null = null
  #readOverrides = new Map<string, { stamp: string; seq: number; inFlight: boolean }>()

  constructor(list: List = listFromCore, markRead: MarkRead = markReadInCore) {
    this.#list = list
    this.#markRead = markRead
  }

  subscribe = (listener: () => void): (() => void) => {
    this.#listeners.add(listener)
    return () => this.#listeners.delete(listener)
  }

  getSnapshot = (): FeedSnapshot => this.#snapshot

  reset(): void {
    ++this.#resetGeneration
    ++this.#refreshSerial
    ++this.#paginationEpoch
    ++this.#loadMoreSeq
    ++this.#mutationSeq
    this.#hasLoadedOlderPages = false
    this.#nextCursor = null
    this.#readOverrides.clear()
    this.#publish({
      status: 'loading',
      items: [],
      unread: 0,
      hasMore: false,
      loadingMore: false,
      loadMoreFailed: false,
    })
  }

  async refresh(): Promise<void> {
    const generation = this.#resetGeneration
    const serial = ++this.#refreshSerial
    const mutationSeqAtStart = this.#mutationSeq
    try {
      const parsed = parsePage(await this.#list())
      if (generation !== this.#resetGeneration || serial !== this.#refreshSerial) return
      const freshPage1 = dedupeById(parsed.items).map((item) => {
        const override = this.#readOverrides.get(item.id)
        if (override === undefined) return item
        if (item.readAt === null && (override.inFlight || override.seq > mutationSeqAtStart)) {
          return { ...item, readAt: override.stamp }
        }
        if (!override.inFlight && override.seq <= mutationSeqAtStart) {
          this.#readOverrides.delete(item.id)
        }
        return item
      })
      let items: Notification[]
      let hasMore: boolean
      let loadingMore = false
      const existingIds = new Set(this.#snapshot.items.map((item) => item.id))
      const hasOverlap = freshPage1.some((item) => existingIds.has(item.id))
      if (
        parsed.hasMore &&
        this.#hasLoadedOlderPages &&
        this.#snapshot.items.length > 0 &&
        hasOverlap
      ) {
        const freshIds = new Set(freshPage1.map((item) => item.id))
        let lastOverlapIndex = -1
        for (let idx = 0; idx < this.#snapshot.items.length; idx += 1) {
          if (freshIds.has(this.#snapshot.items[idx]!.id)) lastOverlapIndex = idx
        }
        const olderKept = this.#snapshot.items
          .slice(lastOverlapIndex + 1)
          .filter((item) => !freshIds.has(item.id))
        items = [...freshPage1, ...olderKept].slice(0, MAX_LOADED_ITEMS)
        if (items.length >= MAX_LOADED_ITEMS) {
          ++this.#paginationEpoch
          this.#nextCursor = null
        } else {
          loadingMore = this.#snapshot.loadingMore
        }
        hasMore = this.#nextCursor !== null && items.length < MAX_LOADED_ITEMS
      } else {
        ++this.#paginationEpoch
        this.#hasLoadedOlderPages = false
        items = freshPage1.slice(0, MAX_LOADED_ITEMS)
        hasMore = parsed.hasMore && items.length < MAX_LOADED_ITEMS
        this.#nextCursor = hasMore ? parsed.nextCursor : null
      }
      this.#publish({
        status: 'ready',
        items,
        unread: items.filter((i) => i.readAt === null).length,
        hasMore,
        loadingMore,
        loadMoreFailed: false,
      })
    } catch {
      if (generation !== this.#resetGeneration || serial !== this.#refreshSerial) return
      this.#publish({ ...this.#snapshot, status: 'unavailable' })
    }
  }

  /** Appends the next cursor page without discarding already loaded items. */
  async loadMore(): Promise<void> {
    if (this.#snapshot.loadingMore || this.#nextCursor === null) return
    if (this.#snapshot.items.length >= MAX_LOADED_ITEMS) {
      this.#nextCursor = null
      if (this.#snapshot.hasMore) {
        this.#publish({ ...this.#snapshot, hasMore: false, loadMoreFailed: false })
      }
      return
    }
    const generation = this.#resetGeneration
    const epoch = this.#paginationEpoch
    const seq = ++this.#loadMoreSeq
    const mutationSeqAtStart = this.#mutationSeq
    const cursor = this.#nextCursor
    this.#publish({ ...this.#snapshot, loadingMore: true, loadMoreFailed: false })
    try {
      const parsed = parsePage(await this.#list(cursor))
      if (generation !== this.#resetGeneration || epoch !== this.#paginationEpoch) {
        if (
          generation === this.#resetGeneration &&
          seq === this.#loadMoreSeq &&
          this.#snapshot.loadingMore
        ) {
          this.#publish({ ...this.#snapshot, loadingMore: false })
        }
        return
      }
      const seen = new Set(this.#snapshot.items.map((item) => item.id))
      const appended = parsed.items
        .filter((item) => {
          if (seen.has(item.id)) return false
          seen.add(item.id)
          return true
        })
        .map((item) => {
          const override = this.#readOverrides.get(item.id)
          if (
            override !== undefined &&
            item.readAt === null &&
            (override.inFlight || override.seq > mutationSeqAtStart)
          ) {
            return { ...item, readAt: override.stamp }
          }
          return item
        })
      const merged = [...this.#snapshot.items, ...appended].slice(0, MAX_LOADED_ITEMS)
      const progressed = parsed.nextCursor !== null && parsed.nextCursor !== cursor
      const hasMore = parsed.hasMore && progressed && merged.length < MAX_LOADED_ITEMS
      this.#hasLoadedOlderPages = true
      this.#nextCursor = hasMore ? parsed.nextCursor : null
      this.#publish({
        status: this.#snapshot.status === 'unavailable' ? 'unavailable' : 'ready',
        items: merged,
        unread: merged.filter((i) => i.readAt === null).length,
        hasMore,
        loadingMore: false,
        loadMoreFailed: false,
      })
    } catch {
      if (generation !== this.#resetGeneration || epoch !== this.#paginationEpoch) {
        if (
          generation === this.#resetGeneration &&
          seq === this.#loadMoreSeq &&
          this.#snapshot.loadingMore
        ) {
          this.#publish({ ...this.#snapshot, loadingMore: false })
        }
        return
      }
      this.#publish({ ...this.#snapshot, loadingMore: false, loadMoreFailed: true })
    }
  }

  /** Marks every unread one read: at once on screen, then in Core; a refusal shows them again. */
  async markAllRead(now = new Date()): Promise<void> {
    await this.markRead(
      this.#snapshot.items.filter((item) => item.readAt === null).map((item) => item.id),
      now
    )
  }

  /** Marks the given unread ones read, batching chunks of <= 200 to match Core API limits. */
  async markRead(wanted: readonly string[], now = new Date()): Promise<void> {
    const asked = new Set(wanted)
    const ids = this.#snapshot.items
      .filter((item) => item.readAt === null && asked.has(item.id))
      .map((item) => item.id)
    if (ids.length === 0) return
    const generation = this.#resetGeneration
    const seq = ++this.#mutationSeq
    const stamp = now.toISOString()
    for (const id of ids) {
      this.#readOverrides.set(id, { stamp, seq, inFlight: true })
    }
    const marked = new Set(ids)
    const before = this.#snapshot
    const items = before.items.map((item) =>
      marked.has(item.id) ? { ...item, readAt: stamp } : item
    )
    this.#publish({
      ...before,
      items,
      unread: items.filter((item) => item.readAt === null).length,
    })
    for (let offset = 0; offset < ids.length; offset += MARK_READ_CHUNK) {
      if (generation !== this.#resetGeneration) return
      const chunk = ids.slice(offset, offset + MARK_READ_CHUNK)
      try {
        await this.#markRead(chunk)
        if (generation !== this.#resetGeneration) return
        const committedSeq = ++this.#mutationSeq
        for (const id of chunk) {
          const current = this.#readOverrides.get(id)
          if (current?.stamp === stamp) {
            this.#readOverrides.set(id, { stamp, seq: committedSeq, inFlight: false })
          }
        }
      } catch {
        if (generation !== this.#resetGeneration) return
        for (const id of chunk) {
          if (this.#readOverrides.get(id)?.stamp === stamp) {
            this.#readOverrides.delete(id)
          }
        }
        const failed = new Set(chunk)
        const restored = this.#snapshot.items.map((item) =>
          failed.has(item.id) && item.readAt === stamp ? { ...item, readAt: null } : item
        )
        this.#publish({
          ...this.#snapshot,
          items: restored,
          unread: restored.filter((item) => item.readAt === null).length,
        })
      }
    }
  }

  #publish(snapshot: FeedSnapshot) {
    this.#snapshot = snapshot
    for (const listener of this.#listeners) listener()
  }
}

async function listFromCore(cursor?: string): Promise<unknown> {
  const { data } = await coreApi().GET('/notifications', {
    params: { query: cursor === undefined ? { limit: PAGE } : { limit: PAGE, cursor } },
  })
  if (data === undefined) throw new Error('notifications-unavailable')
  return data
}

function markReadInCore(ids: string[]): Promise<unknown> {
  return mutate(
    { method: 'post', path: '/notifications/read' },
    { params: { header: { 'Idempotency-Key': crypto.randomUUID() } }, body: { ids } }
  )
}
