// The words of the daily-craft touches in the workspace: the empty channel's starters, the
// internal link chips under a message, and the names of the glyphs that replaced typed symbols.

const messages = {
  en: {
    startersLabel: 'Get the conversation going',
    starterWrite: 'Write a first message',
    starterPoll: 'Start a /poll',
    pollQuestion: 'Question?',
    pollOptionA: 'Option A',
    pollOptionB: 'Option B',
    linkPreviewsLabel: 'Kodera links in this message',
    surface: {
      page: 'Page',
      channel: 'Channel',
      booking: 'Booking',
    },
    openSurface: (surface: string, name: string) => `Open ${surface}: ${name}`,
  },
  fr: {
    startersLabel: 'Lancer la conversation',
    starterWrite: 'Écrire un premier message',
    starterPoll: 'Lancer un /poll',
    pollQuestion: 'Question ?',
    pollOptionA: 'Choix A',
    pollOptionB: 'Choix B',
    linkPreviewsLabel: 'Liens Kodera de ce message',
    surface: {
      page: 'Page',
      channel: 'Salon',
      booking: 'Réservation',
    },
    openSurface: (surface: string, name: string) => `Ouvrir ${surface.toLowerCase()} : ${name}`,
  },
} as const

export type DailyCraftCopy = (typeof messages)['en' | 'fr']

/** The copy for the language shown: English when it is English, French otherwise. */
export function dailyCraftCopy(locale?: string): DailyCraftCopy {
  return messages[locale?.startsWith('en') ? 'en' : 'fr']
}

/** A ready-to-send poll command, the question first so it can be selected and typed over. */
export function pollStarter(copy: DailyCraftCopy): { text: string; start: number; end: number } {
  const text = `/poll "${copy.pollQuestion}" "${copy.pollOptionA}" "${copy.pollOptionB}"`
  const start = '/poll "'.length
  return { text, start, end: start + copy.pollQuestion.length }
}
