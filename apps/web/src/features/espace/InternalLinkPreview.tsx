// A compact chip under a message for each Kodera address it holds: the surface the address opens
// and the name its path gives, read from the address alone. No request is made to draw it.

import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { cx } from '../../ui/cx'
import { dailyCraftCopy } from './dailyCraftMessages'
import type { InternalLink, InternalSurface } from './internalLinks'

const GLYPHS: Readonly<Record<InternalSurface, ReactNode>> = {
  page: (
    <>
      <path d="M4 1.75h5.25L12.5 5v9.25H4z" />
      <path d="M9 1.75V5.25h3.5M6 8.5h4.5M6 11h3" />
    </>
  ),
  channel: <path d="M6.25 2.25 5 13.75M11 2.25 9.75 13.75M2.75 5.75h11M2.25 10.25h11" />,
  booking: (
    <>
      <rect x="2.25" y="3.25" width="11.5" height="10.5" rx="1.5" />
      <path d="M2.25 6.75h11.5M5.5 1.75v3M10.5 1.75v3" />
    </>
  ),
}

function SurfaceGlyph({ surface }: { surface: InternalSurface }) {
  return (
    <svg
      viewBox="0 0 16 16"
      width="16"
      height="16"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.5"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
      focusable="false"
      data-surface-glyph={surface}
      className="h-4 w-4 shrink-0"
    >
      {GLYPHS[surface]}
    </svg>
  )
}

/** The chips for a message's Kodera addresses; nothing when it holds none. */
export function InternalLinkPreviews({
  links,
  describedBy,
}: {
  links: readonly InternalLink[]
  /** The « opens a new tab » note the message's own links are described by. */
  describedBy: string
}) {
  const { i18n } = useTranslation()
  if (links.length === 0) return null
  const copy = dailyCraftCopy(i18n.resolvedLanguage)
  return (
    <span
      role="group"
      aria-label={copy.linkPreviewsLabel}
      data-testid="internal-link-previews"
      className="mt-1 flex flex-wrap gap-1"
    >
      {links.map((link) => {
        if (!Object.hasOwn(copy.surface, link.surface)) return null
        const badge = copy.surface[link.surface]
        return (
          <a
            key={link.href}
            href={link.href}
            target="_blank"
            rel="noopener noreferrer"
            aria-label={copy.openSurface(badge, link.name)}
            aria-describedby={describedBy}
            data-internal-link={link.surface}
            className={cx(
              'inline-flex max-w-full items-center gap-1 rounded-md border border-c-border-soft bg-c-sunken px-2 py-1 text-xs text-c-ink-2',
              'hover:bg-c-muted hover:text-c-ink focus-visible:ring focus-visible:outline-hidden'
            )}
          >
            <SurfaceGlyph surface={link.surface} />
            <span className="shrink-0 font-semibold text-c-accent-ink">{badge}</span>
            <span className="min-w-0 truncate">{link.name}</span>
          </a>
        )
      })}
    </span>
  )
}
