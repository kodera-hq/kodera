import type { components } from '../api/schema'
import type { WorkspaceDestination } from './workspaceDestinations'

const KEY = 'kodera.web.workspaceSwitch'
const FRAGMENT = '#workspace-switch='
const TTL = 5 * 60 * 1000

type Intent = {
  organisationId: string
  slug: string
  expectedMembershipId: string
  expiresAt: number
}

/** An origin-local intent survives OIDC; a fragment transfers it between trusted surfaces. */
export function prepareWorkspaceSwitch(
  entry: WorkspaceDestination,
  target: { readonly href: string; readonly sameOrigin: boolean },
  realm: string | undefined
): string {
  if (!entry.membershipId || (target.sameOrigin && entry.realm === realm)) return target.href
  const intent: Intent = {
    organisationId: entry.id,
    slug: entry.slug,
    expectedMembershipId: entry.membershipId,
    expiresAt: Date.now() + TTL,
  }
  if (!target.sameOrigin)
    return `${target.href}${FRAGMENT}${encodeURIComponent(JSON.stringify(intent))}`
  // If persistence is unavailable, refuse the switch rather than lose the account binding.
  sessionStorage.setItem(KEY, JSON.stringify(intent))
  return target.href
}

export function captureWorkspaceSwitch(href: string): void {
  const hash = href.indexOf(FRAGMENT)
  if (hash < 0) return
  const raw = decodeURIComponent(href.slice(hash + FRAGMENT.length))
  const intent = parseIntent(raw)
  if (!intent || intent.expiresAt <= Date.now()) throw new Error('Invalid workspace switch intent.')
  sessionStorage.setItem(KEY, JSON.stringify(intent))
  // The fragment contains no credential, and must not linger in the address bar.
  if (window.location.hash.startsWith(FRAGMENT))
    window.history.replaceState(window.history.state, '', href.slice(0, hash))
}

function parseIntent(raw: string): Intent | undefined {
  try {
    const value = JSON.parse(raw) as Partial<Intent> | null
    if (
      value &&
      typeof value.organisationId === 'string' &&
      typeof value.slug === 'string' &&
      typeof value.expectedMembershipId === 'string' &&
      typeof value.expiresAt === 'number' &&
      value.expiresAt <= Date.now() + TTL
    )
      return value as Intent
  } catch {
    // Invalid or expired storage cannot authorize a workspace switch.
  }
  return undefined
}

/** Check before the route can expose a destination workspace as another SSO account. */
export function verifyWorkspaceSwitch(
  slug: string,
  memberships: components['schemas']['Me']['organisations'],
  preload = false
): boolean {
  let raw: string | null
  try {
    raw = sessionStorage.getItem(KEY)
  } catch {
    // A normal route still works with restricted storage. Preparing or capturing
    // a bound switch requires persistence and already refuses in that case.
    return true
  }
  if (raw === null) return true
  const intent = parseIntent(raw)
  if (!intent || intent.expiresAt <= Date.now()) {
    sessionStorage.removeItem(KEY)
    if (intent && intent.slug !== slug) return true
    throw new Error('Workspace switch expired. Select the workspace again.')
  }
  if (intent.slug !== slug) return true
  const matches = memberships.some(
    (member) =>
      member.organisation.slug === slug &&
      member.organisation.id === intent.organisationId &&
      member.membership_id === intent.expectedMembershipId &&
      member.state === 'active'
  )
  if (preload) throw new DOMException('Workspace switch requires navigation.', 'AbortError')
  if (matches) sessionStorage.removeItem(KEY)
  return matches
}
