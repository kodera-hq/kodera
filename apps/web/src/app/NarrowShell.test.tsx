import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import type { ReactNode } from 'react'
import type * as RouterModule from '@tanstack/react-router'
import type * as TenantApplicationsModule from './tenantApplications'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import '@/i18n'
import type { TenantApp } from '../features/status/AppsCard'
import type { AccountItem } from './accountItems'
import { NarrowTabBar, NarrowTopBar } from './NarrowShell'
import type { OrganisationRole } from './Sidebar'

const OWNER_ROLE: OrganisationRole = 'org_owner'
const MEMBER_ROLE: OrganisationRole = 'org_member'

const tenant = vi.hoisted(() => ({ apps: [] as readonly TenantApp[], noTenantYet: false }))

vi.mock('./tenantApplications', async (importOriginal) => ({
  ...(await importOriginal<typeof TenantApplicationsModule>()),
  useTenantApplications: () => ({ apps: tenant.apps, noTenantYet: tenant.noTenantYet }),
}))

vi.mock('@tanstack/react-router', async (importOriginal) => ({
  ...(await importOriginal<typeof RouterModule>()),
  Link: ({ children, to, onClick }: { children: ReactNode; to: string; onClick?: () => void }) => (
    <a
      href={to}
      onClick={(event) => {
        event.preventDefault()
        onClick?.()
      }}
    >
      {children}
    </a>
  ),
  useRouterState: ({ select }: { select: (state: { location: { pathname: string } }) => string }) =>
    select({ location: { pathname: '/acme-sa/home' } }),
}))

beforeEach(() => {
  tenant.apps = []
  tenant.noTenantYet = false
})

// The trap a new top-menu entry would fall into: the menu once wired every entry to sign-out.
// Stub entries of every other kind, each labelled with a real catalogue key.
const STUB_ITEMS: readonly AccountItem[] = [
  {
    id: 'stub-place',
    kind: 'place',
    labelKey: 'console.shell.account.action-security',
    to: '/$org/security',
    wide: true,
    narrow: 'account-menu',
  },
  {
    id: 'stub-pending',
    kind: 'pending',
    labelKey: 'console.shell.account.action-language',
    wide: true,
    narrow: 'account-menu',
  },
  {
    id: 'sign-out',
    kind: 'sign-out',
    labelKey: 'console.shell.account.action-sign-out',
    wide: true,
    narrow: 'account-menu',
  },
]

function renderTopBar(onSignOut: () => void, displayName = 'Henri Duflot') {
  render(
    <NarrowTopBar
      org="acme-sa"
      organisation={{ name: 'ACME', slug: 'acme-sa' }}
      user={{ displayName, role: 'org_admin' }}
      onSignOut={onSignOut}
      accountItems={STUB_ITEMS}
    />
  )
}

describe('NarrowTopBar account entries', () => {
  it('signs out only from the sign-out entry, whatever else the menu holds', async () => {
    const user = userEvent.setup()
    const onSignOut = vi.fn()
    renderTopBar(onSignOut)
    await user.click(screen.getByRole('button', { name: 'HD · Compte et organisation' }))

    const place = screen.getByRole('link', { name: 'Sécurité et connexion' })
    expect(place).toHaveAttribute('href', '/$org/security')
    await user.click(place)
    expect(onSignOut).not.toHaveBeenCalled()

    await user.click(screen.getByRole('button', { name: 'HD · Compte et organisation' }))
    const pending = screen.getByRole('button', { name: 'Langue' })
    expect(pending).toBeDisabled()
    await user.click(pending)
    expect(onSignOut).not.toHaveBeenCalled()

    await user.click(screen.getByRole('button', { name: 'Se déconnecter' }))
    expect(onSignOut).toHaveBeenCalledTimes(1)
  })

  // WCAG 2.5.3, label in name: the button shows the avatar's initials, so its accessible name
  // starts with them, and the menu it opens keeps its own title.
  it('names the account button with the initials it shows', async () => {
    const user = userEvent.setup()
    renderTopBar(vi.fn())
    const button = screen.getByRole('button', { name: 'HD · Compte et organisation' })
    expect(button).toHaveTextContent('HD')
    await user.click(button)
    expect(screen.getByRole('dialog', { name: 'Compte et organisation' })).toBeInTheDocument()
  })

  it('keeps the plain name when there are no initials to show', () => {
    renderTopBar(vi.fn(), ' ')
    expect(screen.getByRole('button', { name: 'Compte et organisation' })).toBeInTheDocument()
  })
})

