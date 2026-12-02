import type { Doc } from 'yjs'
import { documentCommentSchema, type DocumentComment } from './documentComments'
import type { DocumentCommentsStore } from './documentCommentsStore'

/** Each changed comment is replaced independently, preserving concurrent additions. */
export function bindAnchoredComments(
  ydoc: Doc,
  store: DocumentCommentsStore,
  scope: {
    orgSlug: string
    documentId: string
    title: string
    channelId?: string | null | undefined
  },
  options: { canEdit?: boolean; permitsPlaintext?: () => boolean } = {}
): { update: (comments: readonly DocumentComment[]) => void; destroy: () => void } {
  const shared = ydoc.getArray<Record<string, unknown>>('anchoredComments')
  const origin = {}
  const read = (): DocumentComment[] => {
    const byId = new Map<string, DocumentComment>()
    for (const raw of shared.toArray()) {
      const checked = documentCommentSchema.safeParse(raw)
      if (checked.success) byId.set(checked.data.id, checked.data)
    }
    return [...byId.values()]
  }
  const receive = () => {
    if (options.permitsPlaintext?.() === false) {
      store.purgeDocument(scope.documentId, scope.orgSlug)
      return
    }
    store.setComments(scope.documentId, scope.title, read(), scope)
  }
  const update = (comments: readonly DocumentComment[]) => {
    if (options.canEdit === false || options.permitsPlaintext?.() === false) return
    ydoc.transact(() => {
      for (const raw of comments) {
        const checked = documentCommentSchema.safeParse(raw)
        if (!checked.success) continue
        const next = checked.data
        const entries = shared.toArray()
        const index = entries.findLastIndex((entry) => {
          const parsed = documentCommentSchema.safeParse(entry)
          return parsed.success && parsed.data.id === next.id
        })
        if (index >= 0) {
          const previous = documentCommentSchema.safeParse(entries[index])
          if (previous.success && JSON.stringify(previous.data) === JSON.stringify(next)) continue
          shared.delete(index, 1)
          shared.insert(index, [next])
        } else {
          shared.push([next])
        }
      }
    }, origin)
  }
  shared.observe(receive)
  // Restore ordinary local comments without overwriting an existing collaborative entry.
  const existingIds = new Set(read().map((entry) => entry.id))
  update(
    store.getComments(scope.documentId, scope.orgSlug).filter((entry) => !existingIds.has(entry.id))
  )
  receive()
  return { update, destroy: () => shared.unobserve(receive) }
}
