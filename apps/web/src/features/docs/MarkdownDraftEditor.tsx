import { useId, useRef, useState, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { Button } from '../../ui/Button/Button'
import { Avatar } from '../../ui/Avatar/Avatar'
import { Popover } from '../../ui/Popover/Popover'
import type { DocumentComment, DocumentMember } from './documentComments'
import { Dialog } from '../../ui/Dialog/Dialog'
import { LINK_TEXT } from '../../ui/linkText'
import { StudioGlyph } from '../../ui/icons/StudioGlyph'
import { safeDisplayName } from '../espace/memberName'
import { studioMessages } from '../workspace/studioMessages'
import {
  applyMarkdownCommand,
  markdownState,
  safeDocumentLink,
  type MarkdownCommand,
  type TextSelection,
} from './markdownCommands'

const TOOL =
  'flex min-h-10 min-w-10 items-center justify-center rounded-sm px-2 text-sm text-c-ink hover:bg-c-muted focus-visible:ring focus-visible:outline-hidden disabled:cursor-not-allowed disabled:text-c-ink-3 narrow:min-h-12 narrow:min-w-12'

/** An escaped Markdown subset. No HTML, remote images, or embedded content is interpreted. */
function inline(text: string): ReactNode[] {
  return text
    .split(/(\*\*[^*]+\*\*|_[^_]+_|==[^=]+==|\[[^\]]+\]\(https?:\/\/[^\s()]+\))/g)
    .map((part, index) => {
      if (part.startsWith('**') && part.endsWith('**'))
        return <strong key={index}>{part.slice(2, -2)}</strong>
      if (part.startsWith('_') && part.endsWith('_'))
        return <em key={index}>{part.slice(1, -1)}</em>
      if (part.startsWith('==') && part.endsWith('=='))
        return (
          <mark key={index} className="rounded-sm bg-c-warn-soft px-1 text-c-warn-ink">
            {part.slice(2, -2)}
          </mark>
        )
      const link = /^\[([^\]]+)\]\((.+)\)$/.exec(part)
      // Render the normalized URL returned by the validator, never the raw capture,
      // and re-assert the scheme at the sink so no other value can reach `href`.
      const href = link ? safeDocumentLink(link[2] ?? '') : null
      if (href !== null && (href.startsWith('https://') || href.startsWith('http://')))
        return (
          <a
            key={index}
            className={`${LINK_TEXT.inline} focus-visible:ring`}
            href={href}
            target="_blank"
            rel="noopener noreferrer"
          >
            {link?.[1]}
          </a>
        )
      return part
    })
}

