/**
 * Checks whether a keydown event requests opening the Unified Inbox:
 * - `Mod+Shift+I` or non-Mac `Ctrl+Alt+I` anywhere;
 * - `Mod+I` outside editable text controls (`input`, `textarea`, `select`, `[contenteditable]`)
 *   so `Mod+I` inside rich-text / Markdown inputs continues toggling Italic cleanly.
 */
export function isUnifiedInboxShortcut(
  event: {
    readonly key: string
    readonly metaKey: boolean
    readonly ctrlKey: boolean
    readonly altKey: boolean
    readonly shiftKey: boolean
    readonly isComposing?: boolean | undefined
    readonly target?: EventTarget | null | undefined
  },
  mac: boolean
): boolean {
  if (event.isComposing) return false
  const primaryModifier = mac ? event.metaKey && !event.ctrlKey : event.ctrlKey && !event.metaKey
  if (!primaryModifier || event.key.toLowerCase() !== 'i') return false
  if (!mac && event.altKey && !event.shiftKey) return true
  if (event.altKey) return false
  if (event.shiftKey) return true

  const target = event.target instanceof HTMLElement ? event.target : null
  if (!target) return true
  if (
    target.isContentEditable ||
    target.closest(
      'input, textarea, select, [contenteditable]:not([contenteditable="false"]), [role="textbox"]'
    ) !== null
  ) {
    return false
  }
  return true
}
