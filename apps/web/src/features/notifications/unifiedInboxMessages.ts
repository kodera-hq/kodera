export interface UnifiedInboxCopy {
  readonly openAction: string
  readonly paletteAction: string
  readonly title: string
  readonly subtitle: string
  readonly close: string
  readonly markAllRead: string
  readonly searchPlaceholder: string
  readonly filterLabel: string
  readonly tabs: {
    readonly all: string
    readonly mentions: string
    readonly threads: string
    readonly reminders: string
    readonly docs: string
  }
  readonly badges: {
    readonly mention: string
    readonly moderation: string
    readonly thread: string
    readonly reminder: string
    readonly docs: string
    readonly invitation: string
  }
  readonly confidentialPreview: string
  readonly emptyAll: string
  readonly emptyFiltered: string
  readonly reminderInputPlaceholder: string
  readonly reminderDue1h: string
  readonly reminderDueTomorrow: string
  readonly reminderAdd: string
  readonly reminderDone: string
  readonly reminderDismiss: string
  readonly threadReplySummary: (channel: string, count: number) => string
  readonly mentionSummary: (channel: string, count: number) => string
  readonly docCommentSummary: (docTitle: string, author: string) => string
}

const COPY: Readonly<Record<'fr' | 'en', UnifiedInboxCopy>> = {
  fr: {
    openAction: 'Boîte de réception unifiée',
    paletteAction: 'Ouvrir la boîte de réception unifiée (⌘I)',
    title: 'Boîte de réception unifiée',
    subtitle: 'Mentions @, réponses aux fils suivis, rappels et commentaires Docs au même endroit.',
    close: 'Fermer la boîte de réception',
    markAllRead: 'Tout marquer comme lu',
    searchPlaceholder: 'Filtrer les mentions, fils, rappels ou documents…',
    filterLabel: 'Catégories de la boîte de réception',
    tabs: {
      all: 'Tout',
      mentions: 'Mentions',
      threads: 'Fils',
      reminders: 'Rappels',
      docs: 'Docs & Invitations',
    },
    badges: {
      mention: 'Mention @',
      moderation: 'Modération',
      thread: 'Fil',
      reminder: 'Rappel',
      docs: 'Docs',
      invitation: 'Invitation',
    },
    confidentialPreview: 'Salon confidentiel — aperçu masqué hors du salon',
    emptyAll: 'Tout est à jour. Aucune mention, réponse de fil, rappel ni commentaire en attente.',
    emptyFiltered: 'Aucun élément dans cette vue.',
    reminderInputPlaceholder: 'Ajouter un rappel rapide (ex. Relire l’ADR #architecture)…',
    reminderDue1h: 'Dans 1 h',
    reminderDueTomorrow: 'Demain (24 h)',
    reminderAdd: 'Ajouter',
    reminderDone: 'Terminer',
    reminderDismiss: 'Supprimer',
    threadReplySummary: (channel, count) =>
      count <= 1 ? `Nouvelle réponse dans ${channel}` : `${count} réponses dans ${channel}`,
    mentionSummary: (channel, count) =>
      count <= 1 ? `Mention dans ${channel}` : `${count} mentions dans ${channel}`,
    docCommentSummary: (docTitle, author) => `${docTitle} — commentaire de ${author}`,
  },
  en: {
    openAction: 'Unified inbox',
    paletteAction: 'Open unified inbox (⌘I)',
    title: 'Unified inbox',
    subtitle: 'Mentions, followed thread replies, reminders, and Docs comments in one calm view.',
    close: 'Close unified inbox',
    markAllRead: 'Mark all read',
    searchPlaceholder: 'Filter mentions, threads, reminders, or documents…',
    filterLabel: 'Inbox categories',
    tabs: {
      all: 'All',
      mentions: 'Mentions',
      threads: 'Threads',
      reminders: 'Reminders',
      docs: 'Docs & Invites',
    },
    badges: {
      mention: 'Mention',
      moderation: 'Moderation',
      thread: 'Thread',
      reminder: 'Reminder',
      docs: 'Docs',
      invitation: 'Invite',
    },
    confidentialPreview: 'Confidential room — preview hidden outside the room',
    emptyAll:
      'All caught up. No pending mentions, thread replies, reminders, or document comments.',
    emptyFiltered: 'No items match this view.',
    reminderInputPlaceholder: 'Add a quick reminder (e.g. Follow up on API ADR)…',
    reminderDue1h: 'In 1h',
    reminderDueTomorrow: 'Tomorrow (24h)',
    reminderAdd: 'Add',
    reminderDone: 'Complete',
    reminderDismiss: 'Dismiss',
    threadReplySummary: (channel, count) =>
      count <= 1 ? `New reply in ${channel}` : `${count} replies in ${channel}`,
    mentionSummary: (channel, count) =>
      count <= 1 ? `Mention in ${channel}` : `${count} mentions in ${channel}`,
    docCommentSummary: (docTitle, author) => `${docTitle} — comment by ${author}`,
  },
}

export function getUnifiedInboxCopy(language?: string): UnifiedInboxCopy {
  return COPY[language?.startsWith('en') ? 'en' : 'fr']
}
