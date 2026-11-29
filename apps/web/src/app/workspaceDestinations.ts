import type { components } from '../api/schema'
import { isOrganisationSlug } from '../api/organisationSlug'
import { isDomainName } from '../api/domainName'
import { appOrigin, communityOrigin, matrixDomain } from '../config'
import { prepareWorkspaceSwitch } from './workspaceSwitchIntent'

type Membership = components['schemas']['Me']['organisations'][number]
type PassportEntry = components['schemas']['PassportWorkspaceEntry']

const INFRASTRUCTURE_SUBDOMAINS = new Set([
  'matrix',
  'auth',
  'api',
  'livekit',
  'collab',
  'room-access',
  'turn',
])

export interface WorkspaceDestination {
  readonly id: string
  readonly slug: string
  readonly membershipId?: string
  readonly name: string
  readonly realm: string
  readonly hostingMode: 'shared' | 'dedicated' | undefined
  readonly destinationUrl: string | undefined
}

/** Active current-realm membership wins; Passport adds active sibling memberships. */
export function mergeWorkspaceDestinations(
  memberships: readonly Membership[],
  passport: readonly PassportEntry[] = []
): WorkspaceDestination[] {
  const result: WorkspaceDestination[] = []
  const ids = new Set<string>()
  const slugs = new Set<string>()
  for (const member of memberships) {
    const { organisation } = member
    if (ids.has(organisation.id) || slugs.has(organisation.slug)) continue
    const sibling = passport.find(
      (entry) =>
        entry.organisation_id === organisation.id && entry.organisation_slug === organisation.slug
    )
    // Passport lists active memberships only; an inactive local account must not mask one.
    if (member.state !== 'active' && sibling) continue
    result.push({
      id: organisation.id,
      membershipId: member.membership_id,
      slug: organisation.slug,
      name: organisation.name,
      realm:
        member.realm ??
        organisation.realm ??
        (member.shared_realm ? 'community' : organisation.slug),
      hostingMode: member.hosting_mode ?? sibling?.hosting_mode,
      destinationUrl: member.destination_url ?? sibling?.destination_url,
    })
    ids.add(organisation.id)
    slugs.add(organisation.slug)
  }
  for (const entry of passport) {
    if (ids.has(entry.organisation_id) || slugs.has(entry.organisation_slug)) continue
    result.push({
      id: entry.organisation_id,
      membershipId: entry.membership_id,
      slug: entry.organisation_slug,
      name: entry.organisation_name,
      realm: entry.realm,
      hostingMode: entry.hosting_mode,
      destinationUrl: entry.destination_url,
    })
    ids.add(entry.organisation_id)
    slugs.add(entry.organisation_slug)
  }
  return result
}

export interface ResolvedWorkspaceDestination {
  readonly href: string
  readonly path: string
  readonly sameOrigin: boolean
}

/** Exact relative workspace paths also work on bundled desktop origins. */
export function resolveWorkspaceDestination(
  entry: WorkspaceDestination,
  currentOrigin: string = window.location.origin
): ResolvedWorkspaceDestination | undefined {
  if (!isOrganisationSlug(entry.slug)) return undefined
  const path = `/${entry.slug}/workspace`
  try {
    if (entry.destinationUrl === undefined || entry.destinationUrl === path) {
      return { sameOrigin: true, path, href: path }
    }
    const target = new URL(entry.destinationUrl)
    const loopback =
      ['localhost', '127.0.0.1', '[::1]'].includes(target.hostname) ||
      target.hostname.endsWith('.localhost')
    if (
      !(target.protocol === 'https:' && target.port === '') &&
      !(import.meta.env.DEV && target.protocol === 'http:' && loopback)
    )
      return undefined
    const domain = matrixDomain()
    const admittedOrigins = [currentOrigin, appOrigin(), communityOrigin()]
    const trusted =
      admittedOrigins.some((origin) => {
        if (!origin) return false
        try {
          const configured = new URL(origin)
          return (
            ['https:', 'http:'].includes(configured.protocol) &&
            configured.origin === origin &&
            target.origin === origin
          )
        } catch {
          return false
        }
      }) ||
      (domain !== undefined &&
        isDomainName(domain) &&
        !INFRASTRUCTURE_SUBDOMAINS.has(entry.slug) &&
        target.origin === `https://${entry.slug}.${domain}`)
    if (
      !trusted ||
      target.username ||
      target.password ||
      target.pathname !== path ||
      target.search ||
      target.hash
    )
      return undefined
    return { href: target.href, path, sameOrigin: target.origin === currentOrigin }
  } catch {
    return undefined
  }
}

/** Full navigation crosses surfaces; route navigation lets beforeLoad perform realm discovery. */
export function switchWorkspaceDestination(
  entry: WorkspaceDestination,
  context: {
    organisationId: string
    realm: string | undefined
    pathname: string
    origin?: string
    navigate: (href: string) => void
    assign?: (href: string) => void
  }
): boolean {
  const origin = context.origin ?? window.location.origin
  const target = resolveWorkspaceDestination(entry, origin)
  if (!target) return false
  const rawArea = context.pathname.split('/')[2] ?? ''
  const preservedArea = /^[a-z0-9-]+$/.test(rawArea) ? rawArea : 'home'
  const area =
    (entry.realm === 'community') !== (context.realm === 'community') || entry.slug === 'community'
      ? 'workspace'
      : preservedArea
  const routedTarget =
    area === 'workspace'
      ? target
      : {
          ...target,
          path: `/${entry.slug}/${area}`,
          href: target.sameOrigin
            ? `/${entry.slug}/${area}`
            : new URL(`/${entry.slug}/${area}`, target.href).href,
        }
  const href = prepareWorkspaceSwitch(entry, routedTarget, context.realm)
  if (!routedTarget.sameOrigin) {
    const assign = context.assign ?? ((href: string) => window.location.assign(href))
    assign(href)
  } else {
    context.navigate(routedTarget.path)
  }
  return true
}
