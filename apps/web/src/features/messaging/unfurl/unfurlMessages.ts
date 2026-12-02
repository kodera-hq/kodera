// The words of a developer link preview: what kind of resource it names and the state its page
// states. Provider names are brands and stay as written.

import type { DeveloperKind, DeveloperProvider, DeveloperState } from './developerUnfurl'

interface UnfurlCopy {
  provider: Record<DeveloperProvider, string>
  kind: Record<DeveloperKind, string>
  state: Record<DeveloperState, string>
  /** The card's accessible name: kind, reference, where it lives, and its title. */
  developerLabel: (kind: string, reference: string, repo: string, title: string) => string
}

const PROVIDERS: Record<DeveloperProvider, string> = {
  github: 'GitHub',
  gitlab: 'GitLab',
  linear: 'Linear',
}

const messages: Record<'en' | 'fr', UnfurlCopy> = {
  en: {
    provider: PROVIDERS,
    kind: { pull_request: 'PR', merge_request: 'MR', issue: 'Issue', commit: 'Commit' },
    state: { open: 'Open', merged: 'Merged', closed: 'Closed', draft: 'Draft' },
    developerLabel: (kind, reference, repo, title) =>
      `${kind} ${reference} in ${repo}: ${title} (new tab)`,
  },
  fr: {
    provider: PROVIDERS,
    kind: { pull_request: 'PR', merge_request: 'MR', issue: 'Ticket', commit: 'Commit' },
    state: { open: 'Ouvert', merged: 'Fusionné', closed: 'Fermé', draft: 'Brouillon' },
    developerLabel: (kind, reference, repo, title) =>
      `${kind} ${reference} dans ${repo} : ${title} (nouvel onglet)`,
  },
}

/** The copy for the language shown: English when it is English, French otherwise. */
export function unfurlCopy(locale?: string): UnfurlCopy {
  return locale === 'en' ? messages.en : messages.fr
}
