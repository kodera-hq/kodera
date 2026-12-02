import { registerLocalSessionCleanup } from '@/auth/localSession'
import { documentCommentSchema, type DocumentComment } from './documentComments'

export interface StoredDocumentCommentEntry {
  readonly orgSlug: string
  readonly channelId?: string | null | undefined
  readonly documentId: string
  readonly documentTitle: string
  readonly comment: DocumentComment
}

const STORAGE_KEY = 'kodera.docs.anchored-comments.v1'
const MAX_TRACKED_DOCUMENTS = 64
const MAX_COMMENTS_PER_DOCUMENT = 100

export interface DocBucket {
  readonly orgSlug: string
  readonly documentId: string
  readonly channelId?: string | null | undefined
  readonly title: string
  readonly comments: readonly DocumentComment[]
}

export class DocumentCommentsStore {
  #buckets = new Map<string, DocBucket>()
  #hydrated = false
  #listeners = new Set<() => void>()
  #version = 0

  #ensureHydrated() {
    if (this.#hydrated) return
    this.#hydrated = true
    if (typeof window === 'undefined') return
    try {
      const raw = window.localStorage.getItem(STORAGE_KEY)
      if (!raw) return
      const parsed = JSON.parse(raw) as unknown
      if (!parsed || typeof parsed !== 'object') return
      for (const value of Object.values(parsed as Record<string, unknown>).slice(
        -MAX_TRACKED_DOCUMENTS
      )) {
        if (!value || typeof value !== 'object') continue
        const rec = value as Partial<DocBucket>
        // Unscoped legacy buckets cannot be assigned safely to an organisation.
        if (
          typeof rec.orgSlug !== 'string' ||
          !rec.orgSlug ||
          typeof rec.documentId !== 'string' ||
          !rec.documentId
        )
          continue
        if (!Array.isArray(rec.comments)) continue
        const valid = this.#validate(rec.comments)
        if (valid.length > 0) {
          this.#buckets.set(this.#key(rec.documentId, rec.orgSlug), {
            orgSlug: rec.orgSlug,
            documentId: rec.documentId,
            channelId: typeof rec.channelId === 'string' ? rec.channelId : null,
            title:
              typeof rec.title === 'string' && rec.title.trim()
                ? rec.title.slice(0, 120)
                : rec.documentId,
            comments: valid,
          })
        }
      }
    } catch {
      this.#buckets.clear()
    }
  }

  #key(documentId: string, orgSlug: string): string {
    return JSON.stringify([orgSlug, documentId])
  }

  #validate(comments: readonly unknown[]): DocumentComment[] {
    return comments.slice(0, MAX_COMMENTS_PER_DOCUMENT).flatMap((entry) => {
      const checked = documentCommentSchema.safeParse(entry)
      return checked.success ? [checked.data] : []
    })
  }

  #persist() {
    if (typeof window === 'undefined') return
    try {
      if (this.#buckets.size === 0) {
        window.localStorage.removeItem(STORAGE_KEY)
        return
      }
      const out: Record<string, DocBucket> = {}
      for (const [docId, bucket] of this.#buckets) {
        if (bucket.comments.length > 0) out[docId] = bucket
      }
      window.localStorage.setItem(STORAGE_KEY, JSON.stringify(out))
    } catch {
      // Ignore storage quota errors in restricted browsers.
    }
  }

  #notify() {
    this.#version += 1
    for (const listener of this.#listeners) listener()
  }

  subscribe = (listener: () => void): (() => void) => {
    this.#listeners.add(listener)
    return () => this.#listeners.delete(listener)
  }

  getVersion = (): number => {
    this.#ensureHydrated()
    return this.#version
  }

  getComments(documentId: string, orgSlug = 'default'): readonly DocumentComment[] {
    this.#ensureHydrated()
    return this.#buckets.get(this.#key(documentId, orgSlug))?.comments ?? []
  }

  setComments(
    documentId: string,
    documentTitle: string,
    comments: readonly DocumentComment[],
    options?: {
      readonly confidential?: boolean | undefined
      readonly orgSlug?: string | undefined
      readonly channelId?: string | null | undefined
    }
  ): void {
    this.#ensureHydrated()
    const orgSlug = options?.orgSlug ?? 'default'
    const key = this.#key(documentId, orgSlug)
    if (options?.confidential) {
      if (this.#buckets.delete(key)) {
        this.#persist()
        this.#notify()
      }
      return
    }
    const sanitized = this.#validate(comments)
    if (sanitized.length === 0) {
      this.#buckets.delete(key)
    } else {
      this.#buckets.delete(key)
      this.#buckets.set(key, {
        orgSlug,
        documentId,
        channelId: options?.channelId ?? null,
        title: documentTitle.trim().slice(0, 120) || 'Document',
        comments: sanitized,
      })
      while (this.#buckets.size > MAX_TRACKED_DOCUMENTS) {
        const oldest = this.#buckets.keys().next().value
        if (oldest === undefined) break
        this.#buckets.delete(oldest)
      }
    }
    this.#persist()
    this.#notify()
  }

  purgeDocument(documentId: string, orgSlug = 'default'): void {
    this.#ensureHydrated()
    const key = this.#key(documentId, orgSlug)
    if (this.#buckets.delete(key)) {
      this.#persist()
      this.#notify()
    }
  }

  purgeWhere(predicate: (bucket: DocBucket) => boolean): void {
    this.#ensureHydrated()
    let changed = false
    for (const [key, bucket] of this.#buckets) {
      if (predicate(bucket)) {
        this.#buckets.delete(key)
        changed = true
      }
    }
    if (changed) {
      this.#persist()
      this.#notify()
    }
  }

  listUnresolved(): readonly StoredDocumentCommentEntry[] {
    this.#ensureHydrated()
    const entries: StoredDocumentCommentEntry[] = []
    for (const bucket of this.#buckets.values()) {
      for (const comment of bucket.comments) {
        if (!comment.resolved) {
          entries.push({
            orgSlug: bucket.orgSlug,
            channelId: bucket.channelId,
            documentId: bucket.documentId,
            documentTitle: bucket.title,
            comment,
          })
        }
      }
    }
    return entries
  }

  reset(): void {
    this.#buckets.clear()
    this.#hydrated = true
    if (typeof window !== 'undefined') {
      try {
        window.localStorage.removeItem(STORAGE_KEY)
      } catch {
        // Ignore storage errors on teardown.
      }
    }
    this.#notify()
  }
}

export const defaultDocumentCommentsStore = new DocumentCommentsStore()

registerLocalSessionCleanup(() => {
  defaultDocumentCommentsStore.reset()
})
