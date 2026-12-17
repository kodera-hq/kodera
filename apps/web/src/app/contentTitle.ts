import type { MessageKey } from '../i18n'
import { ACCOUNT_ITEMS } from './accountItems'
import { navItemsFor, type OrganisationRole } from './Sidebar'

/** Use the existing destinations and role matrix; nested pages retain their area. */
export function contentTitleKey(pathname: string, role: OrganisationRole): MessageKey {
  const area = pathname.split('/')[2]
  // The workspace is its own surface beside the console (`railModules.ts`), not a console area.
  if (area === 'workspace') return 'console.workspace._.title'
  // Nested MFA (`/security/mfa`) keeps the security settings area title.
  if (area === 'security') return 'console.shell.account.action-security'
  const navigation = navItemsFor(role).find((item) => item.to.split('/')[2] === area)
  if (navigation) return navigation.titleKey
  const account = ACCOUNT_ITEMS.find(
    (item) => item.kind === 'place' && item.to.split('/')[2] === area
  )
  return account?.labelKey ?? 'console.shell.rail.title-console'
}

/**
 * The title a route change announces (docs/specs/00-shell-and-login.md §10):
 * the one the content header shows, except in the order flow. The order is no
 * navigation item, so the header has only its fallback there, and « Page
 * Console chargée. » tells a person nothing about where they are: the flow is
 * announced under its own name, the one each of its screens carries for a
 * screen reader.
 */
export function announcedTitleKey(pathname: string, role: OrganisationRole): MessageKey {
  if (pathname.split('/')[2] === 'order') return 'console.order._.title'
  return contentTitleKey(pathname, role)
}

/** Formats `<Page> — <App>` to match Espace's tab title convention (`useTabTitle.ts`). */
export function formatDocumentTitle(page: string, app: string): string {
  return page === '' || page === app ? app : `${page} — ${app}`
}

export type DocumentTitleLayer = 'route' | 'live' | 'dialog'

const TITLE_LAYERS: Partial<Record<DocumentTitleLayer, { token: symbol; title: string }>> = {}
const LAYER_PRIORITY: readonly DocumentTitleLayer[] = ['dialog', 'live', 'route']
let fallbackAppTitle = 'Kodera'

function syncDocumentTitle(): void {
  if (typeof document === 'undefined') return
  for (const layer of LAYER_PRIORITY) {
    const entry = TITLE_LAYERS[layer]
    if (entry !== undefined) {
      document.title = entry.title
      return
    }
  }
  document.title = fallbackAppTitle
}

/**
 * Claims a document-title precedence layer (`dialog > live > route`) and returns a release
 * callback that restores the highest remaining active layer (or `appTitle` when none remain).
 */
export function claimDocumentTitle(
  layer: DocumentTitleLayer,
  title: string,
  appTitle: string
): () => void {
  fallbackAppTitle = appTitle
  const token = Symbol()
  TITLE_LAYERS[layer] = { token, title }
  syncDocumentTitle()
  return () => {
    if (TITLE_LAYERS[layer]?.token === token) {
      delete TITLE_LAYERS[layer]
      syncDocumentTitle()
    }
  }
}
