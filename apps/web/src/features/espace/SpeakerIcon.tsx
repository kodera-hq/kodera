/** A voice room's mark: a speaker with its sound, drawn in the text's colour. */
export function SpeakerIcon({ className = 'h-4 w-4 shrink-0' }: { className?: string }) {
  return (
    <svg
      aria-hidden="true"
      focusable="false"
      data-icon="speaker"
      viewBox="0 0 16 16"
      width="16"
      height="16"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.5"
      strokeLinecap="round"
      strokeLinejoin="round"
      className={className}
    >
      <path d="M2.25 6.25h2.5L8.25 3.25v9.5L4.75 9.75h-2.5z" />
      <path d="M10.5 6a2.75 2.75 0 0 1 0 4" />
      <path d="M12.25 4.25a5.25 5.25 0 0 1 0 7.5" />
    </svg>
  )
}
