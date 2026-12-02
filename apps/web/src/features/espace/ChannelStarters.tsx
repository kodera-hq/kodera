// An empty channel's first steps, beside its welcome: write the first message, or start a poll.
// Each only prepares the composer; nothing is sent until the member sends it.

import { useTranslation } from 'react-i18next'
import { cx } from '../../ui/cx'
import { dailyCraftCopy } from './dailyCraftMessages'

export type ChannelStarterKind = 'write' | 'poll'

function StarterGlyph({ kind }: { kind: ChannelStarterKind }) {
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
      className="h-4 w-4 shrink-0"
    >
      {kind === 'write' ? (
        <path d="M10.75 2.75 13.25 5.25 6 12.5 2.75 13.25 3.5 10zM9.25 4.25l2.5 2.5" />
      ) : (
        <path d="M2.75 13.25h10.5M4.5 13.25V8.5M8 13.25V3.5M11.5 13.25V6.25" />
      )}
    </svg>
  )
}

const STARTERS: readonly ChannelStarterKind[] = ['write', 'poll']

export function ChannelStarters({
  onStart,
  allowPolls = true,
}: {
  onStart: (kind: ChannelStarterKind) => void
  allowPolls?: boolean | undefined
}) {
  const { i18n } = useTranslation()
  const copy = dailyCraftCopy(i18n.resolvedLanguage)
  const starters = allowPolls ? STARTERS : STARTERS.filter((kind) => kind !== 'poll')
  return (
    <div
      role="group"
      aria-label={copy.startersLabel}
      data-testid="channel-starters"
      className="flex flex-wrap gap-2 pt-1"
    >
      {starters.map((kind) => (
        <button
          key={kind}
          type="button"
          data-starter={kind}
          onClick={() => onStart(kind)}
          className={cx(
            'inline-flex h-8 items-center gap-2 rounded-full border border-c-border bg-c-surface px-3 text-sm text-c-ink-2',
            'hover:bg-c-sunken hover:text-c-ink focus-visible:ring focus-visible:outline-hidden'
          )}
        >
          <StarterGlyph kind={kind} />
          {kind === 'write' ? copy.starterWrite : copy.starterPoll}
        </button>
      ))}
    </div>
  )
}