it('uses removable static clearance without style attributes when sheets cannot be adopted', () => {
  const original = Object.getOwnPropertyDescriptor(document, 'adoptedStyleSheets')
  Object.defineProperty(document, 'adoptedStyleSheets', { configurable: true, value: undefined })
  try {
    const view = render(
      <NarrowTopBar
        org="acme-sa"
        organisation={{ name: 'ACME', slug: 'acme-sa' }}
        user={{ displayName: 'Henri', role: 'org_admin' }}
        onSignOut={() => {}}
      />
    )
    expect(document.documentElement).toHaveClass('shell-header-height-fallback')
    expect(document.documentElement).not.toHaveAttribute('style')
    expect(view.container.querySelectorAll('[style]')).toHaveLength(0)
    view.unmount()
    expect(document.documentElement).not.toHaveClass('shell-header-height-fallback')
  } finally {
    if (original) Object.defineProperty(document, 'adoptedStyleSheets', original)
    else Reflect.deleteProperty(document, 'adoptedStyleSheets')
  }
})

describe('NarrowTabBar workspace navigation coherence', () => {
  it('offers Messages at the top of the Plus sheet when messaging is enabled', async () => {
    tenant.apps = [
      { code: 'messaging', name: 'Espace', url: 'https://espace.acme.example/', state: 'live' },
    ]
    const user = userEvent.setup()
    render(<NarrowTabBar org="acme-sa" organisationId="org-1" role={OWNER_ROLE} />)

    await user.click(screen.getByRole('button', { name: 'Plus' }))
    const sheet = screen.getByRole('dialog', { name: 'Plus' })
    const links = within(sheet).getAllByRole('link')
    expect(links.map((link) => link.textContent)).toEqual([
      'Messages',
      'Personnes',
      'Domaine & identité',
      'Sécurité et connexion',
      'Apparence',
    ])
    expect(links[0]).toHaveAttribute('href', '/$org/workspace')
  })

  it('does not expose Messages for a Visio-only tenant even when a failed or uninitialised workspace is cached', async () => {
    tenant.apps = [
      { code: 'visio', name: 'Visio', url: 'https://visio.acme.example/', state: 'live' },
    ]
    const client = new QueryClient()
    client.setQueryData(['workspace', 'org-1'], {
      workspace: {
        id: null,
        state: 'uninitialised',
        setup: { state: 'failed', reason: 'provision_failed' },
      },
    })
    const user = userEvent.setup()
    render(
      <QueryClientProvider client={client}>
        <NarrowTabBar org="acme-sa" organisationId="org-1" role={OWNER_ROLE} />
      </QueryClientProvider>
    )

    await user.click(screen.getByRole('button', { name: 'Plus' }))
    const sheet = screen.getByRole('dialog', { name: 'Plus' })
    expect(within(sheet).queryByRole('link', { name: 'Messages' })).toBeNull()
  })

  it('offers Messages to a member before a tenant exists, matching the desktop rail, but not to an owner', async () => {
    tenant.noTenantYet = true
    const user = userEvent.setup()
    const view = render(<NarrowTabBar org="acme-sa" organisationId="org-1" role={MEMBER_ROLE} />)

    await user.click(screen.getByRole('button', { name: 'Plus' }))
    const memberSheet = screen.getByRole('dialog', { name: 'Plus' })
    expect(within(memberSheet).getByRole('link', { name: 'Messages' })).toHaveAttribute(
      'href',
      '/$org/workspace'
    )

    view.unmount()
    render(<NarrowTabBar org="acme-sa" organisationId="org-1" role={OWNER_ROLE} />)
    await user.click(screen.getByRole('button', { name: 'Plus' }))
    const ownerSheet = screen.getByRole('dialog', { name: 'Plus' })
    expect(within(ownerSheet).queryByRole('link', { name: 'Messages' })).toBeNull()
  })

  it('omits Messages from the Plus sheet when the tenant has no messaging app', async () => {
    const user = userEvent.setup()
    render(<NarrowTabBar org="acme-sa" organisationId="org-1" role={OWNER_ROLE} />)

    await user.click(screen.getByRole('button', { name: 'Plus' }))
    const sheet = screen.getByRole('dialog', { name: 'Plus' })
    expect(within(sheet).queryByRole('link', { name: 'Messages' })).toBeNull()
  })
})
