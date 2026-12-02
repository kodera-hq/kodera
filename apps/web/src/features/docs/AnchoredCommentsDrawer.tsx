import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Avatar } from '@/ui/Avatar/Avatar'
import { Button } from '@/ui/Button/Button'
import { StudioGlyph } from '@/ui/icons/StudioGlyph'
import { TOUCH_TARGET } from '@/ui/touchTarget'
import { safeDisplayName } from '../espace/memberName'
import { studioMessages } from '../workspace/studioMessages'
import type { DocumentComment, DocumentMember } from './documentComments'

const MAX_QUOTE_LENGTH = 280

export interface AnchoredCommentsDrawerProps {
  readonly documentId: string
  readonly canComment: boolean
  readonly author: DocumentMember
  readonly comments: readonly DocumentComment[]
  readonly onCommentsChange: (next: readonly DocumentComment[]) => void
}

export function AnchoredCommentsDrawer({
  documentId,
  canComment,
  author,
  comments,
  onCommentsChange,
}: AnchoredCommentsDrawerProps) {
  const { i18n } = useTranslation()
  const isEnglish = i18n.resolvedLanguage === 'en'
  const copy = studioMessages[isEnglish ? 'en' : 'fr']
  const [draft, setDraft] = useState<{ docId: string; body: string; selectedQuote: string }>({
    docId: documentId,
    body: '',
    selectedQuote: '',
  })
  const body = draft.docId === documentId ? draft.body : ''
  const selectedQuote = draft.docId === documentId ? draft.selectedQuote : ''

  useEffect(() => {
    const captureSelection = () => {
      const sel = window.getSelection?.()
      if (!sel || sel.isCollapsed) return
      const anchorEl =
        sel.anchorNode instanceof Element ? sel.anchorNode : sel.anchorNode?.parentElement
      if (!anchorEl?.closest('[data-testid="docs-paper-canvas"]')) return
      const raw = sel.toString().trim()
      if (raw.length > 0) {
        const nextQuote = raw.slice(0, MAX_QUOTE_LENGTH)
        setDraft((prev) => ({
          docId: documentId,
          body: prev.docId === documentId ? prev.body : '',
          selectedQuote: nextQuote,
        }))
      }
    }
    document.addEventListener('selectionchange', captureSelection)
    return () => document.removeEventListener('selectionchange', captureSelection)
  }, [documentId])

  const unresolvedCount = comments.filter((entry) => !entry.resolved).length

  return (
    <aside
      aria-label={copy.comments}
      data-testid="docs-anchored-comments-drawer"
      className="sticky top-4 flex w-[264px] shrink-0 flex-col gap-3 rounded-lg border border-c-border-soft bg-c-sunken p-3 narrow:w-full"
    >
      <div className="flex items-center justify-between gap-2">
        <h3 className="flex items-center gap-2 text-xs font-semibold text-c-ink">
          <StudioGlyph name="message" />
          <span>{copy.comments}</span>
        </h3>
        <span className="rounded-full bg-c-muted px-2 py-1 font-mono text-xs text-c-ink-2 tabular-nums">
          {unresolvedCount}
        </span>
      </div>

      {comments.length === 0 ? (
        <p className="text-xs text-c-ink-3">{copy.noComments}</p>
      ) : (
        <ul className="flex max-h-[360px] flex-col gap-3 overflow-y-auto">
          {comments.map((comment) => {
            const authorLabel = safeDisplayName(comment.authorName, comment.authorId)
            return (
              <li
                key={comment.id}
                data-testid={`docs-anchored-comment-${comment.id}`}
                className="flex flex-col gap-2 rounded-md border border-c-border-soft bg-c-surface p-3 text-xs text-c-ink"
              >
                <div className="flex items-center gap-2">
                  <Avatar name={authorLabel} identity={comment.authorId} size="md" />
                  <div className="min-w-0 flex-1">
                    <strong className="block truncate">{authorLabel}</strong>
                    <span className="text-xs text-c-ink-3">{comment.createdAtLabel}</span>
                  </div>
                </div>
                {comment.quote ? (
                  <blockquote className="border-l-2 border-c-accent-ink pl-2 text-xs break-words text-c-ink-2">
                    {comment.quote}
                  </blockquote>
                ) : null}
                <p className="break-words whitespace-pre-wrap text-c-ink">{comment.body}</p>
                {canComment ? (
                  <button
                    type="button"
                    aria-pressed={comment.resolved}
                    onClick={() =>
                      onCommentsChange(
                        comments.map((entry) =>
                          entry.id === comment.id ? { ...entry, resolved: !entry.resolved } : entry
                        )
                      )
                    }
                    className={`min-h-8 self-start rounded-sm px-2 text-xs font-semibold text-c-accent-ink hover:bg-c-muted focus-visible:ring focus-visible:outline-hidden ${TOUCH_TARGET}`}
                  >
                    {comment.resolved ? copy.reopen : copy.resolve}
                  </button>
                ) : comment.resolved ? (
                  <span className="text-xs text-c-ink-3">{copy.resolved}</span>
                ) : null}
              </li>
            )
          })}
        </ul>
      )}

      {canComment ? (
        <form
          className="flex flex-col gap-2 border-t border-c-border-soft pt-3"
          onSubmit={(event) => {
            event.preventDefault()
            if (!body.trim() || comments.length >= 100) return
            const nowLabel = new Intl.DateTimeFormat(isEnglish ? 'en' : 'fr', {
              dateStyle: 'short',
              timeStyle: 'short',
            }).format(new Date())
            onCommentsChange([
              ...comments,
              {
                id: crypto.randomUUID(),
                authorId: author.userId,
                authorName: safeDisplayName(author.name, author.userId),
                createdAtLabel: nowLabel,
                createdAtMs: Date.now(),
                body: body.trim(),
                resolved: false,
                ...(selectedQuote ? { quote: selectedQuote } : {}),
              },
            ])
            setDraft({ docId: documentId, body: '', selectedQuote: '' })
          }}
        >
          {selectedQuote ? (
            <div className="flex items-start justify-between gap-2 rounded-sm bg-c-surface p-2">
              <blockquote className="min-w-0 flex-1 border-l-2 border-c-accent-ink pl-2 text-xs break-words text-c-ink-2">
                {selectedQuote}
              </blockquote>
              <button
                type="button"
                aria-label={copy.close}
                onClick={() =>
                  setDraft((prev) => ({
                    docId: documentId,
                    body: prev.docId === documentId ? prev.body : '',
                    selectedQuote: '',
                  }))
                }
                className={`min-h-8 min-w-8 rounded-sm px-1 text-xs text-c-ink-3 hover:text-c-ink focus-visible:ring ${TOUCH_TARGET}`}
              >
                ×
              </button>
            </div>
          ) : (
            <p className="text-xs text-c-ink-3">{copy.emptyQuoteHint}</p>
          )}
          <label className="flex flex-col gap-1 text-xs font-medium text-c-ink-2">
            <span>{copy.commentBody}</span>
            <textarea
              data-testid="docs-anchored-comment-input"
              value={body}
              maxLength={4000}
              rows={3}
              required
              onChange={(event) => {
                const nextBody = event.target.value
                setDraft((prev) => ({
                  docId: documentId,
                  body: nextBody,
                  selectedQuote: prev.docId === documentId ? prev.selectedQuote : '',
                }))
              }}
              className="w-full rounded-md border border-c-border-input bg-c-surface p-2 text-xs text-c-ink focus-visible:border-c-accent-ink focus-visible:ring focus-visible:outline-hidden"
            />
          </label>
          <Button size="sm" type="submit" disabled={!body.trim() || comments.length >= 100}>
            {copy.addComment}
          </Button>
        </form>
      ) : null}
    </aside>
  )
}
