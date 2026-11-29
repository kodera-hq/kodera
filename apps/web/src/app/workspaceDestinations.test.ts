import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { components } from '../api/schema'
import { registerOrganisationSwitchCleanup } from '../auth/localSession'
import {
  mergeWorkspaceDestinations,
  resolveWorkspaceDestination,
  switchWorkspaceDestination,
} from './workspaceDestinations'
import type { WorkspaceDestination } from './workspaceDestinations'

type Me = components['schemas']['Me']
type PassportEntry = components['schemas']['PassportWorkspaceEntry']
const member: Me['organisations'][number] = {
  organisation: { id: 'current-id', slug: 'small-team', name: 'Small Team', realm: 'community' },
  membership_id: 'member-id',
  role: 'org_owner',
  state: 'active',
  shared_realm: true,
  hosting_mode: 'shared',
  destination_url: 'https://app.kodera.io/small-team/workspace',
}
const sibling: PassportEntry = {
  organisation_id: 'sibling-id',
  organisation_slug: 'sovereign-team',
  organisation_name: 'Sovereign Team',
  membership_id: 'sibling-member',
  role: 'org_owner',
  realm: 'sovereign-team',
  issuer: 'https://auth.kodera.io/realms/sovereign-team',
  workspace_id: null,
  default_urls: {},
  active: false,
  hosting_mode: 'dedicated',
  destination_url: 'https://app.kodera.io/sovereign-team/workspace',
}
function destination(
  slug: string,
  realm = slug,
  destinationUrl = `https://app.kodera.io/${slug}/workspace`
): WorkspaceDestination {
  return { id: slug, slug, name: slug, realm, hostingMode: 'dedicated', destinationUrl }
}

beforeEach(() => {
  vi.stubEnv('VITE_APP_ORIGIN', 'https://app.kodera.io')
  vi.stubEnv('VITE_COMMUNITY_ORIGIN', 'https://community.kodera.io')
  sessionStorage.clear()
  vi.stubEnv('VITE_AUTH_MODE', 'oidc')
  vi.stubEnv('VITE_MATRIX_DOMAIN', 'kodera.io')
})
afterEach(() => {
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
})

it('merges Passport sibling realms, deduplicating either id or slug and keeping current membership authority', () => {
  const duplicate = {
    ...sibling,
    organisation_id: 'current-id',
    organisation_slug: 'small-team',
    organisation_name: 'Old name',
  }
  const duplicateSlug = { ...sibling, organisation_id: 'other-id', organisation_slug: 'small-team' }
  const entries = mergeWorkspaceDestinations([member], [duplicate, duplicateSlug, sibling, sibling])
  expect(entries.map((e) => e.slug)).toEqual(['small-team', 'sovereign-team'])
  expect(entries[0]).toMatchObject({
    name: 'Small Team',
    realm: 'community',
    membershipId: 'member-id',
    hostingMode: 'shared',
  })
  expect(entries[1]?.membershipId).toBe(sibling.membership_id)
  expect(mergeWorkspaceDestinations([member])).toHaveLength(1)
})

it('fills optional destination metadata from Passport for older Me responses', () => {
  const { destination_url: _destination, hosting_mode: _hosting, ...older } = member
  expect(
    mergeWorkspaceDestinations(
      [older],
      [{ ...sibling, organisation_id: 'current-id', organisation_slug: 'small-team' }]
    )[0]
  ).toMatchObject({ hostingMode: 'dedicated', destinationUrl: sibling.destination_url })
})

