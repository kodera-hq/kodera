// A pull request, merge request, issue or commit drawn as a structured preview: where it lives,
// its reference in monospace, its kind, and its state when the page states it. Fetched on demand
// (`UnfurlCard.tsx`): a channel with no developer link never downloads it.

import { useTranslation } from 'react-i18next'
import { StatusPill, type StatusPillState } from '../../../ui/StatusPill/StatusPill'
import type { DeveloperKind, DeveloperState, DeveloperUnfurlMeta } from './developerUnfurl'
import type { SafeUnfurl } from './safeUnfurl'
import { UNFURL_CARD_CLASS } from './unfurlCardClass'
import { unfurlCopy } from './unfurlMessages'

const STATE_PILL: Record<DeveloperState, StatusPillState> = {
  open: 'success',
  merged: 'info',
  closed: 'danger',
  draft: 'neutral',
}

/** Drawn here, from the bundle: a developer card asks no third party for an image. */
function KindGlyph({ kind }: { kind: DeveloperKind }) {
  return (
    <svg
      aria-hidden="true"
      viewBox="0 0 16 16"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.5"
      strokeLinecap="round"
      strokeLinejoin="round"
      data-testid="unfurl-developer-glyph"
      className="h-4 w-4 shrink-0 text-c-accent-ink"
    >
      {kind === 'commit' ? (
        <path d="M1 8h4M11 8h4M10.5 8a2.5 2.5 0 1 1-5 0 2.5 2.5 0 0 1 5 0Z" />
      ) : kind === 'issue' ? (
        <path d="M14 8A6 6 0 1 1 2 8a6 6 0 0 1 12 0ZM8 8h.01" />
      ) : (
        <path d="M4 5.5v5M5.5 4a1.5 1.5 0 1 1-3 0 1.5 1.5 0 0 1 3 0ZM5.5 12a1.5 1.5 0 1 1-3 0 1.5 1.5 0 0 1 3 0ZM13.5 12a1.5 1.5 0 1 1-3 0 1.5 1.5 0 0 1 3 0ZM12 10.5V6a2 2 0 0 0-2-2H7m1.5-1.5L7 4l1.5 1.5" />
      )}
    </svg>
  )
}

export function DeveloperUnfurlCard({
  card,
  developer,
}: {
  card: SafeUnfurl
  developer: DeveloperUnfurlMeta
}) {
  const { i18n } = useTranslation()
  const copy = unfurlCopy(i18n.resolvedLanguage)
  const kind = copy.kind[developer.kind]
  return (
    <a
      href={card.href}
      target="_blank"
      rel="noopener noreferrer"
      referrerPolicy="no-referrer"
      data-testid="unfurl-developer-card"
      data-provider={developer.provider}
      data-kind={developer.kind}
      aria-label={copy.developerLabel(
        kind,
        developer.reference,
        developer.repo,
        card.title || card.host
      )}
      className={UNFURL_CARD_CLASS}
    >
      <span className="flex min-w-0 flex-wrap items-center gap-2 text-xs text-c-ink-3">
        <KindGlyph kind={developer.kind} />
        <span className="font-medium text-c-ink-2">{copy.provider[developer.provider]}</span>
        <span className="min-w-0 truncate">{developer.repo}</span>
        <span
          data-testid="unfurl-developer-reference"
          className="rounded-sm bg-c-muted px-1 py-px font-mono text-xs font-medium text-c-ink-2"
        >
          {developer.reference}
        </span>
        <span
          data-testid="unfurl-developer-kind"
          className="rounded-sm border border-c-border-soft px-1 py-px text-xs font-medium text-c-ink-2"
        >
          {kind}
        </span>
        {developer.state === undefined ? null : (
          <StatusPill state={STATE_PILL[developer.state]} data-testid="unfurl-developer-state">
            {copy.state[developer.state]}
          </StatusPill>
        )}
      </span>
      {card.title ? <span className="text-sm font-semibold text-c-ink">{card.title}</span> : null}
      {card.description ? (
        <span className="line-clamp-2 text-sm text-c-ink-2">{card.description}</span>
      ) : null}
      <span className="text-xs text-c-ink-3">{card.host}</span>
    </a>
  )
}
