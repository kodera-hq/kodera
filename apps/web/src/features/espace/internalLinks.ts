// Kodera's own addresses in a message, read from the address alone: which surface it opens and
// the name its path gives. Nothing is fetched, so writing a link never tells a server who read it.

import { isOrganisationSlug } from '../../api/organisationSlug'
import { publicConsoleOrigin } from '../../config'
import { cleanText } from '../../ui/safeText'

export type InternalSurface = 'page' | 'channel' | 'booking'

/** Public booking slug pattern from `core-api.openapi.yaml` (`/booking/{booking_slug}`). */
const BOOKING_SLUG_PATTERN = /^[a-z0-9][a-z0-9-]{1,78}[a-z0-9](?![\s\S])/

export interface InternalLink {
  href: string
  surface: InternalSurface
  /** The resource's decoded and sanitized label, or the organisation slug when there is none. */
  name: string
}

/** The hosted origins whose addresses are Kodera's own, besides the configured console origin. */
const HOSTED_ORIGINS: readonly string[] = ['https://app.kodera.io', 'https://community.kodera.io']

/** Top-level route prefixes that are never an organisation slug (`src/app/routeTree.ts`). */
const RESERVED_TOP_SEGMENTS = new Set([
  'api',
  'assets',
  'auth',
  'booking',
  'claim',
  'espace',
  'invite',
  'join',
  'login',
  'workspaces',
])

const PROTOTYPE_KEYS = new Set([
  '__definegetter__',
  '__definesetter__',
  '__lookupgetter__',
  '__lookupsetter__',
  '__proto__',
  'constructor',
  'hasownproperty',
  'isprototypeof',
  'propertyisenumerable',
  'tolocalestring',
  'tostring',
  'valueof',
])

/** At most this many chips under one message. */
export const MAX_INTERNAL_PREVIEWS = 3

function isPrototypeKey(raw: string): boolean {
  let decoded = raw
  try {
    decoded = decodeURIComponent(raw)
  } catch {
    // Keep raw when percent-encoding is malformed.
  }
  const normalized = decoded.trim().toLowerCase()
  return PROTOTYPE_KEYS.has(normalized)
}

function decodeSegment(segment: string): string {
  if (isPrototypeKey(segment)) return ''
  let decoded: string
  try {
    decoded = decodeURIComponent(segment)
  } catch {
    decoded = segment
  }
  if (isPrototypeKey(decoded)) return ''
  return cleanText(decoded.replace(/[-_]+/gu, ' '), 80)
}

function pageOrigin(): string | null {
  try {
    if (typeof window === 'undefined') return null
    const { origin } = window.location
    return origin && origin !== 'null' ? origin : null
  } catch {
    return null
  }
}

function addNormalizedOrigin(target: Set<string>, candidate: string | null): void {
  if (candidate === null || candidate === '') return
  try {
    const parsed = new URL(candidate)
    if (parsed.protocol === 'https:' || parsed.protocol === 'http:') {
      target.add(parsed.origin)
    }
  } catch {
    // Ignore malformed configured origin.
  }
}

function allowedKoderaOrigins(): Set<string> {
  const allowed = new Set<string>(HOSTED_ORIGINS)
  addNormalizedOrigin(allowed, publicConsoleOrigin())
  addNormalizedOrigin(allowed, publicConsoleOrigin('community'))
  addNormalizedOrigin(allowed, pageOrigin())
  return allowed
}

function defaultBaseOrigin(): string {
  const candidates = [publicConsoleOrigin(), pageOrigin()]
  for (const candidate of candidates) {
    if (candidate === null) continue
    try {
      const parsed = new URL(candidate)
      if (parsed.protocol === 'https:' || parsed.protocol === 'http:') return parsed.origin
    } catch {
      // Try next candidate.
    }
  }
  return 'https://app.kodera.io'
}

function validOrgSlug(segment: string): boolean {
  if (!isOrganisationSlug(segment)) return false
  if (isPrototypeKey(segment)) return false
  return !RESERVED_TOP_SEGMENTS.has(segment.toLowerCase())
}

/**
 * The surface and name a Kodera address opens; nothing for another site's or an unregistered path.
 * Matches only routes that open the advertised surface in `src/app/routeTree.ts` and
 * `WorkspaceScreen.tsx`: `/booking/$bookingSlug` and `/$org/workspace[/$channelId]` (with optional
 * `?document=` for collaborative Pages).
 */
export function internalLink(href: string): InternalLink | null {
  if (typeof href !== 'string' || href === '' || href.length > 2048) return null
  // eslint-disable-next-line no-control-regex
  if (/[\u0000-\u0020\u007f]/u.test(href)) return null
  let url: URL
  if (href.startsWith('/') && !href.startsWith('//')) {
    try {
      url = new URL(href, defaultBaseOrigin())
    } catch {
      return null
    }
  } else {
    try {
      url = new URL(href)
    } catch {
      return null
    }
  }
  if (url.protocol !== 'https:' && url.protocol !== 'http:') return null
  if (url.username !== '' || url.password !== '') return null
  if (!allowedKoderaOrigins().has(url.origin)) return null

  const segments = url.pathname.split('/').filter((segment) => segment !== '')
  if (segments.length === 0) return null

  // Public sovereign booking route: `/booking/$bookingSlug`
  if (segments[0] === 'booking') {
    if (segments.length !== 2) return null
    const rawSlug = segments[1]!
    if (!BOOKING_SLUG_PATTERN.test(rawSlug)) return null
    const name = decodeSegment(rawSlug)
    return name === '' ? null : { href: url.href, surface: 'booking', name }
  }

  // Organisation workspace route: `/$org/workspace` or `/$org/workspace/$channelId`
  const org = segments[0]!
  if (!validOrgSlug(org) || segments.length < 2 || segments.length > 3) return null
  if (segments[1] !== 'workspace') return null
  const resource = segments[2]
  if (resource !== undefined && isPrototypeKey(resource)) return null

  if (url.searchParams.has('document')) {
    const docParam = url.searchParams.get('document') ?? ''
    if (docParam.trim() === '') return null
    const docName = decodeSegment(docParam)
    return docName === '' ? null : { href: url.href, surface: 'page', name: docName }
  }
  const name = decodeSegment(resource ?? org)
  return name === '' ? null : { href: url.href, surface: 'channel', name }
}

function normalizedHost(hostname: string): string {
  return hostname.replace(/\.+$/u, '').toLowerCase()
}

/** Whether an address belongs to a Kodera origin and must never be sent to external unfurling. */
export function isKoderaOriginHref(href: string): boolean {
  if (href.startsWith('/') && !href.startsWith('//')) return true
  let url: URL
  try {
    url = new URL(href)
  } catch {
    return false
  }
  if (url.protocol !== 'https:' && url.protocol !== 'http:') return false
  const origins = allowedKoderaOrigins()
  if (origins.has(url.origin)) return true
  const host = normalizedHost(url.hostname)
  if (host === 'kodera.io' || host.endsWith('.kodera.io')) return true
  for (const allowed of origins) {
    try {
      const parsed = new URL(allowed)
      if (normalizedHost(parsed.hostname) === host) {
        return true
      }
    } catch {
      // Skip malformed entry.
    }
  }
  return false
}
