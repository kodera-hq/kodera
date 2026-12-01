import { Fragment, useState, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { LEADING_MXID_TOKEN_RE } from '../espace/mentions'
import { isMatrixUserId } from '../espace/roomInvitations'
import { composerCopy } from './composerMessages'
import { safeLinkHref } from './formatting'
import { createMarkdownLinkScanner } from './markdownHtml'

function safeExplicitWebHref(raw: string): string | null {
  const trimmed = raw.trim()
  if (!/^https?:\/\//iu.test(trimmed)) return null
  return safeLinkHref(trimmed)
}

const MATRIX_USER_ID_RE = new RegExp(`^@${LEADING_MXID_TOKEN_RE.source.slice(1)}$`, 'iu')

/** The member a `matrix.to` permalink points at, when it is a valid Matrix user ID; else null. */
export function matrixPermalinkUser(href: string): string | null {
  let url: URL
  try {
    url = new URL(href)
  } catch {
    return null
  }
  if (url.hostname !== 'matrix.to' || !url.hash.startsWith('#/')) return null
  let target: string
  try {
    target = decodeURIComponent(url.hash.slice(2).split('?')[0]!)
  } catch {
    return null
  }
  return MATRIX_USER_ID_RE.test(target) && isMatrixUserId(target) ? target : null
}

export interface InlineRunContext {
  readonly before: string
  readonly after: string
}

type InlineAstNode =
  | { kind: 'text'; text: string; key: number; vStart: number; vEnd: number }
  | { kind: 'code'; code: string; key: number }
  | {
      kind: 'link'
      href: string
      permalinkUser: string | null
      children: InlineAstNode[]
      key: number
      vOffset: number
    }
  | { kind: 'mark'; marker: '**' | '~~' | '*'; children: InlineAstNode[]; key: number }

function buildInlineAst(
  text: string,
  allowLinks: boolean,
  visibleParts: string[],
  visibleLenRef: { value: number }
): InlineAstNode[] {
  const scanWebLink =
    allowLinks && text.includes('](') ? createMarkdownLinkScanner(text, safeExplicitWebHref) : null
  const nodes: InlineAstNode[] = []
  let cursor = 0
  let plain = 0
  const emitText = (end: number) => {
    if (end <= plain) return
    const slice = text.slice(plain, end)
    const vStart = visibleLenRef.value
    visibleParts.push(slice)
    visibleLenRef.value += slice.length
    nodes.push({ kind: 'text', text: slice, key: plain, vStart, vEnd: visibleLenRef.value })
  }
  const emitOpaque = () => {
    visibleParts.push('\uFFFC')
    visibleLenRef.value += 1
  }
  while (cursor < text.length) {
    if (text[cursor] === '`') {
      const end = text.indexOf('`', cursor + 1)
      if (end > cursor + 1) {
        emitText(cursor)
        emitOpaque()
        nodes.push({ kind: 'code', code: text.slice(cursor + 1, end), key: cursor })
        cursor = end + 1
        plain = cursor
        continue
      }
      cursor += 1
      continue
    }
    if (text[cursor] === '[' && scanWebLink !== null) {
      const link = scanWebLink(cursor)
      if (link !== null) {
        emitText(cursor)
        const vOffset = visibleLenRef.value
        const unescaped = link.label.replace(/\\([[\]\\])/gu, '$1')
        const pUser = matrixPermalinkUser(link.href)
        let children: InlineAstNode[] = []
        if (pUser !== null) {
          emitOpaque()
        } else {
          children = buildInlineAst(unescaped, false, visibleParts, visibleLenRef)
        }
        nodes.push({
          kind: 'link',
          href: link.href,
          permalinkUser: pUser,
          children,
          key: cursor,
          vOffset,
        })
        cursor = link.end
        plain = cursor
        continue
      }
    }
    const marker = text.startsWith('**', cursor)
      ? '**'
      : text.startsWith('~~', cursor)
        ? '~~'
        : text[cursor] === '*'
          ? '*'
          : undefined
    if (!marker) {
      cursor += 1
      continue
    }
    const end = text.indexOf(marker, cursor + marker.length)
    if (end < 0 || end === cursor + marker.length) {
      cursor += marker.length
      continue
    }
    emitText(cursor)
    const children = buildInlineAst(
      text.slice(cursor + marker.length, end),
      allowLinks,
      visibleParts,
      visibleLenRef
    )
    nodes.push({ kind: 'mark', marker, children, key: cursor })
    cursor = end + marker.length
    plain = cursor
  }
  if (plain < text.length || nodes.length === 0) {
    const slice = text.slice(plain)
    const vStart = visibleLenRef.value
    visibleParts.push(slice)
    visibleLenRef.value += slice.length
    nodes.push({ kind: 'text', text: slice, key: plain, vStart, vEnd: visibleLenRef.value })
  }
  return nodes
}

function renderAstNodes(
  nodes: readonly InlineAstNode[],
  visibleText: string,
  renderText: (run: string, context: InlineRunContext) => ReactNode,
  renderLink: ((href: string, label: ReactNode) => ReactNode) | undefined
): ReactNode {
  return (
    <>
      {nodes.map((node) => {
        if (node.kind === 'text') {
          return (
            <Fragment key={`t${node.key}`}>
              {renderText(node.text, {
                before: visibleText.slice(0, node.vStart),
                after: visibleText.slice(node.vEnd),
              })}
            </Fragment>
          )
        }
        if (node.kind === 'code') {
          return (
            <code key={node.key} className="rounded-sm bg-c-muted px-1 font-mono text-sm">
              {node.code}
            </code>
          )
        }
        if (node.kind === 'link') {
          const inner = renderAstNodes(node.children, visibleText, renderText, renderLink)
          return (
            <Fragment key={node.key}>
              {renderLink ? (
                renderLink(node.href, inner)
              ) : (
                <a href={node.href} target="_blank" rel="noopener noreferrer">
                  {node.children.length > 0 ? inner : node.href}
                </a>
              )}
            </Fragment>
          )
        }
        const inner = renderAstNodes(node.children, visibleText, renderText, renderLink)
        return node.marker === '**' ? (
          <strong key={node.key}>{inner}</strong>
        ) : node.marker === '~~' ? (
          <del key={node.key}>{inner}</del>
        ) : (
          <em key={node.key}>{inner}</em>
        )
      })}
    </>
  )
}

/**
 * Literal inline Markdown: inline code takes precedence over everything else, followed by
 * validated `[label](https://...)` links, then `**bold**`, `~~strikethrough~~` and `*italic*`.
 * HTML, images and non-http(s) links remain escaped text.
 */
export function InlineMarkdown({
  text,
  renderText = (run) => run,
  renderLink,
  allowLinks = true,
}: {
  text: string
  renderText?: (run: string, context: InlineRunContext) => ReactNode
  renderLink?: ((href: string, label: ReactNode) => ReactNode) | undefined
  allowLinks?: boolean | undefined
}) {
  const visibleParts: string[] = []
  const visibleLenRef = { value: 0 }
  const ast = buildInlineAst(text, allowLinks, visibleParts, visibleLenRef)
  const visibleText = visibleParts.join('')
  return renderAstNodes(ast, visibleText, renderText, renderLink)
}
function CodeBlock({ code, language }: { code: string; language: string }) {
  const { i18n } = useTranslation()
  const copy = composerCopy(i18n.resolvedLanguage)
  const [status, setStatus] = useState('')
  return (
    <span className="my-2 block overflow-hidden rounded-md border border-c-border bg-c-sunken">
      <span className="flex items-center justify-between gap-2 border-b border-c-border px-3 py-1 text-xs text-c-ink-2">
        <span>{language}</span>
        <button
          type="button"
          className="min-h-10 rounded-sm px-2 focus-visible:ring focus-visible:outline-hidden"
          onClick={() => {
            void navigator.clipboard
              ?.writeText(code)
              .then(() => setStatus(copy.copied))
              .catch(() => setStatus(copy.copyFailed))
            if (!navigator.clipboard) setStatus(copy.copyFailed)
          }}
        >
          {copy.copy}
        </button>
      </span>
      <code className="block overflow-auto p-3 font-mono text-sm whitespace-pre text-c-ink">
        {code}
      </code>
      <span role="status" className="sr-only">
        {status}
      </span>
    </span>
  )
}

function renderProseBlocks(
  slice: string,
  renderText: (text: string) => ReactNode,
  baseKey: number
): ReactNode {
  const normalized = slice.replace(/\r\n/gu, '\n')
  if (!/^(?:[-*] |> )/mu.test(normalized)) {
    return <span key={`text:${baseKey}`}>{renderText(normalized)}</span>
  }
  const lines = normalized.split('\n')
  const blocks: ReactNode[] = []
  let plain: string[] = []
  const flushPlain = (at: number) => {
    if (plain.length === 0) return
    blocks.push(<span key={`p:${baseKey}:${at}`}>{renderText(plain.join('\n'))}</span>)
    plain = []
  }
  for (let index = 0; index < lines.length; index += 1) {
    const line = lines[index]!
    if (/^[-*] /u.test(line)) {
      flushPlain(index)
      const start = index
      const items: string[] = []
      while (index < lines.length && /^[-*] /u.test(lines[index]!)) {
        items.push(lines[index]!.slice(2))
        index += 1
      }
      index -= 1
      blocks.push(
        <ul key={`ul:${baseKey}:${start}`} className="my-1 list-disc pl-5">
          {items.map((item, itemIndex) => (
            <li key={itemIndex}>{renderText(item)}</li>
          ))}
        </ul>
      )
      continue
    }
    if (line.startsWith('> ') || line === '>') {
      flushPlain(index)
      const start = index
      const quoted: string[] = []
      while (index < lines.length && (lines[index]!.startsWith('> ') || lines[index] === '>')) {
        quoted.push(lines[index]!.replace(/^> ?/u, ''))
        index += 1
      }
      index -= 1
      blocks.push(
        <blockquote
          key={`bq:${baseKey}:${start}`}
          className="my-1 border-l-2 border-c-border-strong pl-3 text-c-ink-2"
        >
          {renderText(quoted.join('\n'))}
        </blockquote>
      )
      continue
    }
    plain.push(line)
  }
  flushPlain(lines.length)
  return <Fragment key={`text:${baseKey}`}>{blocks}</Fragment>
}

function collectAstLinks(
  nodes: readonly InlineAstNode[],
  links: Array<{ index: number; href: string }>
): void {
  for (const node of nodes) {
    if (node.kind === 'link') {
      links.push({ index: node.vOffset, href: node.href })
      collectAstLinks(node.children, links)
    } else if (node.kind === 'mark') {
      collectAstLinks(node.children, links)
    }
  }
}

function visitInlineProse(
  text: string,
  visit: (prose: string, markdownLinks?: ReadonlyArray<{ index: number; href: string }>) => void
): void {
  const visibleParts: string[] = []
  const visibleLenRef = { value: 0 }
  const ast = buildInlineAst(text, true, visibleParts, visibleLenRef)
  const links: Array<{ index: number; href: string }> = []
  collectAstLinks(ast, links)
  const joined = visibleParts.join('')
  if (joined !== '' || links.length > 0) visit(joined, links)
}

function visitProseBlocks(
  slice: string,
  visit: (prose: string, markdownLinks?: ReadonlyArray<{ index: number; href: string }>) => void
): void {
  const normalized = slice.replace(/\r\n/gu, '\n')
  if (!/^(?:[-*] |> )/mu.test(normalized)) {
    visitInlineProse(normalized, visit)
    return
  }
  const lines = normalized.split('\n')
  let plain: string[] = []
  const flushPlain = () => {
    if (plain.length === 0) return
    visitInlineProse(plain.join('\n'), visit)
    plain = []
  }
  for (let index = 0; index < lines.length; index += 1) {
    const line = lines[index]!
    if (/^[-*] /u.test(line)) {
      flushPlain()
      while (index < lines.length && /^[-*] /u.test(lines[index]!)) {
        visitInlineProse(lines[index]!.slice(2), visit)
        index += 1
      }
      index -= 1
      continue
    }
    if (line.startsWith('> ') || line === '>') {
      flushPlain()
      const quoted: string[] = []
      while (index < lines.length && (lines[index]!.startsWith('> ') || lines[index] === '>')) {
        quoted.push(lines[index]!.replace(/^> ?/u, ''))
        index += 1
      }
      index -= 1
      visitInlineProse(quoted.join('\n'), visit)
      continue
    }
    plain.push(line)
  }
  flushPlain()
}

type MarkdownTopSegment =
  | { kind: 'prose'; text: string; offset: number }
  | { kind: 'code'; code: string; language: string; offset: number }

const CLOSING_FENCE_RE = /\r?\n[ \t]*```[ \t]*(?=\r?\n|$)/gu

function splitMarkdownFences(body: string): MarkdownTopSegment[] {
  if (!body.includes('```')) return [{ kind: 'prose', text: body, offset: 0 }]
  const segments: MarkdownTopSegment[] = []
  let from = 0
  let search = 0
  while (search < body.length) {
    const start = body.indexOf('```', search)
    if (start < 0) break
    const newline = body.indexOf('\n', start + 3)
    if (newline < 0) break
    const headerEnd = newline > start + 3 && body[newline - 1] === '\r' ? newline - 1 : newline
    CLOSING_FENCE_RE.lastIndex = headerEnd
    const close = CLOSING_FENCE_RE.exec(body)
    if (close === null) break
    if (start > from) segments.push({ kind: 'prose', text: body.slice(from, start), offset: from })
    segments.push({
      kind: 'code',
      code: body.slice(newline + 1, close.index).replace(/\r\n/gu, '\n'),
      language: body.slice(start + 3, headerEnd).slice(0, 80),
      offset: start,
    })
    from = close.index + close[0].length
    search = from
  }
  if (from < body.length) segments.push({ kind: 'prose', text: body.slice(from), offset: from })
  return segments
}

export type MarkdownInlineItem =
  | { kind: 'text'; text: string; context: InlineRunContext; insideLink: boolean }
  | { kind: 'link'; href: string }

function walkAstItems(
  nodes: readonly InlineAstNode[],
  visible: string,
  insideLink: boolean,
  visit: (item: MarkdownInlineItem) => void
): void {
  for (const node of nodes) {
    if (node.kind === 'text') {
      visit({
        kind: 'text',
        text: node.text,
        context: {
          before: visible.slice(0, node.vStart),
          after: visible.slice(node.vEnd),
        },
        insideLink,
      })
    } else if (node.kind === 'mark') {
      walkAstItems(node.children, visible, insideLink, visit)
    } else if (node.kind === 'link') {
      visit({ kind: 'link', href: node.href })
      if (node.permalinkUser === null) {
        walkAstItems(node.children, visible, true, visit)
      }
    }
  }
}

function visitInlineItems(text: string, visit: (item: MarkdownInlineItem) => void): void {
  const visibleParts: string[] = []
  const visibleLenRef = { value: 0 }
  const ast = buildInlineAst(text, true, visibleParts, visibleLenRef)
  const visible = visibleParts.join('')
  walkAstItems(ast, visible, false, visit)
}

function visitItemBlocks(slice: string, visit: (item: MarkdownInlineItem) => void): void {
  const normalized = slice.replace(/\r\n/gu, '\n')
  if (!/^(?:[-*] |> )/mu.test(normalized)) {
    visitInlineItems(normalized, visit)
    return
  }
  const lines = normalized.split('\n')
  let plain: string[] = []
  const flushPlain = () => {
    if (plain.length === 0) return
    visitInlineItems(plain.join('\n'), visit)
    plain = []
  }
  for (let index = 0; index < lines.length; index += 1) {
    const line = lines[index]!
    if (/^[-*] /u.test(line)) {
      flushPlain()
      while (index < lines.length && /^[-*] /u.test(lines[index]!)) {
        visitInlineItems(lines[index]!.slice(2), visit)
        index += 1
      }
      index -= 1
      continue
    }
    if (line.startsWith('> ') || line === '>') {
      flushPlain()
      const quoted: string[] = []
      while (index < lines.length && (lines[index]!.startsWith('> ') || lines[index] === '>')) {
        quoted.push(lines[index]!.replace(/^> ?/u, ''))
        index += 1
      }
      index -= 1
      visitInlineItems(quoted.join('\n'), visit)
      continue
    }
    plain.push(line)
  }
  flushPlain()
}

/**
 * Visits every inline leaf text run (with its surrounding visible context) and explicit Markdown
 * link destination in source order outside fenced and inline code, without concatenating text runs
 * across formatting markers.
 */
export function forEachMarkdownInlineItem(
  body: string,
  visit: (item: MarkdownInlineItem) => void
): void {
  for (const segment of splitMarkdownFences(body)) {
    if (segment.kind === 'prose') visitItemBlocks(segment.text, visit)
  }
}

/**
 * Visits every rendered prose run outside fenced code blocks and inline code spans using the exact
 * same fence, block, emphasis, and inline-code grammar as `MarkdownText` and `InlineMarkdown`.
 */
export function forEachMarkdownProse(
  body: string,
  visit: (prose: string, markdownLinks?: ReadonlyArray<{ index: number; href: string }>) => void
): void {
  for (const segment of splitMarkdownFences(body)) {
    if (segment.kind === 'prose') visitProseBlocks(segment.text, visit)
  }
}

/** All prose outside fenced code blocks and inline code spans, separated by newlines. */
export function proseOutsideCode(body: string): string {
  const chunks: string[] = []
  forEachMarkdownProse(body, (prose) => chunks.push(prose))
  return chunks.join('\n')
}

export function MarkdownText({
  body,
  renderText,
}: {
  body: string
  renderText: (text: string) => ReactNode
}) {
  return (
    <>
      {splitMarkdownFences(body).map((segment) =>
        segment.kind === 'code' ? (
          <CodeBlock key={segment.offset} code={segment.code} language={segment.language} />
        ) : (
          renderProseBlocks(segment.text, renderText, segment.offset)
        )
      )}
    </>
  )
}