describe('surface and realm routing', () => {
  it.each([
    [
      'https://community.kodera.io',
      destination('small-team', 'community'),
      'https://app.kodera.io/small-team/workspace',
    ],
    [
      'https://app.kodera.io',
      destination('community', 'community', 'https://community.kodera.io/community/workspace'),
      'https://community.kodera.io/community/workspace',
    ],
  ])(
    'preserves the active organisation while navigating from %s across origins',
    (origin, target, expected) => {
      const sequence: string[] = []
      const release = registerOrganisationSwitchCleanup((id) => sequence.push(`cleanup:${id}`))
      const navigate = vi.fn()
      expect(
        switchWorkspaceDestination(target, {
          origin,
          organisationId: 'active-org',
          realm: 'community',
          pathname: '/community/workspace',
          navigate,
          assign: (url) => sequence.push(url),
        })
      ).toBe(true)
      expect(sequence).toEqual([expected])
      expect(navigate).not.toHaveBeenCalled()
      release()
    }
  )

  it.each([
    ['community', destination('sovereign-team'), '/sovereign-team/workspace'],
    ['sovereign-team', destination('small-team', 'community'), '/small-team/workspace'],
    ['community', destination('small-team', 'community'), '/small-team/status'],
    ['acme-sa', destination('acme-holding'), '/acme-holding/status'],
  ])('routes realm %s to the correct guarded area', (realm, target, expected) => {
    const sequence: string[] = []
    const release = registerOrganisationSwitchCleanup(() => sequence.push('cleanup'))
    switchWorkspaceDestination(target, {
      origin: 'https://app.kodera.io',
      organisationId: 'active-org',
      realm,
      pathname: '/other-team/status',
      navigate: (href) => sequence.push(href),
    })
    expect(sequence).toEqual([expected])
    release()
  })

  it('preserves the active console area across trusted dedicated origins', () => {
    const sequence: string[] = []
    expect(
      switchWorkspaceDestination(
        destination(
          'acme-holding',
          'acme-holding',
          'https://acme-holding.kodera.io/acme-holding/workspace'
        ),
        {
          origin: 'https://app.kodera.io',
          organisationId: 'active-org',
          realm: 'acme-sa',
          pathname: '/acme-sa/status',
          navigate: vi.fn(),
          assign: (url) => sequence.push(url),
        }
      )
    ).toBe(true)
    expect(sequence).toEqual(['https://acme-holding.kodera.io/acme-holding/status'])
  })

  it('routes exact legacy relative destinations locally', () => {
    expect(
      resolveWorkspaceDestination(
        { ...destination('small-team'), destinationUrl: '/small-team/workspace' },
        'https://community.kodera.io'
      )?.href
    ).toBe('/small-team/workspace')
  })

  it.each([
    'javascript:alert(1)',
    'data:text/html,test',
    'https://kodera.io.evil.test/small-team/workspace',
    'https://evil.test/small-team/workspace',
    'http://app.kodera.io/small-team/workspace',
    'https://user:pass@app.kodera.io/small-team/workspace',
    'https://app.kodera.io/other-team/workspace',
    'https://app.kodera.io/small-team/workspace?redirect=evil',
  ])('refuses %s without tearing down the current workspace', (destinationUrl) => {
    const cleanup = vi.fn()
    const release = registerOrganisationSwitchCleanup(cleanup)
    const navigate = vi.fn()
    const assign = vi.fn()
    expect(
      switchWorkspaceDestination(destination('small-team', 'community', destinationUrl), {
        origin: 'https://app.kodera.io',
        organisationId: 'active-org',
        realm: 'community',
        pathname: '/community/workspace',
        navigate,
        assign,
      })
    ).toBe(false)
    expect(cleanup).not.toHaveBeenCalled()
    expect(navigate).not.toHaveBeenCalled()
    expect(assign).not.toHaveBeenCalled()
    release()
  })

  it('allows loopback HTTP and self-hosted same-origin routes', () => {
    vi.stubEnv('VITE_MATRIX_DOMAIN', '')
    expect(
      resolveWorkspaceDestination(
        destination('small-team', 'community', '/small-team/workspace'),
        'http://localhost:4173'
      )?.href
    ).toBe('/small-team/workspace')
    expect(
      resolveWorkspaceDestination(
        destination('small-team', 'community', '/small-team/workspace'),
        'https://workspace.example.org'
      )?.sameOrigin
    ).toBe(true)
  })
})

it.each(['kodera-asset://localhost', 'tauri://localhost'])(
  'routes relative workspace destinations on %s through the desktop router',
  (origin) => {
    const navigate = vi.fn()
    const assign = vi.fn()
    expect(
      switchWorkspaceDestination(destination('small-team', 'community', '/small-team/workspace'), {
        origin,
        organisationId: 'active',
        realm: 'community',
        pathname: '/other-team/status',
        navigate,
        assign,
      })
    ).toBe(true)
    expect(navigate).toHaveBeenCalledWith('/small-team/status')
    expect(assign).not.toHaveBeenCalled()
  }
)

it.each([false, true])(
  'keeps active org state when a switch is cancelled (cross-origin=%s)',
  (crossOrigin) => {
    const cleanup = vi.fn()
    const release = registerOrganisationSwitchCleanup(cleanup)
    const blocked = vi.fn() // Router blocker / beforeunload prompt leaves the current view mounted.
    switchWorkspaceDestination(destination('small-team', 'community'), {
      origin: crossOrigin ? 'https://community.kodera.io' : 'https://app.kodera.io',
      organisationId: 'active',
      realm: 'community',
      pathname: '/community/workspace',
      navigate: blocked,
      assign: blocked,
    })
    expect(blocked).toHaveBeenCalledOnce()
    expect(cleanup).not.toHaveBeenCalled()
    release()
  }
)

