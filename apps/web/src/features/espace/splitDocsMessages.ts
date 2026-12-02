// The words of the desktop split view: the chat and the channel's documents side by side.

const messages = {
  en: {
    toggle: 'Split view',
    toggleLabel: 'Split view: show chat and documents side by side',
    resize: 'Resize the documents pane',
    pane: 'Documents',
  },
  fr: {
    toggle: 'Vue scindée',
    toggleLabel: 'Vue scindée : afficher la conversation et les documents côte à côte',
    resize: 'Ajuster la largeur du panneau des documents',
    pane: 'Documents',
  },
} as const

export type SplitDocsCopy = (typeof messages)['en' | 'fr']

/** The copy for the language shown: English when it is English, French otherwise. */
export function splitDocsCopy(locale?: string): SplitDocsCopy {
  return locale === 'en' ? messages.en : messages.fr
}