export function MarkdownDraftEditor({
  title,
  channelName,
  content,
  onChange,
  shareAction,
  sourceLabel,
  sourceTestId,
  commentThreads = [],
  onCommentsChange,
  members = [],
  author,
  viewToggle = false,
  hideLocalDisclaimers = false,
}: {
  title: string
  channelName: string
  content: string
  onChange: (text: string) => void
  shareAction?: ReactNode
  sourceLabel?: string
  sourceTestId?: string
  commentThreads?: readonly DocumentComment[]
  onCommentsChange?: (comments: readonly DocumentComment[]) => void
  members?: readonly DocumentMember[]
  author?: DocumentMember | undefined
  viewToggle?: boolean | undefined
  hideLocalDisclaimers?: boolean | undefined
}) {
  const { i18n } = useTranslation()
  const isEnglish = i18n.resolvedLanguage === 'en'
  const copy = studioMessages[isEnglish ? 'en' : 'fr']
  const modeEditLabel = isEnglish ? 'Edit' : 'Éditer'
  const modePreviewLabel = isEnglish ? 'Preview' : 'Aperçu'
  const editor = useRef<HTMLTextAreaElement>(null)
  const mentionCursor = useRef<number | null>(null)
  const linkReturnFocus = useRef<HTMLElement | null>(null)
  const urlField = useRef<HTMLInputElement>(null)
  const commentsId = useId()
  const noticeId = useId()
  const [selection, setSelection] = useState({ start: 0, end: 0 })
  const [activeMode, setActiveMode] = useState<'edit' | 'preview'>('edit')
  const [commentBody, setCommentBody] = useState('')
  const [mentionOpen, setMentionOpen] = useState(false)
  const [favorite, setFavorite] = useState(false)
  const [comments, setComments] = useState(true)
  const [status, setStatus] = useState('')
  const [linkOpen, setLinkOpen] = useState(false)
  const [url, setUrl] = useState('')
  const [linkError, setLinkError] = useState(false)
  const [history, setHistory] = useState<TextSelection[]>([])
  const [future, setFuture] = useState<TextSelection[]>([])
  const state = markdownState(content, selection.start, selection.end)
  const readSelection = () => {
    if (editor.current)
      setSelection({ start: editor.current.selectionStart, end: editor.current.selectionEnd })
  }
  const restore = (next: TextSelection) => {
    onChange(next.text)
    setSelection({ start: next.start, end: next.end })
    requestAnimationFrame(() => {
      editor.current?.focus()
      editor.current?.setSelectionRange(next.start, next.end)
    })
  }
  const commit = (next: TextSelection, focus = true) => {
    if (new TextEncoder().encode(next.text).length > 65_536) {
      setStatus(copy.limit)
      return false
    }
    setHistory([...history.slice(-99), { text: content, ...selection }])
    setFuture([])
    if (focus) restore(next)
    else {
      onChange(next.text)
      setSelection({ start: next.start, end: next.end })
    }
    setStatus(copy.edited)
    return true
  }
  const command = (name: MarkdownCommand) => {
    const start = editor.current?.selectionStart ?? selection.start
    const end = editor.current?.selectionEnd ?? selection.end
    commit(applyMarkdownCommand(content, start, end, name))
  }
  const undo = (redo = false) => {
    const from = redo ? future : history
    const next = from.at(-1)
    if (!next) return
    if (redo) {
      setFuture(future.slice(0, -1))
      setHistory([...history, { text: content, ...selection }])
    } else {
      setHistory(history.slice(0, -1))
      setFuture([...future, { text: content, ...selection }])
    }
    restore(next)
    setStatus(copy.edited)
  }
  const download = () => {
    const href = URL.createObjectURL(new Blob([content], { type: 'text/markdown;charset=utf-8' }))
    const anchor = document.createElement('a')
    anchor.href = href
    anchor.download = 'document.md'
    anchor.click()
    URL.revokeObjectURL(href)
  }
  return (
    <section className="flex min-w-0 flex-col bg-c-surface" data-testid="studio-document">
      <div
        className="flex flex-wrap items-center gap-2 border-b border-c-border-soft px-4 py-2 text-xs text-c-ink-2"
        aria-label={copy.docs}
      >
        <span>#{channelName}</span>
        <span aria-hidden="true">›</span>
        <span>{copy.docs}</span>
        <span aria-hidden="true">›</span>
        <strong className="min-w-0 flex-1 break-words">{title}</strong>
        <button
          type="button"
          className={`${TOOL} ${favorite ? 'bg-c-muted text-c-ink' : ''}`}
          aria-label={copy.favorite}
          aria-pressed={favorite}
          title={copy.favorite}
          onClick={() => setFavorite(!favorite)}
        >
          <StudioGlyph name="star" />
        </button>
        <details>
          <summary className="cursor-pointer rounded-sm p-2 text-c-ink focus-visible:ring">
            {copy.actions}
          </summary>
          <Button variant="secondary" size="sm" onClick={download}>
            {copy.export}
          </Button>
        </details>
      </div>
      <div
        role="group"
        aria-label={copy.toolbar}
        className="flex flex-wrap items-center gap-1 border-b border-c-border-soft px-3 py-2"
      >
        <select
          aria-label={copy.heading}
          value={state.heading}
          onChange={(event) => command(event.target.value as MarkdownCommand)}
          className={`${TOOL} bg-c-surface font-bold`}
        >
          <option value="paragraph">{copy.paragraph}</option>
          <option value="h2">H2</option>
          <option value="h3">H3</option>
        </select>
        <span aria-hidden="true" className="mx-1 h-4 border-l border-c-border-soft" />
        {(['bold', 'italic', 'list', 'task'] as const).map((name) => (
          <button
            key={name}
            type="button"
            className={`${TOOL} ${state[name] ? 'bg-c-muted' : ''}`}
            aria-label={copy[name]}
            title={copy[name]}
            aria-pressed={state[name]}
            onClick={() => command(name)}
          >
            <StudioGlyph name={name} />
          </button>
        ))}
        <button
          type="button"
          className={TOOL}
          aria-label={copy.link}
          title={copy.link}
          onClick={(event) => {
            readSelection()
            linkReturnFocus.current = event.currentTarget
            setUrl('')
            setLinkError(false)
            setLinkOpen(true)
          }}
        >
          <StudioGlyph name="link" />
        </button>
        <Popover
          label={copy.mention}
          open={mentionOpen}
          onOpenChange={setMentionOpen}
          onCloseAutoFocus={(event) => {
            if (mentionCursor.current === null) return
            event.preventDefault()
            editor.current?.focus()
            editor.current?.setSelectionRange(mentionCursor.current, mentionCursor.current)
            mentionCursor.current = null
          }}
          trigger={
            <button
              type="button"
              className={TOOL}
              aria-label={copy.mention}
              disabled={!members.length}
              title={!members.length ? copy.noMembers : copy.mention}
              onClick={readSelection}
            >
              <StudioGlyph name="mention" />
            </button>
          }
        >
          <div className="flex max-h-shell-dock-width flex-col gap-2 overflow-y-auto">
            {members.map((member) => (
              <button
                key={member.userId}
                type="button"
                className="min-h-12 rounded-md px-3 text-left text-sm text-c-ink hover:bg-c-muted focus-visible:ring"
                onClick={() => {
                  const mention = `@${member.name ?? member.userId} `
                  const text =
                    content.slice(0, selection.start) + mention + content.slice(selection.end)
                  const cursor = selection.start + mention.length
                  setMentionOpen(false)
                  if (commit({ text, start: cursor, end: cursor }, false)) {
                    mentionCursor.current = cursor
                  }
                }}
              >
                {member.name ?? member.userId}
              </button>
            ))}
          </div>
        </Popover>
        <button
          type="button"
          className={TOOL}
          aria-label={copy.comments}
          title={copy.comments}
          aria-expanded={comments}
          aria-controls={commentsId}
          onClick={() => setComments(!comments)}
        >
          <StudioGlyph name="message" />
        </button>
        <span aria-hidden="true" className="mx-1 h-4 border-l border-c-border-soft" />
        <div className="ml-auto flex flex-wrap items-center gap-2">
          {viewToggle ? (
            <div
              role="group"
              aria-label={copy.preview}
              className="flex items-center gap-1 rounded-md border border-c-border-soft bg-c-sunken p-1"
            >
              <button
                type="button"
                data-testid="docs-draft-mode-edit"
                aria-pressed={activeMode === 'edit'}
                onClick={() => setActiveMode('edit')}
                className={`min-h-8 rounded-sm px-3 py-1 text-xs font-semibold focus-visible:ring focus-visible:outline-hidden ${
                  activeMode === 'edit'
                    ? 'bg-c-accent-soft text-c-accent-ink'
                    : 'text-c-ink-2 hover:bg-c-surface'
                }`}
              >
                {modeEditLabel}
              </button>
              <button
                type="button"
                data-testid="docs-draft-mode-preview"
                aria-pressed={activeMode === 'preview'}
                onClick={() => setActiveMode('preview')}
                className={`min-h-8 rounded-sm px-3 py-1 text-xs font-semibold focus-visible:ring focus-visible:outline-hidden ${
                  activeMode === 'preview'
                    ? 'bg-c-accent-soft text-c-accent-ink'
                    : 'text-c-ink-2 hover:bg-c-surface'
                }`}
              >
                {modePreviewLabel}
              </button>
            </div>
          ) : null}
          {shareAction ??
            (hideLocalDisclaimers ? null : <p className="text-sm text-c-ink-2">{copy.shareGap}</p>)}
        </div>
      </div>
      <div className="flex min-w-0 gap-6 p-5 narrow:flex-col narrow:p-3">
        <div className="min-w-0 flex-1 rounded-xl bg-c-page px-4 py-6 narrow:px-2 narrow:py-3">
          <div
            data-testid="docs-paper-canvas"
            className="mx-auto flex w-full max-w-[820px] flex-col gap-4 rounded-xl border border-c-border bg-c-surface p-8 shadow-card narrow:p-4"
          >
            <h2 className="text-2xl leading-snug font-extrabold tracking-tight break-words text-c-ink">
              {title}
            </h2>
            {hideLocalDisclaimers ? null : (
              <p id={noticeId} className="text-xs text-c-ink-3">
                {copy.local}
              </p>
            )}
            {!viewToggle || activeMode === 'preview' ? (
              <div
                aria-label={copy.preview}
                className="flex flex-col gap-2 text-md leading-body break-words text-c-ink"
              >
                {content.split('\n').map((line, index) => {
                  const task = /^- \[([ xX])\] (.*)$/.exec(line)
                  if (task)
                    return (
                      <label
                        key={index}
                        className="flex min-h-8 items-center gap-2 narrow:min-h-12"
                      >
                        <input
                          type="checkbox"
                          className="h-6 w-6 shrink-0 focus-visible:ring"
                          checked={task[1] !== ' '}
                          onChange={() => {
                            const lines = content.split('\n')
                            lines[index] = `- [${task[1] === ' ' ? 'x' : ' '}] ${task[2]}`
                            commit({ text: lines.join('\n'), ...selection }, false)
                          }}
                        />
                        <span>{inline(task[2] ?? '')}</span>
                      </label>
                    )
                  if (line.startsWith('### '))
                    return (
                      <h4 key={index} className="mt-3 text-lg font-extrabold tracking-snug">
                        {inline(line.slice(4))}
                      </h4>
                    )
                  if (line.startsWith('## '))
                    return (
                      <h3 key={index} className="mt-3 text-xl font-extrabold tracking-snug">
                        {inline(line.slice(3))}
                      </h3>
                    )
                  if (line.startsWith('- ')) return <p key={index}>• {inline(line.slice(2))}</p>
                  return (
                    <p key={index} className="whitespace-pre-wrap">
                      {inline(line || '\u00a0')}
                    </p>
                  )
                })}
              </div>
            ) : null}
            {!viewToggle || activeMode === 'edit' ? (
              <>
                <div className="flex flex-wrap items-center gap-2 text-xs text-c-ink-3">
                  <span className="flex-1">{sourceLabel ?? copy.source}</span>
                  <button
                    type="button"
                    className={TOOL}
                    disabled={!history.length}
                    onClick={() => undo()}
                  >
                    {copy.undo}
                  </button>
                  <button
                    type="button"
                    className={TOOL}
                    disabled={!future.length}
                    onClick={() => undo(true)}
                  >
                    {copy.redo}
                  </button>
                </div>
                <textarea
                  ref={editor}
                  aria-label={sourceLabel ?? copy.source}
                  aria-describedby={hideLocalDisclaimers ? undefined : noticeId}
                  data-testid={sourceTestId}
                  value={content}
                  rows={8}
                  onSelect={readSelection}
                  onKeyUp={readSelection}
                  onPointerUp={readSelection}
                  onBlur={readSelection}
                  onChange={(event) =>
                    commit(
                      {
                        text: event.target.value,
                        start: event.target.selectionStart,
                        end: event.target.selectionEnd,
                      },
                      false
                    )
                  }
                  onKeyDown={(event) => {
                    if (!(event.metaKey || event.ctrlKey) || event.altKey) return
                    const key = event.key.toLowerCase()
                    if (key === 'b' || (key === 'i' && !event.shiftKey && !event.altKey)) {
                      event.preventDefault()
                      command(key === 'b' ? 'bold' : 'italic')
                    }
                    if (key === 'z') {
                      event.preventDefault()
                      undo(event.shiftKey)
                    }
                  }}
                  className="w-full rounded-md border border-c-border-input bg-c-sunken p-3 font-mono text-sm text-c-ink focus-visible:ring focus-visible:outline-hidden"
                />
              </>
            ) : null}
            <p role="status" className="text-xs text-c-ink-2">
              {status}
            </p>
          </div>
        </div>
        <aside
          id={commentsId}
          hidden={!comments}
          aria-label={copy.comments}
          className="w-shell-sidebar-width shrink-0 border-l border-c-border-soft pl-4 narrow:w-full narrow:border-t narrow:border-l-0 narrow:pt-4 narrow:pl-0"
        >
          <h3 className="flex items-center gap-2 text-sm font-bold text-c-ink">
            <StudioGlyph name="message" />
            {copy.comments}
            <span className="rounded-full bg-c-muted px-2 py-1 text-xs">
              {commentThreads.filter((comment) => !comment.resolved).length}
            </span>
          </h3>
          <ul className="mt-3 flex flex-col gap-4">
            {commentThreads.map((comment) => {
              const commentAuthor = safeDisplayName(comment.authorName, comment.authorId)
              return (
                <li key={comment.id} className="flex flex-col gap-2 text-sm text-c-ink">
                  <div className="flex items-center gap-2">
                    <Avatar name={commentAuthor} identity={comment.authorId} size="md" />
                    <div>
                      <strong>{commentAuthor}</strong>
                      <p className="text-xs text-c-ink-2">{comment.createdAtLabel}</p>
                    </div>
                  </div>
                  {comment.quote ? (
                    <blockquote className="border-l border-c-border-strong pl-3 text-xs break-words text-c-ink-2">
                      {comment.quote}
                    </blockquote>
                  ) : null}
                  <p className="rounded-md bg-c-muted p-3 break-words whitespace-pre-wrap">
                    {comment.body}
                  </p>
                  {comment.resolved ? (
                    <span className="text-xs text-c-ink-2">{copy.resolved}</span>
                  ) : null}
                  {onCommentsChange ? (
                    <button
                      type="button"
                      aria-pressed={comment.resolved}
                      className="min-h-10 self-start rounded-sm px-2 text-sm font-bold focus-visible:ring"
                      onClick={() =>
                        onCommentsChange(
                          commentThreads.map((entry) =>
                            entry.id === comment.id
                              ? { ...entry, resolved: !entry.resolved }
                              : entry
                          )
                        )
                      }
                    >
                      {comment.resolved ? copy.reopen : copy.resolve}
                    </button>
                  ) : null}
                </li>
              )
            })}
          </ul>
          {!commentThreads.length ? (
            <p className="mt-3 text-sm text-c-ink-2">
              {onCommentsChange && author ? copy.noComments : copy.commentGap}
            </p>
          ) : null}
          {onCommentsChange && author ? (
            <form
              className="mt-4 flex flex-col gap-3"
              onSubmit={(event) => {
                event.preventDefault()
                if (!commentBody.trim() || commentThreads.length >= 100) return
                const quote = content.slice(selection.start, selection.end)
                onCommentsChange([
                  ...commentThreads,
                  {
                    id: crypto.randomUUID(),
                    authorId: author.userId,
                    authorName: safeDisplayName(author.name, author.userId),
                    createdAtLabel: copy.justNow,
                    createdAtMs: Date.now(),
                    body: commentBody.trim(),
                    resolved: false,
                    ...(quote ? { quote } : {}),
                  },
                ])
                setCommentBody('')
              }}
            >
              {selection.end > selection.start ? (
                <blockquote className="border-l border-c-border-strong pl-3 text-xs break-words text-c-ink-2">
                  {content.slice(selection.start, selection.end)}
                </blockquote>
              ) : null}
              <label className="flex flex-col gap-2 text-sm text-c-ink">
                {copy.commentBody}
                <textarea
                  value={commentBody}
                  maxLength={4000}
                  rows={3}
                  required
                  onChange={(event) => setCommentBody(event.target.value)}
                  className="w-full rounded-md border border-c-border-input bg-c-surface p-3 text-c-ink focus-visible:ring"
                />
              </label>
              <Button type="submit" disabled={!commentBody.trim() || commentThreads.length >= 100}>
                {copy.addComment}
              </Button>
              {commentThreads.length >= 100 ? (
                <p role="status" className="text-sm text-c-ink-2">
                  {copy.commentLimit}
                </p>
              ) : null}
            </form>
          ) : null}
        </aside>
      </div>
      <Dialog
        open={linkOpen}
        onOpenChange={setLinkOpen}
        title={copy.link}
        closeLabel={copy.close}
        returnFocusTo={linkReturnFocus}
        initialFocus={urlField}
      >
        <form
          className="flex flex-col gap-3"
          onSubmit={(event) => {
            event.preventDefault()
            const href = safeDocumentLink(url)
            if (!href) {
              setLinkError(true)
              return
            }
            const label = content.slice(selection.start, selection.end) || href
            const text =
              content.slice(0, selection.start) +
              `[${label}](${href})` +
              content.slice(selection.end)
            linkReturnFocus.current = editor.current
            setLinkOpen(false)
            commit({ text, start: selection.start + 1, end: selection.start + 1 + label.length })
          }}
        >
          <label className="flex flex-col gap-2 text-sm text-c-ink">
            {copy.url}
            <input
              ref={urlField}
              type="url"
              required
              value={url}
              onChange={(event) => setUrl(event.target.value)}
              className="rounded-md border border-c-border-input bg-c-surface p-3 focus-visible:ring"
            />
          </label>
          {linkError ? (
            <p role="alert" className="text-sm text-c-bad-ink">
              {copy.invalidUrl}
            </p>
          ) : null}
          <Button type="submit">{copy.insert}</Button>
        </form>
      </Dialog>
    </section>
  )
}