it.each(['suspended', 'removed'] as const)(
  'prefers the active Passport sibling when the local membership is %s',
  (state) => {
    const activeSibling = {
      ...sibling,
      organisation_id: member.organisation.id,
      organisation_slug: member.organisation.slug,
    }
    expect(mergeWorkspaceDestinations([{ ...member, state }], [activeSibling])).toEqual([
      {
        id: activeSibling.organisation_id,
        slug: activeSibling.organisation_slug,
        name: activeSibling.organisation_name,
        membershipId: activeSibling.membership_id,
        realm: activeSibling.realm,
        hostingMode: activeSibling.hosting_mode,
        destinationUrl: activeSibling.destination_url,
      },
    ])
  }
)

it.each([undefined, '/small-team/workspace'])(
  'routes destination %s with the bundled opaque window origin',
  (destinationUrl) => {
    vi.stubGlobal('window', { location: { origin: 'null' } })
    const entry = { ...destination('small-team'), destinationUrl }
    const expected = {
      sameOrigin: true,
      path: '/small-team/workspace',
      href: '/small-team/workspace',
    }
    expect(resolveWorkspaceDestination(entry, 'null')).toEqual(expected)
    expect(resolveWorkspaceDestination(entry)).toEqual(expected)
    const navigate = vi.fn()
    const assign = vi.fn()
    expect(
      switchWorkspaceDestination(entry, {
        organisationId: 'current',
        realm: 'community',
        pathname: '/community/workspace',
        navigate,
        assign,
      })
    ).toBe(true)
    expect(navigate).toHaveBeenCalledWith('/small-team/workspace')
    expect(assign).not.toHaveBeenCalled()
  }
)

it.each([
  'matrix',
  'auth',
  'api',
  'livekit',
  'collab',
  'room-access',
  'turn',
  'other-slug',
  'small-team:8443',
])('refuses membership fragments to the unadmitted console host %s', (host) => {
  vi.stubEnv('VITE_MATRIX_DOMAIN', 'example.com')
  const hostname = host.includes(':') ? 'small-team.example.com:8443' : `${host}.example.com`
  const navigate = vi.fn()
  const assign = vi.fn()
  expect(
    switchWorkspaceDestination(
      {
        ...destination('small-team'),
        membershipId: 'member',
        destinationUrl: `https://${hostname}/small-team/workspace`,
      },
      {
        origin: 'https://app.example.com',
        organisationId: 'current',
        realm: 'community',
        pathname: '/community/workspace',
        navigate,
        assign,
      }
    )
  ).toBe(false)
  expect(navigate).not.toHaveBeenCalled()
  expect(assign).not.toHaveBeenCalled()
  expect(sessionStorage.length).toBe(0)
})

it.each([
  'https://small-team.example.com',
  'https://console.customer.test',
  'https://public.customer.test',
])('admits the exact tenant or configured console origin %s', (origin) => {
  vi.stubEnv('VITE_MATRIX_DOMAIN', 'example.com')
  vi.stubEnv('VITE_APP_ORIGIN', 'https://console.customer.test')
  vi.stubEnv('VITE_COMMUNITY_ORIGIN', 'https://public.customer.test')
  expect(
    resolveWorkspaceDestination(
      destination('small-team', 'small-team', `${origin}/small-team/workspace`),
      'https://current.customer.test'
    )
  ).toMatchObject({ sameOrigin: false, href: `${origin}/small-team/workspace` })
})

it('rejects non-default HTTPS ports even on an explicitly configured console origin', () => {
  vi.stubEnv('VITE_APP_ORIGIN', 'https://console.customer.test:8443')
  expect(
    resolveWorkspaceDestination(
      destination(
        'small-team',
        'small-team',
        'https://console.customer.test:8443/small-team/workspace'
      ),
      'https://console.customer.test:8443'
    )
  ).toBeUndefined()
})

it.each(['matrix', 'livekit', 'collab', 'room-access'])(
  'does not infer a console origin from infrastructure slug %s',
  (slug) => {
    vi.stubEnv('VITE_MATRIX_DOMAIN', 'example.com')
    expect(
      resolveWorkspaceDestination(
        destination(slug, slug, `https://${slug}.example.com/${slug}/workspace`),
        'https://app.example.com'
      )
    ).toBeUndefined()
  }
)

it('admits absolute loopback HTTP only during development', () => {
  const entry = destination('small-team', 'community', 'http://localhost:4173/small-team/workspace')
  vi.stubEnv('DEV', true)
  expect(resolveWorkspaceDestination(entry, 'http://localhost:4173')).toMatchObject({
    sameOrigin: true,
  })
  vi.stubEnv('DEV', false)
  expect(resolveWorkspaceDestination(entry, 'http://localhost:4173')).toBeUndefined()
})

it('does not infer an unconfigured app console from the Matrix base domain', () => {
  vi.stubEnv('VITE_APP_ORIGIN', '')
  expect(
    resolveWorkspaceDestination(destination('small-team'), 'https://community.kodera.io')
  ).toBeUndefined()
})
