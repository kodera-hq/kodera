import { useCachedWorkspace } from '../../workspace/workspaceCache'
// A link's preview under its message: text only, checked (`safeUnfurl.ts`), and a plain link that
// opens in a new tab without telling the site where it came from. A pull request, merge request,
// issue or commit (`developerUnfurl.ts`) is drawn as a structured card; any other page as text.
//
// Where the room's boundary refuses plaintext (a confidential room, even unlocked), no address is
// read from the message and nothing is asked of Core: a preview would hand a ciphertext room's
// links to the server in the clear.

import { lazy, Suspense, useEffect, useSyncExternalStore } from 'react'
import { useTranslation } from 'react-i18next'
import { useMessagingOrganisation } from '../organisationContext'
import { firstLink, unfurlCache, type UnfurlCache } from './unfurlCache'
import { UNFURL_CARD_CLASS } from './unfurlCardClass'

const LazyDeveloperUnfurlCard = lazy(() =>
  import('./DeveloperUnfurlCard').then((module) => ({ default: module.DeveloperUnfurlCard }))
)

export function UnfurlCard({
  body,
  cache = unfurlCache,
  skipUrl,
  plaintextPermitted = true,
}: {
  body: string
  cache?: UnfurlCache
  skipUrl?: ((url: string) => boolean) | undefined
  /** False in a room whose boundary refuses plaintext: no address is read and nothing is asked. */
  plaintextPermitted?: boolean | undefined
}) {
  const { t } = useTranslation()
  const organisationId = useMessagingOrganisation()
  const previewsAllowed = useCachedWorkspace(organisationId ?? '')?.allow_link_previews !== false
  const enabled = plaintextPermitted !== false && previewsAllowed
  const url = enabled ? firstLink(body, skipUrl) : null
  useEffect(() => {
    if (organisationId !== null && url !== null) cache.request(organisationId, url)
  }, [cache, organisationId, url])
  const card = useSyncExternalStore(cache.subscribe, () =>
    organisationId === null || url === null ? null : cache.card(organisationId, url)
  )
  if (plaintextPermitted === false || card === null || card === undefined) return null
  if (card.developer !== undefined) {
    return (
      <Suspense fallback={null}>
        <LazyDeveloperUnfurlCard card={card} developer={card.developer} />
      </Suspense>
    )
  }
  return (
    <a
      href={card.href}
      target="_blank"
      rel="noopener noreferrer"
      referrerPolicy="no-referrer"
      aria-label={t('console.workspace.unfurl.label-link', { title: card.title || card.host })}
      className={UNFURL_CARD_CLASS}
    >
      <span className="text-xs text-c-ink-3">{card.siteName || card.host}</span>
      {card.title ? <span className="text-sm font-semibold text-c-ink">{card.title}</span> : null}
      {card.description ? (
        <span className="line-clamp-3 text-sm text-c-ink-2">{card.description}</span>
      ) : null}
      <span className="text-xs text-c-ink-3">{card.host}</span>
    </a>
  )
}
