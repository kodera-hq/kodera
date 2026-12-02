import { registerLocalSessionCleanup } from '../../auth/localSession'

export interface InboxReminder {
  readonly id: string
  readonly title: string
  readonly roomId?: string | undefined
  readonly channelLabel?: string | undefined
  readonly dueAt: string
  readonly createdAt: string
  readonly completedAt: string | null
}

const STORAGE_KEY = 'kodera.inbox.reminders.v1'
const MAX_REMINDERS = 100

function sanitizeReminder(raw: unknown): InboxReminder | null {
  if (!raw || typeof raw !== 'object') return null
  const r = raw as Record<string, unknown>
  if (typeof r['id'] !== 'string' || !r['id']) return null
  if (typeof r['title'] !== 'string' || !r['title'].trim()) return null
  if (typeof r['dueAt'] !== 'string' || Number.isNaN(Date.parse(r['dueAt']))) return null
  if (typeof r['createdAt'] !== 'string' || Number.isNaN(Date.parse(r['createdAt']))) return null
  if (r['completedAt'] !== null && typeof r['completedAt'] !== 'string') return null
  return {
    id: r['id'],
    title: r['title'].trim().slice(0, 200),
    ...(typeof r['roomId'] === 'string' && r['roomId'] ? { roomId: r['roomId'] } : {}),
    ...(typeof r['channelLabel'] === 'string' && r['channelLabel']
      ? { channelLabel: r['channelLabel'].slice(0, 80) }
      : {}),
    dueAt: r['dueAt'],
    createdAt: r['createdAt'],
    completedAt: r['completedAt'],
  }
}

export class RemindersStore {
  #items: readonly InboxReminder[] = []
  #hydrated = false
  #listeners = new Set<() => void>()

  #ensureHydrated() {
    if (this.#hydrated) return
    this.#hydrated = true
    if (typeof window === 'undefined') return
    try {
      const raw = window.localStorage.getItem(STORAGE_KEY)
      if (!raw) return
      const parsed = JSON.parse(raw) as unknown
      if (!Array.isArray(parsed)) return
      this.#items = parsed.slice(0, MAX_REMINDERS).flatMap((entry) => {
        const valid = sanitizeReminder(entry)
        return valid ? [valid] : []
      })
    } catch {
      this.#items = []
    }
  }

  #persist() {
    if (typeof window === 'undefined') return
    try {
      if (this.#items.length === 0) window.localStorage.removeItem(STORAGE_KEY)
      else window.localStorage.setItem(STORAGE_KEY, JSON.stringify(this.#items))
    } catch {
      // Ignore quota errors in restricted browser storage.
    }
  }

  #publish(next: readonly InboxReminder[]) {
    this.#items = next
    this.#persist()
    for (const listener of this.#listeners) listener()
  }

  subscribe = (listener: () => void): (() => void) => {
    this.#listeners.add(listener)
    return () => this.#listeners.delete(listener)
  }

  getSnapshot = (): readonly InboxReminder[] => {
    this.#ensureHydrated()
    return this.#items
  }

  add(input: {
    readonly title: string
    readonly dueInMinutes?: number | undefined
    readonly roomId?: string | undefined
    readonly channelLabel?: string | undefined
    readonly confidential?: boolean | undefined
  }): InboxReminder | null {
    this.#ensureHydrated()
    const cleanTitle = input.confidential
      ? input.channelLabel
        ? `#${input.channelLabel}`
        : ''
      : input.title.trim().slice(0, 200)
    if (!cleanTitle) return null
    const now = new Date()
    const due = new Date(now.getTime() + Math.max(1, input.dueInMinutes ?? 60) * 60_000)
    const reminder: InboxReminder = {
      id: crypto.randomUUID(),
      title: cleanTitle,
      ...(input.roomId ? { roomId: input.roomId } : {}),
      ...(input.channelLabel ? { channelLabel: input.channelLabel.slice(0, 80) } : {}),
      dueAt: due.toISOString(),
      createdAt: now.toISOString(),
      completedAt: null,
    }
    this.#publish([reminder, ...this.#items].slice(0, MAX_REMINDERS))
    return reminder
  }

  toggleComplete(id: string): void {
    this.#ensureHydrated()
    const nowIso = new Date().toISOString()
    this.#publish(
      this.#items.map((item) =>
        item.id === id ? { ...item, completedAt: item.completedAt === null ? nowIso : null } : item
      )
    )
  }

  remove(id: string): void {
    this.#ensureHydrated()
    this.#publish(this.#items.filter((item) => item.id !== id))
  }

  reset(): void {
    this.#hydrated = true
    this.#items = []
    if (typeof window !== 'undefined') {
      try {
        window.localStorage.removeItem(STORAGE_KEY)
      } catch {
        // Ignore storage errors on teardown.
      }
    }
    for (const listener of this.#listeners) listener()
  }
}

export const defaultRemindersStore = new RemindersStore()

registerLocalSessionCleanup(() => {
  defaultRemindersStore.reset()
})
